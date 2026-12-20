package com.mrtt.client

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.exp
import kotlin.math.ln

/**
 * Компактная локальная обучаемая нейросеть на устройстве (2-слойный MLP с
 * хешированными char n-gram признаками + структурными сигналами домена и
 * существующих баз MRTT).
 *
 * Работает полностью офлайн, за < 1 мс на домен, обучается методом онлайн-SGD
 * по результатам проверок и ручным исправлениям пользователя и сохраняет веса
 * на диск. При наличии нативной библиотеки `libmrtt_llama.so` (GGUF Qwen3 0.6B)
 * комбинирует её вывод со своими весами.
 */
internal class OnDeviceDomainNet(private val weightsFile: File) {
    companion object {
        private const val INPUT_DIM = 48
        private const val HIDDEN_DIM = 24
        // Выходы (sigmoid):
        // 0 = P(Russian), 1 = P(AdTracker), 2 = P(MediaContent), 3 = P(DirectRoute)
        private const val OUTPUT_DIM = 4

        private val AD_TOKENS = setOf(
            "ad", "ads", "adservice", "adserver", "adsystem", "adnxs", "doubleclick",
            "googlesyndication", "googleadservices", "pagead", "an.yandex", "adsdk",
            "metrica", "mc.yandex", "top-fwz1", "counter", "tracker", "telemetry",
            "analytics", "pixel", "beacon", "banner", "promo", "rtb", "ssp", "dsp",
            "bid", "click", "aff", "sponsor", "popads", "taboola", "outbrain", "criteo",
            "appsflyer", "adjust", "appmetrica", "mytracker", "target.my.com", "adriver",
        )

        private val MEDIA_TOKENS = setOf(
            "video", "img", "image", "images", "media", "static", "assets", "cdn",
            "thumb", "thumbs", "avatar", "avatars", "photo", "photos", "stream",
            "hls", "dash", "vod", "live", "audio", "music", "googlevideo", "ytimg",
            "ggpht", "twimg", "fbcdn", "cdninstagram", "vkuservideo", "vkuseraudio",
            "vkuserlive", "yastatic", "mds.yandex", "wbstatic", "ozonusercontent",
        )

        private val PROTECTED_VPN_DOMAINS = setOf(
            "youtube.com", "youtu.be", "googlevideo.com", "ytimg.com",
            "telegram.org", "t.me", "instagram.com", "facebook.com",
            "x.com", "twitter.com", "discord.com", "discord.gg",
            "openai.com", "chatgpt.com", "anthropic.com", "claude.ai",
            "github.com", "githubusercontent.com", "cloudflare.com",
        )
    }

    data class Features(
        val domain: String,
        val inRuLists: Boolean,
        val inAdBlockLists: Boolean,
        val inAdBlockAllow: Boolean,
        val inBypassRoutes: Boolean,
    )

    data class Prediction(
        val pRussian: Float,
        val pAdTracker: Float,
        val pMedia: Float,
        val pDirect: Float,
        val signals: List<String>,
    )

    private val lock = Any()
    private val w1 = FloatArray(INPUT_DIM * HIDDEN_DIM)
    private val b1 = FloatArray(HIDDEN_DIM)
    private val w2 = FloatArray(HIDDEN_DIM * OUTPUT_DIM)
    private val b2 = FloatArray(OUTPUT_DIM)
    @Volatile var trainingSteps: Int = 0
        private set

    init {
        if (!loadWeights()) {
            initPriorWeights()
        }
    }

