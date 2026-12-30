package com.mrtt.client.ui

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.os.Build
import com.mrtt.client.BuildConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipFile

internal class ApkAssetExtractException(
    val shortMessage: String,
    val diagnosticLines: List<String>,
    cause: Throwable? = null,
) : Exception(shortMessage, cause)

private data class ZipEntryMeta(
    val method: Int,
    val compressedSize: Long,
    val size: Long,
    val crc: Long,
) {
    fun format(): String {
        val methodName = when (method) {
            0 -> "STORED"
            8 -> "DEFLATE"
            else -> "METHOD($method)"
        }
        val crcStr = if (crc >= 0L) String.format(Locale.US, "0x%08x", crc) else "n/a"
        return "$methodName comp=$compressedSize uncomp=$size crc=$crcStr"
    }
}

private fun formatThrowable(t: Throwable): String {
    val parts = mutableListOf<String>()
    var cur: Throwable? = t
    var depth = 0
    while (cur != null && depth < 3) {
        val msg = cur.message?.trim()?.takeIf { it.isNotEmpty() }
        parts += if (msg != null) "${cur.javaClass.simpleName}: $msg" else cur.javaClass.simpleName
        cur = cur.cause
        depth++
    }
    return parts.joinToString(" <- ")
}

private fun toHex(bytes: ByteArray): String =
    bytes.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }

private fun sha256File(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(256 * 1024)
    FileInputStream(file).use { input ->
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) md.update(buf, 0, n)
        }
    }
    return toHex(md.digest())
}

private fun copyCountingWithCrc(
    input: InputStream,
    output: OutputStream,
    onBytes: (Long) -> Unit,
): Pair<Long, Long> {
    val buf = ByteArray(64 * 1024)
    val crc = CRC32()
    var total = 0L
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        if (n > 0) {
            output.write(buf, 0, n)
            crc.update(buf, 0, n)
            total += n
            onBytes(total)
        }
    }
    return total to crc.value
}

private fun readZipEntryMeta(sourceDir: String, entryPath: String): ZipEntryMeta? =
    runCatching {
        ZipFile(sourceDir).use { zf ->
            val e = zf.getEntry(entryPath) ?: return null
            ZipEntryMeta(e.method, e.compressedSize, e.size, e.crc)
        }
    }.getOrNull()

private fun verifyExtracted(
    assetName: String,
    bytesRead: Long,
    actualCrc: Long,
    meta: ZipEntryMeta?,
) {
    if (bytesRead <= 0L) {
        throw IllegalStateException("APK asset '$assetName' пуст (0 байт)")
    }
    if (meta != null && meta.size >= 0L && bytesRead != meta.size) {
        throw IllegalStateException(
            "размер не совпал: прочитано $bytesRead, в ZIP ${meta.size}"
        )
    }
    if (meta != null && meta.crc >= 0L && actualCrc != meta.crc) {
        throw IllegalStateException(
            String.format(Locale.US, "CRC-32 не совпал: 0x%08x != 0x%08x", actualCrc, meta.crc)
        )
    }
}

/**
 * Извлекает ассет APK в [destination].
 * Сначала читает через [AssetManager.ACCESS_STREAMING] с проверкой размера и CRC-32;
 * при сбое (например, `szipinf : Error inflating asset: -3` на Android) автоматически
 * повторяет чтение напрямую из `base.apk` через [ZipFile], минуя `StreamingZipInflater`.
 */
