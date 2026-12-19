package com.mrtt.client.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.Reader
import com.google.zxing.Result
import com.google.zxing.client.android.Intents
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.Decoder
import com.journeyapps.barcodescanner.DecoderFactory
import com.journeyapps.barcodescanner.camera.CameraSettings

/**
 * Оптимизированный сканер QR-кодов:
 * - непрерывный автофокус (FOCUS_MODE_CONTINUOUS_PICTURE), metering + exposure без ломающего OEM barcode scene mode;
 * - широкая область распознавания почти по всему кадру (не нужно ювелирно целиться);
 * - специализированный декодер только для QR_CODE с TRY_HARDER, ALSO_INVERTED и двойной бинаризацией
 *   (HybridBinarizer + GlobalHistogramBinarizer для экранов телефонов и бликов);
 * - tap-to-focus по нажатию на превью и кнопка фонарика.
 */
class QrCaptureActivity : ComponentActivity() {
    private lateinit var barcodeView: DecoratedBarcodeView
    private var torchOn = false
    private var finished = false
    private var cameraPermissionRequested = false

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            barcodeView.resume()
        } else {
            Toast.makeText(this, "Для сканирования QR-кода нужен доступ к камере", Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        barcodeView = DecoratedBarcodeView(this).apply {
            // Широкая область захвата — не нужно точно выравнивать мелкий QR в маленький квадрат.
            barcodeView.marginFraction = 0.04
            barcodeView.cameraSettings = CameraSettings().apply {
                isAutoFocusEnabled = true
                focusMode = CameraSettings.FocusMode.CONTINUOUS
                isContinuousFocusEnabled = true
                isExposureEnabled = true
                isMeteringEnabled = true
                isBarcodeSceneModeEnabled = false
                isAutoTorchEnabled = false
            }
            barcodeView.decoderFactory = FastQrDecoderFactory()
            setStatusText("Наведите камеру на QR-код подключения")
        }

        // Tap-to-focus: мягкий перезапуск фокусировки при тапе по экрану.
        barcodeView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                runCatching {
                    val cam = barcodeView.barcodeView.cameraInstance
                    if (cam != null && cam.isOpen) {
                        barcodeView.pause()
                        barcodeView.resume()
                    }
                }
            }
            false
        }

        root.addView(
            barcodeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val topBar = FrameLayout(this).apply {
            setPadding(pad, (40 * density).toInt(), pad, pad)
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
            setBackgroundColor(0x66000000)
            setOnClickListener {
                setResult(Activity.RESULT_CANCELED)
                finish()
            }
        }
        topBar.addView(
            closeBtn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.TOP,
            ),
        )

        if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
            val torchBtn = TextView(this).apply {
                text = "Фонарик"
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding((14 * density).toInt(), (10 * density).toInt(), (14 * density).toInt(), (10 * density).toInt())
                setBackgroundColor(0x66000000)
                setOnClickListener {
                    torchOn = !torchOn
                    if (torchOn) {
                        barcodeView.setTorchOn()
                        text = "Фонарик: ВКЛ"
                    } else {
                        barcodeView.setTorchOff()
                        text = "Фонарик"
                    }
                }
            }
            topBar.addView(
                torchBtn,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.END or Gravity.TOP,
                ),
            )
        }

        root.addView(
            topBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        setContentView(root)

        barcodeView.decodeSingle(object : BarcodeCallback {
            override fun barcodeResult(result: BarcodeResult?) {
                val text = result?.text?.takeIf { it.isNotEmpty() } ?: return
                if (finished) return
                finished = true
                val data = Intent().apply {
                    putExtra(Intents.Scan.RESULT, text)
                    putExtra(Intents.Scan.RESULT_FORMAT, result.barcodeFormat?.name ?: BarcodeFormat.QR_CODE.name)
                }
                setResult(Activity.RESULT_OK, data)
                finish()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            barcodeView.resume()
        } else if (!cameraPermissionRequested) {
            cameraPermissionRequested = true
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        barcodeView.pause()
        super.onPause()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return barcodeView.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)
    }

    private class FastQrDecoderFactory : DecoderFactory {
        override fun createDecoder(baseHints: MutableMap<DecodeHintType, *>): Decoder {
            val hints = HashMap<DecodeHintType, Any>()
            hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
            hints[DecodeHintType.TRY_HARDER] = java.lang.Boolean.TRUE
            hints[DecodeHintType.ALSO_INVERTED] = java.lang.Boolean.TRUE
            hints[DecodeHintType.CHARACTER_SET] = "UTF-8"
            val reader = MultiFormatReader().apply { setHints(hints) }
            return DualBinarizerQrDecoder(reader)
        }
    }

    private class DualBinarizerQrDecoder(reader: Reader) : Decoder(reader) {
        override fun decode(source: LuminanceSource): Result? {
            // 1. Быстрый проход HybridBinarizer (лучше при неравномерном освещении).
            decode(BinaryBitmap(HybridBinarizer(source)))?.let { return it }
            // 2. Fallback GlobalHistogramBinarizer (быстрее и надёжнее для плотных QR с экранов).
            return decode(BinaryBitmap(GlobalHistogramBinarizer(source)))
        }
    }
}