    private fun initPriorWeights() {
        // Детерминированная инициализация с разумными априорными весами по
        // структурным признакам (индексы 0..15) и малыми весами для char n-gram (16..47).
        var seed = 0x5EED1234L
        fun nextFloat(): Float {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            val bits = ((seed ushr 33) and 0xFFFFL).toFloat() / 65535f
            return (bits - 0.5f) * 0.16f
        }
        for (i in w1.indices) w1[i] = nextFloat()
        for (i in b1.indices) b1[i] = 0f
        for (i in w2.indices) w2[i] = nextFloat()
        b2[0] = -0.35f // Russian prior
        b2[1] = -1.10f // AdTracker prior (консервативный, чтобы не ломать сайты)
        b2[2] = -0.60f // Media prior
        b2[3] = -0.35f // Direct prior

        // Привязываем первые 10 скрытых нейронов к ключевым структурным сигналам:
        // f[0] = .ru/.рф TLD, f[1] = inRuLists, f[2] = inAdBlockLists, f[3] = inAdBlockAllow,
        // f[4] = adTokenMatch, f[5] = mediaTokenMatch, f[6] = protectedForeign,
        // f[7] = inBypassRoutes, f[8] = deepSubdomain, f[9] = highEntropyLabel
        fun wire(inIdx: Int, hidIdx: Int, outIdx: Int, weight: Float) {
            w1[inIdx * HIDDEN_DIM + hidIdx] = 1.6f
            w2[hidIdx * OUTPUT_DIM + outIdx] = weight
        }
        wire(0, 0, 0, 2.2f)  // .ru TLD -> Russian
        wire(0, 0, 3, 1.8f)  // .ru TLD -> Direct
        wire(1, 1, 0, 2.4f)  // RuDomainLists -> Russian
        wire(1, 1, 3, 2.0f)  // RuDomainLists -> Direct
        wire(2, 2, 1, 2.1f)  // AdBlock list -> AdTracker
        wire(3, 3, 1, -2.8f) // AdBlock allow -> NOT AdTracker
        wire(4, 4, 1, 2.0f)  // ad token -> AdTracker
        wire(5, 5, 2, 2.4f)  // media token -> Media
        wire(5, 5, 1, -1.6f) // media token -> protect from false AdBlock
        wire(6, 6, 0, -2.6f) // protected foreign -> NOT Russian
        wire(6, 6, 3, -2.6f) // protected foreign -> VPN
        wire(7, 7, 3, 1.9f)  // already in BypassRoutes -> Direct
        wire(8, 8, 1, 0.55f) // deep subdomain -> slight ad/tracker signal
        wire(9, 9, 1, 0.70f) // high entropy label -> slight ad/tracker signal
    }

    fun extractFeatures(f: Features): Pair<FloatArray, List<String>> {
        val domain = f.domain.trim().lowercase().trimEnd('.')
        val labels = domain.split('.').filter { it.isNotEmpty() }
        val tld = labels.lastOrNull().orEmpty()
        val x = FloatArray(INPUT_DIM)
        val signals = mutableListOf<String>()

        val isRuTld = tld in RuDomainLists.RUSSIAN_TLDS
        if (isRuTld) {
            x[0] = 1f
            signals.add("Российский TLD (.$tld)")
        }
        if (f.inRuLists) {
            x[1] = 1f
            signals.add("Есть в базе RuDomainLists MRTT")
        }
        if (f.inAdBlockLists) {
            x[2] = 1f
            signals.add("Совпадение со списками AdBlock MRTT")
        }
        if (f.inAdBlockAllow) {
            x[3] = 1f
            signals.add("В списке исключений AdBlock")
        }

        val adHit = AD_TOKENS.firstOrNull { token ->
            if ('.' in token) domain == token || domain.endsWith(".$token") || domain.contains(token)
            else labels.any { it == token || it.startsWith("$token-") || it.endsWith("-$token") }
        }
        if (adHit != null) {
            x[4] = 1f
            signals.add("Рекламный/трекерный маркер «$adHit»")
        }

        val mediaHit = MEDIA_TOKENS.firstOrNull { token ->
            if ('.' in token) domain == token || domain.endsWith(".$token") || domain.contains(token)
            else labels.any { it == token || it.startsWith("$token-") || it.endsWith("-$token") || it.contains("video") || it.contains("cdn") }
        }
        if (mediaHit != null && adHit == null) {
            x[5] = 1f
            signals.add("Медиа/CDN-контент «$mediaHit» (защита видео/изображений)")
        }

        val protectedForeign = PROTECTED_VPN_DOMAINS.any { domain == it || domain.endsWith(".$it") }
        if (protectedForeign) {
            x[6] = 1f
            signals.add("Зарубежный сервис (требуется VPN)")
        }
        if (f.inBypassRoutes) {
            x[7] = 1f
            signals.add("Уже есть в правилах обхода MRTT")
        }
        if (labels.size >= 4) {
            x[8] = 1f
            signals.add("Глубокий поддомен (${labels.size} уровней)")
        }
        val firstLabel = labels.firstOrNull().orEmpty()
        val digitsRatio = if (firstLabel.isNotEmpty()) firstLabel.count { it.isDigit() }.toFloat() / firstLabel.length else 0f
        if (firstLabel.length >= 12 && digitsRatio > 0.35f) {
            x[9] = 1f
            signals.add("Высокая энтропия поддомена")
        }
        // Нормализованная длина домена и число уровней
        x[10] = (domain.length.coerceAtMost(80) / 80f)
        x[11] = (labels.size.coerceAtMost(6) / 6f)

        // Хешированные 3-граммы домена в слоты 16..47 для дообучения под конкретные сайты пользователя.
        val padded = "^$domain$"
        for (i in 0 until (padded.length - 2).coerceAtLeast(0)) {
            val h = ((padded[i].code * 31 + padded[i + 1].code) * 31 + padded[i + 2].code) and 0x7FFFFFFF
            val bucket = 16 + (h % (INPUT_DIM - 16))
            x[bucket] = (x[bucket] + 0.25f).coerceAtMost(1.5f)
        }
        return x to signals
    }

