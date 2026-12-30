package com.mrtt.client

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** Обрезка своей картинки: увеличение и точка снимка (0..1), которая стоит в центре экрана. */
internal data class PictureCrop(val zoom: Float = 1f, val x: Float = .5f, val y: Float = .5f)

/** Настройки вида. В них нет ничего о конфигах, серверах и аккаунтах. */
internal data class LookSettings(
    val timeOfDay: Boolean = true,
    val liveSpeed: Boolean = true,
    val serviceColor: Boolean = true,
    val planet: Boolean = true,
    val holidays: Boolean = true,
    val holidayBackground: Boolean = true,
    val holidayButton: Boolean = true,
    val holidayWidget: Boolean = true,
    /** null — ещё не спрашивали: на некоторых рабочих столах значок при смене переставляется. */
    val holidayIcon: Boolean? = null,
    val holidaysOff: Set<String> = emptySet(),
    /** Праздник, выбранный вручную: стоит в любой день, пока не вернут «по дате». Пусто — по дате. */
    val chosen: String = "",
    val birthday: String = "",
    val picture: Boolean = false,
    val pictureDim: Float = .45f,
    val pictureBlur: Float = .2f,
    val tall: PictureCrop = PictureCrop(),
    val wide: PictureCrop = PictureCrop(),
    /** Растёт при смене файла картинки, чтобы экран её перечитал. */
    val pictureVersion: Long = 0L,
) {
    fun holidayOn(day: LocalDate = LocalDate.now()): Holiday? =
        if (holidays) Holiday.byId(chosen) ?: Holiday.at(day, holidaysOff, birthday) else null

    /** Выбрать праздник вручную. Если фон и кнопка были выключены, включаем: иначе выбора не видно. */
    fun choose(holiday: Holiday?): LookSettings {
        if (holiday == null) return copy(chosen = "")
        val hidden = !holidayBackground && !holidayButton
        return copy(
            chosen = holiday.id, holidays = true,
            holidayBackground = holidayBackground || hidden, holidayButton = holidayButton || hidden,
            // Значок меняется вместе с фоном. Выключенный уже после выбора праздника не трогаем.
            holidayIcon = if (chosen.isEmpty()) true else holidayIcon ?: true,
        )
    }

    /** full = false — для друга: без дня рождения, выбранного праздника и ответа о значке. */
    fun toJson(full: Boolean): JSONObject = JSONObject()
        .put("time", timeOfDay).put("speed", liveSpeed).put("service", serviceColor).put("planet", planet)
        .put("holidays", holidays).put("hBack", holidayBackground).put("hButton", holidayButton)
        .put("hWidget", holidayWidget).put("off", JSONArray(holidaysOff.sorted()))
        .put("picture", picture).put("dim", pictureDim.toDouble()).put("blur", pictureBlur.toDouble())
        .put("tall", cropJson(tall)).put("wide", cropJson(wide))
        .apply {
            if (full) {
                holidayIcon?.let { put("hIcon", it) }
                put("chosen", chosen).put("birthday", birthday).put("version", pictureVersion)
            }
        }

    companion object {
        /** Чего в записи нет или что испорчено, берётся из base. */
        fun fromJson(json: JSONObject, base: LookSettings, full: Boolean): LookSettings {
            fun flag(key: String, old: Boolean) = json.opt(key) as? Boolean ?: old
            fun part(key: String, old: Float) = (json.opt(key) as? Number)?.toFloat()?.takeIf { it in 0f..1f } ?: old
            fun crop(key: String, old: PictureCrop) = json.optJSONObject(key)?.let {
                fun number(name: String, range: ClosedFloatingPointRange<Float>, default: Float) =
                    (it.opt(name) as? Number)?.toFloat()?.takeIf { value -> value in range } ?: default
                PictureCrop(number("z", 1f..MAX_ZOOM, old.zoom), number("x", 0f..1f, old.x), number("y", 0f..1f, old.y))
            } ?: old
            return LookSettings(
                timeOfDay = flag("time", base.timeOfDay),
                liveSpeed = flag("speed", base.liveSpeed),
                serviceColor = flag("service", base.serviceColor),
                planet = flag("planet", base.planet),
                holidays = flag("holidays", base.holidays),
                holidayBackground = flag("hBack", base.holidayBackground),
                holidayButton = flag("hButton", base.holidayButton),
                holidayWidget = flag("hWidget", base.holidayWidget),
                holidayIcon = if (full) json.opt("hIcon") as? Boolean else base.holidayIcon,
                holidaysOff = json.optJSONArray("off")?.let { list ->
                    (0 until minOf(list.length(), 32)).mapNotNull { Holiday.byId(list.optString(it))?.id }.toSet()
                } ?: base.holidaysOff,
                chosen = if (full) Holiday.byId(json.optString("chosen"))?.id.orEmpty() else base.chosen,
                birthday = if (full) json.optString("birthday") else base.birthday,
                picture = flag("picture", base.picture),
                pictureDim = part("dim", base.pictureDim),
                pictureBlur = part("blur", base.pictureBlur),
                tall = crop("tall", base.tall),
                wide = crop("wide", base.wide),
                pictureVersion = if (full) json.optLong("version") else base.pictureVersion,
            )
        }

        const val MAX_ZOOM = 4f

        private fun cropJson(crop: PictureCrop) = JSONObject()
            .put("z", crop.zoom.toDouble()).put("x", crop.x.toDouble()).put("y", crop.y.toDouble())
    }
}

/** Вид приложения. Обычные SharedPreferences: виджету и плитке он нужен сразу, без корутин. */
internal object LookStore {
    private const val PREFS = "mrtt_look"
    private const val KEY = "look"
    private val state = MutableStateFlow<LookSettings?>(null)

    fun flow(context: Context): StateFlow<LookSettings?> {
        get(context)
        return state.asStateFlow()
    }

    @Synchronized
    fun get(context: Context): LookSettings = state.value ?: read(context).also { state.value = it }

    @Synchronized
    fun update(context: Context, change: (LookSettings) -> LookSettings) {
        val old = get(context)
        val next = change(old)
        if (next == old) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, next.toJson(full = true).toString()).apply()
        state.value = next
        if (next.holidayOn() != old.holidayOn() || next.holidayWidget != old.holidayWidget) LookReceiver.refresh(context)
        // Значок сменится, когда MRTT уйдёт с экрана.
        if (next.holidayOn() != old.holidayOn() || next.holidayIcon != old.holidayIcon) LookReceiver.schedule(context)
    }

    private fun read(context: Context): LookSettings = runCatching {
        val text = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return LookSettings()
        LookSettings.fromJson(JSONObject(text), LookSettings(), full = true)
    }.getOrDefault(LookSettings())
}
