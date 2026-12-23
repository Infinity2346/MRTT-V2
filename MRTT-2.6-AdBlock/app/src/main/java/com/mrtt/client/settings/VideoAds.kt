package com.mrtt.client

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Реклама внутри видеоплееров Kodik. Плеер отдаёт рекламу с того же адреса, что
 * и видео, поэтому по домену её не отрезать: Go должен прочитать страницу плеера
 * и список кусков видео. Для этого на телефоне нужен сертификат, который
 * создаётся здесь же, лежит только в памяти приложения и действует лишь для
 * доменов Kodik (go_client/video_ads.go).
 */
internal object VideoAds {
    private const val PREFS = "video_ads"
    private const val ENABLED = "enabled"
    const val CERT_NAME = "MRTT-Kodik.crt"

    fun dir(context: Context): File = File(context.filesDir, "video-ads")

    private fun certificate(context: Context): File = File(dir(context), "video-ca.crt")

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false) &&
            certificate(context).isFile

    /** Включает или выключает вырезание; при первом включении создаёт сертификат. */
    fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled) ensureCertificate(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
        TunnelManager.setVideoAds(context)
    }

    private fun ensureCertificate(context: Context) {
        if (certificate(context).isFile) return
        val folder = dir(context).apply { mkdirs() }
        val libs = context.applicationInfo.nativeLibraryDir
        val process = ProcessBuilder("$libs/libclient.so", "-video-ca", folder.absolutePath)
            .redirectErrorStream(true)
            .apply { environment()["LD_LIBRARY_PATH"] = libs }
            .start()
        // Go слушает stdin и сам завершится, создав сертификат.
        val finished = process.waitFor(20, TimeUnit.SECONDS)
        if (!finished) process.destroy()
        check(finished && certificate(context).isFile) { "Не удалось создать сертификат" }
    }

    /**
     * Android 11+ не даёт приложению поставить сертификат само: файл кладётся в
     * «Загрузки», установить его пользователь должен в настройках телефона.
     */
    fun saveCertificateToDownloads(context: Context) {
        ensureCertificate(context)
        val bytes = certificate(context).readBytes()
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val target = resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, CERT_NAME)
                    put(MediaStore.Downloads.MIME_TYPE, "application/x-x509-ca-cert")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                },
            ) ?: error("Не удалось создать файл в «Загрузках»")
            (resolver.openOutputStream(target) ?: error("Не удалось записать файл в «Загрузки»")).use { it.write(bytes) }
        } else {
            // Android 9 ставит сертификат прямо из приложения, файл не нужен.
            val intent = android.security.KeyChain.createInstallIntent()
                .putExtra(android.security.KeyChain.EXTRA_CERTIFICATE, pemToDer(bytes))
                .putExtra(android.security.KeyChain.EXTRA_NAME, "MRTT Kodik")
            if (context !is Activity) intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    private fun pemToDer(pem: ByteArray): ByteArray =
        java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(pem.inputStream()).encoded
}