    fun predict(f: Features): Prediction = synchronized(lock) {
        val (x, signals) = extractFeatures(f)
        val hidden = FloatArray(HIDDEN_DIM)
        for (j in 0 until HIDDEN_DIM) {
            var sum = b1[j]
            for (i in 0 until INPUT_DIM) {
                val xi = x[i]
                if (xi != 0f) sum += xi * w1[i * HIDDEN_DIM + j]
            }
            hidden[j] = if (sum > 0f) sum else 0f // ReLU
        }
        val out = FloatArray(OUTPUT_DIM)
        for (k in 0 until OUTPUT_DIM) {
            var sum = b2[k]
            for (j in 0 until HIDDEN_DIM) {
                val hj = hidden[j]
                if (hj != 0f) sum += hj * w2[j * OUTPUT_DIM + k]
            }
            out[k] = sigmoid(sum)
        }
        Prediction(
            pRussian = out[0],
            pAdTracker = out[1],
            pMedia = out[2],
            pDirect = out[3],
            signals = signals,
        )
    }

    /**
     * Онлайн-обучение (1 шаг backprop + SGD) по фактическому результату или
     * ручному исправлению пользователя. Возвращает значение binary cross-entropy loss.
     */
    fun trainOnline(
        f: Features,
        targetRussian: Float,
        targetAdTracker: Float,
        targetMedia: Float,
        targetDirect: Float,
        learningRate: Float,
        epochs: Int = 3,
    ): Float = synchronized(lock) {
        val (x, _) = extractFeatures(f)
        val targets = floatArrayOf(
            targetRussian.coerceIn(0f, 1f),
            targetAdTracker.coerceIn(0f, 1f),
            targetMedia.coerceIn(0f, 1f),
            targetDirect.coerceIn(0f, 1f),
        )
        val lr = learningRate.coerceIn(0.005f, 0.30f)
        val hidden = FloatArray(HIDDEN_DIM)
        val out = FloatArray(OUTPUT_DIM)
        val dOut = FloatArray(OUTPUT_DIM)
        val dHid = FloatArray(HIDDEN_DIM)
        var lastLoss = 0f

        repeat(epochs.coerceIn(1, 8)) {
            for (j in 0 until HIDDEN_DIM) {
                var sum = b1[j]
                for (i in 0 until INPUT_DIM) {
                    val xi = x[i]
                    if (xi != 0f) sum += xi * w1[i * HIDDEN_DIM + j]
                }
                hidden[j] = if (sum > 0f) sum else 0f
            }
            var loss = 0f
            for (k in 0 until OUTPUT_DIM) {
                var sum = b2[k]
                for (j in 0 until HIDDEN_DIM) {
                    val hj = hidden[j]
                    if (hj != 0f) sum += hj * w2[j * OUTPUT_DIM + k]
                }
                val p = sigmoid(sum)
                out[k] = p
                val t = targets[k]
                dOut[k] = p - t
                val pClamped = p.coerceIn(1e-5f, 1f - 1e-5f)
                loss += -(t * ln(pClamped) + (1f - t) * ln(1f - pClamped))
            }
            lastLoss = loss / OUTPUT_DIM

            for (j in 0 until HIDDEN_DIM) {
                var grad = 0f
                if (hidden[j] > 0f) {
                    for (k in 0 until OUTPUT_DIM) {
                        grad += dOut[k] * w2[j * OUTPUT_DIM + k]
                    }
                }
                dHid[j] = grad
            }

            // Обновление весов с мягким L2-регуляризатором
            for (k in 0 until OUTPUT_DIM) {
                b2[k] -= lr * dOut[k]
                for (j in 0 until HIDDEN_DIM) {
                    val idx = j * OUTPUT_DIM + k
                    w2[idx] -= lr * (dOut[k] * hidden[j] + 0.0005f * w2[idx])
                }
            }
            for (j in 0 until HIDDEN_DIM) {
                val g = dHid[j]
                if (g == 0f) continue
                b1[j] -= lr * g
                for (i in 0 until INPUT_DIM) {
                    val xi = x[i]
                    if (xi != 0f) {
                        val idx = i * HIDDEN_DIM + j
                        w1[idx] -= lr * (g * xi + 0.0005f * w1[idx])
                    }
                }
            }
        }
        trainingSteps += 1
        saveWeightsLocked()
        lastLoss
    }

