package com.mrtt.client.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.client.android.Intents
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Мгновенный сканер QR-кодов на CameraX (Camera2) + Google ML Kit (bundled, 100% офлайн):
 * - нативный Camera2 непрерывный автофокус + tap-to-focus (FocusMeteringAction) по любой точке;
 * - анализ полного кадра 1280x720 без узкой рамки (не нужно целиться в маленький квадрат);
 * - ML Kit распознаёт плотные mrtt:// QR-коды под углом, в движении и с бликами за ~50–150 мс;
 * - возвращает стандартный Intents.Scan.RESULT для полной совместимости с ScanContract.
 */
class QrCaptureActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var analysisExecutor: ExecutorService
    private var camera: Camera? = null
    private var torchOn = false
    private val delivered = AtomicBoolean(false)
    private var cameraPermissionRequested = false

    private val scanner by lazy {
        runCatching {
            val options = BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
            BarcodeScanning.getClient(options)
        }.getOrNull()
    }

    private val fallbackLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        setResult(res.resultCode, res.data)
        finish()
    }

    private fun launchZxingFallback() {
        if (delivered.compareAndSet(false, true)) {
            runCatching {
                val fallback = Intent(this, com.journeyapps.barcodescanner.CaptureActivity::class.java).apply {
                    intent?.extras?.let(::putExtras)
                    action = intent?.action ?: Intents.Scan.ACTION
                }
                fallbackLauncher.launch(fallback)
            }.onFailure {
                Toast.makeText(this, "Не удалось открыть камеру для QR-кода", Toast.LENGTH_SHORT).show()
                setResult(Activity.RESULT_CANCELED)
                finish()
            }
        }
    }

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            Toast.makeText(this, "Для сканирования QR-кода нужен доступ к камере", Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        analysisExecutor = Executors.newSingleThreadExecutor()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }

        // Tap-to-focus + экспозиция по точке касания.
        previewView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val cam = camera ?: return@setOnTouchListener false
                val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(
                    point,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
                ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                runCatching { cam.cameraControl.startFocusAndMetering(action) }
            }
            true
        }

        root.addView(
            previewView,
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
                    val cam = camera ?: return@setOnClickListener
                    if (cam.cameraInfo.hasFlashUnit()) {
                        torchOn = !torchOn
                        cam.cameraControl.enableTorch(torchOn)
                        text = if (torchOn) "Фонарик: ВКЛ" else "Фонарик"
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

        val hint = TextView(this).apply {
            text = "Наведите камеру на QR-код — добавится автоматически"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x66000000)
            setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
        }
        root.addView(
            hint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                bottomMargin = (48 * density).toInt()
            },
        )

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else if (!cameraPermissionRequested) {
            cameraPermissionRequested = true
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun startCamera() {
        val mlScanner = scanner
        if (mlScanner == null) {
            launchZxingFallback()
            return
        }
        val providerFuture = runCatching { ProcessCameraProvider.getInstance(this) }.getOrNull()
        if (providerFuture == null) {
            launchZxingFallback()
            return
        }
        providerFuture.addListener({
            val provider = runCatching { providerFuture.get() }.getOrNull()
            if (provider == null) {
                launchZxingFallback()
                return@addListener
            }
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }

            // 1280x720 — идеальный баланс скорости (30-60 fps) и чёткости для плотных mrtt:// QR-кодов.
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    ),
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                try {
                    if (delivered.get()) {
                        imageProxy.close()
                        return@setAnalyzer
                    }
                    val mediaImage = imageProxy.image
                    if (mediaImage == null) {
                        imageProxy.close()
                        return@setAnalyzer
                    }
                    val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                    mlScanner.process(inputImage)
                        .addOnSuccessListener { barcodes ->
                            val value = barcodes.firstNotNullOfOrNull { it.rawValue?.takeIf(String::isNotEmpty) }
                            if (value != null && delivered.compareAndSet(false, true)) {
                                runOnUiThread {
                                    val data = Intent().apply {
                                        putExtra(Intents.Scan.RESULT, value)
                                        putExtra(Intents.Scan.RESULT_FORMAT, BarcodeFormat.QR_CODE.name)
                                    }
                                    setResult(Activity.RESULT_OK, data)
                                    finish()
                                }
                            }
                        }
                        .addOnCompleteListener {
                            imageProxy.close()
                        }
                } catch (_: Throwable) {
                    runCatching { imageProxy.close() }
                    runOnUiThread { launchZxingFallback() }
                }
            }

            val bound = runCatching {
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
                // Мягкий стартовый фокус по центру кадра для быстрого захвата.
                previewView.post {
                    val cam = camera ?: return@post
                    if (previewView.width > 0 && previewView.height > 0) {
                        val center = previewView.meteringPointFactory.createPoint(
                            previewView.width / 2f,
                            previewView.height / 2f,
                        )
                        val action = FocusMeteringAction.Builder(
                            center,
                            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
                        ).setAutoCancelDuration(2, TimeUnit.SECONDS).build()
                        runCatching { cam.cameraControl.startFocusAndMetering(action) }
                    }
                }
            }
            if (bound.isFailure) {
                launchZxingFallback()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        runCatching { scanner?.close() }
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}
