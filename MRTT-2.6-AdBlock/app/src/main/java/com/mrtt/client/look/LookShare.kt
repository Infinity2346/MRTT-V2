package com.mrtt.client

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Тема приложения: светлая или тёмная, палитра, системные цвета. */
internal data class LookTheme(val mode: String, val palette: String, val dynamic: Boolean)

/** Оформление от друга. Конфигов, адресов и дня рождения в нём нет. */
internal data class SharedLook(val look: LookSettings, val theme: LookTheme, val picture: Bitmap?,
    /** В новой версии MRTT есть то, чего нет в этой. */
    val partial: Boolean)

internal object LookShare {
    const val SCHEME = "mrttlook://"
    private const val VERSION = 1
    private const val MAX_JSON = 16 * 1024
    private val modes = setOf("system", "light", "dark")
    private val palettes = setOf("mrtt", "indigo", "forest", "espresso")
    private val known = LookSettings().toJson(full = false).keys().asSequence().toSet()

    fun encode(look: LookSettings, theme: LookTheme, withPicture: Boolean): String = JSONObject()
        .put("v", VERSION)
        .put("look", look.copy(picture = withPicture && look.picture).toJson(full = false))
        .put("theme", JSONObject().put("mode", theme.mode).put("palette", theme.palette).put("dynamic", theme.dynamic))
        .toString()

    fun link(look: LookSettings, theme: LookTheme): String {
        val raw = encode(look, theme, withPicture = false).toByteArray(Charsets.UTF_8)
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        val out = ByteArray(raw.size + 64)
        deflater.setInput(raw); deflater.finish()
        val size = deflater.deflate(out)
        deflater.end()
        return SCHEME + Base64.getUrlEncoder().withoutPadding().encodeToString(out.copyOf(size))
    }

    fun parseLink(link: String, base: LookSettings): SharedLook {
        val text = link.trim()
        require(text.startsWith(SCHEME, ignoreCase = true) && text.length <= 8192) { "Это не оформление MRTT" }
        val packed = Base64.getUrlDecoder().decode(text.drop(SCHEME.length).trimEnd('/'))
        val inflater = Inflater(true)
        val out = ByteArray(MAX_JSON + 1)
        inflater.setInput(packed)
        var size = 0
        while (size < out.size) {
            val count = inflater.inflate(out, size, out.size - size)
            if (count <= 0) break
            size += count
        }
        inflater.end()
        require(size in 1..MAX_JSON) { "Оформление повреждено" }
        return parse(String(out, 0, size, Charsets.UTF_8), null, base)
    }

    /** Чужие данные: берётся только известное, остальное отбрасывается. */
    fun parse(json: String, picture: Bitmap?, base: LookSettings): SharedLook {
        val document = JSONObject(json)
        require(document.optInt("v") >= 1) { "Это не оформление MRTT" }
        val body = requireNotNull(document.optJSONObject("look")) { "Это не оформление MRTT" }
        val theme = document.optJSONObject("theme") ?: JSONObject()
        // Своя обрезка картинки друга имеет смысл только вместе с его картинкой.
        val look = LookSettings.fromJson(body, base, full = false).copy(picture = picture != null)
        return SharedLook(
            look,
            LookTheme(theme.optString("mode").takeIf { it in modes } ?: "system",
                theme.optString("palette").takeIf { it in palettes } ?: "mrtt",
                theme.opt("dynamic") as? Boolean ?: false),
            picture,
            partial = document.optInt("v") > VERSION || body.keys().asSequence().any { it !in known },
        )
    }

    /** Файл: настройки и картинка. Картинка уже без места и даты съёмки. */
    fun file(context: Context, look: LookSettings, theme: LookTheme, withPicture: Boolean): File {
        val folder = File(context.cacheDir, "look").apply { mkdirs() }
        val result = File(folder, "MRTT.mrttlook")
        ZipOutputStream(result.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("look.json"))
            zip.write(encode(look, theme, withPicture).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            val picture = LookPicture.file(context)
            if (withPicture && look.picture && picture.isFile) {
                zip.putNextEntry(ZipEntry("picture.jpg"))
                picture.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return result
    }

    /** Файл похож на оформление, а не на конфиг. */
    fun looksLikeFile(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            input.read() == 'P'.code && input.read() == 'K'.code
        } == true
    }.getOrDefault(false)

    fun parseFile(context: Context, uri: Uri, base: LookSettings): SharedLook =
        requireNotNull(context.contentResolver.openInputStream(uri)) { "Не удалось открыть файл" }.use { readZip(it, base) }

    private fun readZip(input: InputStream, base: LookSettings): SharedLook {
        var json: String? = null
        var picture: ByteArray? = null
        ZipInputStream(BufferedInputStream(input)).use { zip ->
            repeat(4) {
                val entry = zip.nextEntry ?: return@repeat
                when (entry.name) {
                    "look.json" -> json = String(zip.readLimited(MAX_JSON), Charsets.UTF_8)
                    "picture.jpg" -> picture = zip.readLimited(LookPicture.MAX_BYTES)
                }
            }
        }
        val bitmap = picture?.let { LookPicture.decodeShared(ByteArrayInputStream(it)) }
        return parse(requireNotNull(json) { "Это не оформление MRTT" }, bitmap, base)
    }

    private fun InputStream.readLimited(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) return out.toByteArray()
            require(out.size() + count <= limit) { "Файл слишком большой" }
            out.write(buffer, 0, count)
        }
    }

    private const val MINE = "mine"
    private fun prefs(context: Context) = context.getSharedPreferences("mrtt_look", Context.MODE_PRIVATE)
    fun hasMine(context: Context) = prefs(context).contains(MINE)

    /** Ставит оформление друга. Прежний вид сохраняется для «Вернуть моё». */
    suspend fun apply(context: Context, store: SettingsStore, shared: SharedLook, current: LookTheme) {
        val old = LookStore.get(context)
        if (!hasMine(context)) {
            LookPicture.backup(context)
            prefs(context).edit().putString(MINE, JSONObject().put("look", old.toJson(full = true)).put("theme",
                JSONObject().put("mode", current.mode).put("palette", current.palette).put("dynamic", current.dynamic)).toString()).apply()
        }
        shared.picture?.let { LookPicture.write(context, it) }
        LookStore.update(context) {
            shared.look.copy(chosen = it.chosen, birthday = it.birthday, holidayIcon = it.holidayIcon, pictureVersion = System.currentTimeMillis())
        }
        setTheme(store, shared.theme)
    }

    suspend fun restore(context: Context, store: SettingsStore) {
        val saved = JSONObject(prefs(context).getString(MINE, null) ?: return)
        LookPicture.restore(context)
        LookStore.update(context) {
            LookSettings.fromJson(saved.getJSONObject("look"), LookSettings(), full = true).copy(pictureVersion = System.currentTimeMillis())
        }
        val theme = saved.getJSONObject("theme")
        setTheme(store, LookTheme(theme.optString("mode", "system"), theme.optString("palette", "mrtt"), theme.optBoolean("dynamic")))
        prefs(context).edit().remove(MINE).apply()
    }

    private suspend fun setTheme(store: SettingsStore, theme: LookTheme) {
        store.saveThemeMode(theme.mode)
        store.saveThemePalette(theme.palette)
        store.saveDynamicColor(theme.dynamic)
    }
}