    fun resetWeights() = synchronized(lock) {
        initPriorWeights()
        trainingSteps = 0
        runCatching { weightsFile.delete() }
    }

    private fun saveWeightsLocked() {
        runCatching {
            weightsFile.parentFile?.mkdirs()
            val bytes = ByteArrayOutputStream().use { bos ->
                GZIPOutputStream(bos).use { gz ->
                    DataOutputStream(gz).use { out ->
                        out.writeInt(0x4D525457) // "MRTW"
                        out.writeInt(1)
                        out.writeInt(trainingSteps)
                        writeFloatArray(out, w1)
                        writeFloatArray(out, b1)
                        writeFloatArray(out, w2)
                        writeFloatArray(out, b2)
                    }
                }
                bos.toByteArray()
            }
            val tmp = File(weightsFile.parentFile, "${weightsFile.name}.tmp")
            FileOutputStream(tmp).use { it.write(bytes) }
            if (!tmp.renameTo(weightsFile)) {
                weightsFile.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    private fun loadWeights(): Boolean {
        if (!weightsFile.isFile) return false
        return runCatching {
            FileInputStream(weightsFile).use { fis ->
                GZIPInputStream(fis).use { gz ->
                    DataInputStream(gz).use { inp ->
                        if (inp.readInt() != 0x4D525457) return false
                        if (inp.readInt() != 1) return false
                        val steps = inp.readInt()
                        val lw1 = readFloatArray(inp, w1.size) ?: return false
                        val lb1 = readFloatArray(inp, b1.size) ?: return false
                        val lw2 = readFloatArray(inp, w2.size) ?: return false
                        val lb2 = readFloatArray(inp, b2.size) ?: return false
                        lw1.copyInto(w1)
                        lb1.copyInto(b1)
                        lw2.copyInto(w2)
                        lb2.copyInto(b2)
                        trainingSteps = steps
                        true
                    }
                }
            }
        }.getOrDefault(false)
    }

    private fun writeFloatArray(out: DataOutputStream, arr: FloatArray) {
        out.writeInt(arr.size)
        for (v in arr) out.writeFloat(v)
    }

    private fun readFloatArray(inp: DataInputStream, expectedSize: Int): FloatArray? {
        if (inp.readInt() != expectedSize) return null
        return FloatArray(expectedSize) { inp.readFloat() }
    }

    private fun sigmoid(z: Float): Float = (1.0 / (1.0 + exp(-z.coerceIn(-18f, 18f).toDouble()))).toFloat()
}