internal fun extractApkAsset(
    context: Context,
    assetName: String,
    destination: File,
    onFallback: ((String) -> Unit)? = null,
) {
    val sourceDir = context.applicationInfo.sourceDir
    val entryPath = "assets/$assetName"
    val meta = sourceDir?.let { readZipEntryMeta(it, entryPath) }

    var primaryBytes = 0L
    val primaryError: Exception? = try {
        context.assets.open(assetName, AssetManager.ACCESS_STREAMING).use { input ->
            FileOutputStream(destination).use { output ->
                val (written, crc) = copyCountingWithCrc(input, output) { primaryBytes = it }
                verifyExtracted(assetName, written, crc, meta)
            }
        }
        return
    } catch (e: Exception) {
        runCatching { destination.delete() }
        e
    }

    var fallbackBytes = 0L
    val fallbackError: Exception? = try {
        if (sourceDir.isNullOrBlank()) {
            throw IllegalStateException("applicationInfo.sourceDir пуст")
        }
        ZipFile(sourceDir).use { zf ->
            val entry = zf.getEntry(entryPath)
                ?: throw IllegalStateException("запись '$entryPath' отсутствует в APK")
            val entryMeta = ZipEntryMeta(entry.method, entry.compressedSize, entry.size, entry.crc)
            zf.getInputStream(entry).use { input ->
                FileOutputStream(destination).use { output ->
                    val (written, crc) = copyCountingWithCrc(input, output) { fallbackBytes = it }
                    verifyExtracted(assetName, written, crc, entryMeta)
                    onFallback?.invoke(
                        String.format(
                            Locale.US,
                            "Ресурс %s извлечён через резервный ZipFile (%d B, crc=0x%08x); AssetManager: %s @ %d B",
                            assetName,
                            written,
                            crc,
                            formatThrowable(primaryError!!),
                            primaryBytes,
                        )
                    )
                }
            }
        }
        return
    } catch (e: Exception) {
        runCatching { destination.delete() }
        e
    }

    val pDesc = "${formatThrowable(primaryError!!)} @ $primaryBytes B"
    val fDesc = "${formatThrowable(fallbackError!!)} @ $fallbackBytes B"
    val lines = buildList {
        add("Ресурс: $entryPath (${meta?.format() ?: "метаданные недоступны"})")
        add("AssetManager: $pDesc")
        add("ZipFile fallback: $fDesc")
        addAll(apkIntegrityLines(context, includeAssetEntry = entryPath))
        add("Совет: перекачайте APK напрямую с GitHub Releases без переподписи и сверьте SHA-256.")
    }
    throw ApkAssetExtractException(
        shortMessage = "$assetName (AssetManager: $pDesc; ZipFile: $fDesc)",
        diagnosticLines = lines,
        cause = fallbackError,
    )
}

/**
 * Читает ассет APK в память с тем же CRC-32-контролем и резервным чтением через [ZipFile].
 */
internal fun readApkAssetBytes(context: Context, assetName: String): ByteArray {
    val sourceDir = context.applicationInfo.sourceDir
    val entryPath = "assets/$assetName"
    val meta = sourceDir?.let { readZipEntryMeta(it, entryPath) }

    val primaryError: Exception? = try {
        val out = ByteArrayOutputStream(meta?.size?.coerceIn(4096L, 32L * 1024L * 1024L)?.toInt() ?: 65536)
        context.assets.open(assetName, AssetManager.ACCESS_STREAMING).use { input ->
            val (written, crc) = copyCountingWithCrc(input, out) {}
            verifyExtracted(assetName, written, crc, meta)
        }
        return out.toByteArray()
    } catch (e: Exception) {
        e
    }

    if (sourceDir.isNullOrBlank()) throw primaryError!!
    return ZipFile(sourceDir).use { zf ->
        val entry = zf.getEntry(entryPath) ?: throw primaryError!!
        val entryMeta = ZipEntryMeta(entry.method, entry.compressedSize, entry.size, entry.crc)
        val out = ByteArrayOutputStream(entry.size.coerceIn(4096L, 32L * 1024L * 1024L).toInt())
        zf.getInputStream(entry).use { input ->
            val (written, crc) = copyCountingWithCrc(input, out) {}
            verifyExtracted(assetName, written, crc, entryMeta)
        }
        out.toByteArray()
    }
}

private fun inspectApkSigBlock(apkFile: File): String = runCatching {
    RandomAccessFile(apkFile, "r").use { raf ->
        val fileLen = raf.length()
        if (fileLen < 22L) return "файл слишком мал ($fileLen B)"
        val tailLen = minOf(fileLen, 65557L).toInt()
        val tail = ByteArray(tailLen)
        raf.seek(fileLen - tailLen)
        raf.readFully(tail)
        var eocdPos = -1
        for (i in tailLen - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() &&
                tail[i + 1] == 0x4b.toByte() &&
                tail[i + 2] == 0x05.toByte() &&
                tail[i + 3] == 0x06.toByte()
            ) {
                val cmtLen = ByteBuffer.wrap(tail, i + 20, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
                if (i + 22 + cmtLen == tailLen) {
                    eocdPos = i
                    break
                }
            }
        }
        if (eocdPos < 0) return "EOCD не найден"
        val bb = ByteBuffer.wrap(tail, eocdPos + 16, 4).order(ByteOrder.LITTLE_ENDIAN)
        val cdOffset = bb.int.toLong() and 0xffffffffL
        if (cdOffset < 24L || cdOffset > fileLen) return "нет APK Sig Block (cdOff=$cdOffset)"
        val footer = ByteArray(24)
        raf.seek(cdOffset - 24L)
        raf.readFully(footer)
        val magic = String(footer, 8, 16, Charsets.US_ASCII)
        if (magic != "APK Sig Block 42") return "нет APK Sig Block"
        val blockSize = ByteBuffer.wrap(footer, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
        val blockStart = cdOffset - 8L - blockSize
        if (blockStart < 0L || blockSize < 24L || blockSize > 4L * 1024L * 1024L) {
            return "некорректный размер APK Sig Block ($blockSize)"
        }
        val body = ByteArray((blockSize - 24L).toInt())
        raf.seek(blockStart + 8L)
        raf.readFully(body)
        val buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        var hasV2 = false
        var hasV3 = false
        var hasV31 = false
        while (buf.remaining() >= 12) {
            val pairLen = buf.long
            if (pairLen < 4L || pairLen > buf.remaining().toLong()) break
            val id = buf.int.toLong() and 0xffffffffL
            when (id) {
                0x7109871aL -> hasV2 = true
                0xf05368c0L -> hasV3 = true
                0x1b93ad61L -> hasV31 = true
            }
            buf.position(buf.position() + (pairLen - 4L).toInt())
        }
        "v2=${if (hasV2) "да" else "нет"}, v3=${if (hasV3) "да" else "нет"}, v3.1=${if (hasV31) "да" else "нет"}"
    }
}.getOrElse { "ошибка чтения: ${formatThrowable(it)}" }

internal fun apkIntegrityLines(
    context: Context,
    includeAssetEntry: String? = "assets/server-linux-amd64",
): List<String> = buildList {
    val sourceDir = context.applicationInfo.sourceDir
    val apkFile = sourceDir?.let { File(it) }
    val splitCount = context.applicationInfo.splitSourceDirs?.size ?: 0
    if (apkFile != null && apkFile.isFile) {
        val size = apkFile.length()
        val sha = runCatching { sha256File(apkFile) }.getOrElse { "ошибка (${formatThrowable(it)})" }
        add("APK: $size B, splits=$splitCount, SHA-256=$sha")
        val sigBlock = inspectApkSigBlock(apkFile)
        val metaSig = runCatching {
            ZipFile(apkFile).use { zf ->
                zf.entries().asSequence()
                    .map { it.name }
                    .filter {
                        it.startsWith("META-INF/") && (
                            it.endsWith(".MF") || it.endsWith(".SF") ||
                                it.endsWith(".RSA") || it.endsWith(".DSA") || it.endsWith(".EC")
                            )
                    }
                    .sorted()
                    .toList()
            }
        }.getOrElse { listOf("ошибка: ${formatThrowable(it)}") }
        val hasV1 = metaSig.any { it.endsWith(".SF") } &&
            metaSig.any { it.endsWith(".RSA") || it.endsWith(".DSA") || it.endsWith(".EC") }
        add("Схемы в APK: v1=${if (hasV1) "да" else "нет"}, $sigBlock (${metaSig.joinToString()})")
        if (includeAssetEntry != null) {
            val meta = readZipEntryMeta(apkFile.path, includeAssetEntry)
            add("Запись $includeAssetEntry: ${meta?.format() ?: "отсутствует"}")
        }
    } else {
        add("APK: недоступен (sourceDir=${sourceDir ?: "null"})")
    }

    val expected = BuildConfig.EXPECTED_SIGNER_SHA256.trim().lowercase(Locale.US)
    val signerInfo = runCatching {
        val pm = context.packageManager
        val pkg = context.packageName
        val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        }
        val signers = pi.signingInfo?.apkContentsSigners.orEmpty()
        if (signers.isEmpty()) {
            "нет сертификатов в PackageManager"
        } else {
            val cf = runCatching { CertificateFactory.getInstance("X.509") }.getOrNull()
            signers.joinToString("; ") { sig ->
                val raw = sig.toByteArray()
                val sha = toHex(MessageDigest.getInstance("SHA-256").digest(raw))
                val dn = cf?.let {
                    runCatching {
                        (it.generateCertificate(ByteArrayInputStream(raw)) as? X509Certificate)
                            ?.subjectX500Principal?.name
                    }.getOrNull()
                }
                val status = when {
                    expected.isEmpty() -> ""
                    sha.equals(expected, ignoreCase = true) -> " [OK: релизный ключ]"
                    else -> " [НЕСОВПАДЕНИЕ! ожидался ${expected.take(16)}… — APK переподписан]"
                }
                if (dn != null) "$sha ($dn)$status" else "$sha$status"
            }
        }
    }.getOrElse { "ошибка (${formatThrowable(it)})" }
    add("Сертификат подписи: $signerInfo")

    val installer = runCatching {
        val pm = context.packageManager
        val pkg = context.packageName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val src = pm.getInstallSourceInfo(pkg)
            "init=${src.initiatingPackageName ?: "null"}, inst=${src.installingPackageName ?: "null"}"
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(pkg) ?: "null"
        }
    }.getOrElse { "ошибка (${formatThrowable(it)})" }
    add("Установщик: $installer")
}
