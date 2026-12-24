package com.mrtt.client

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.MonthDay
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** Праздники, под которые MRTT меняет фон, кнопку, значок, виджет и плитку. */
internal enum class Holiday(val id: String, val title: String, val dates: String, val art: Int, val alias: String) {
    BIRTHDAY("birthday", "День рождения", "свой день", R.drawable.ic_holiday_birthday, "IconBirthday"),
    EASTER("easter", "Пасха", "дата считается сама", R.drawable.ic_holiday_easter, "IconEaster"),
    CHRISTMAS("christmas", "Рождество", "7 января", R.drawable.ic_holiday_christmas, "IconChristmas"),
    VALENTINE("valentine", "День влюблённых", "14 февраля", R.drawable.ic_holiday_valentine, "IconValentine"),
    FEB23("feb23", "23 Февраля", "23 февраля", R.drawable.ic_holiday_feb23, "IconFeb23"),
    MARCH8("march8", "8 Марта", "8 марта", R.drawable.ic_holiday_march8, "IconMarch8"),
    COSMONAUTICS("cosmonautics", "День космонавтики", "12 апреля", R.drawable.ic_holiday_cosmonautics, "IconCosmonautics"),
    MAY1("may1", "1 Мая", "1 мая", R.drawable.ic_holiday_may1, "IconMay1"),
    VICTORY("victory", "День Победы", "9 мая", R.drawable.ic_holiday_victory, "IconVictory"),
    SUMMER("summer", "Начало лета", "1 июня", R.drawable.ic_holiday_summer, "IconSummer"),
    RUSSIA("russia", "День России", "12 июня", R.drawable.ic_holiday_russia, "IconRussia"),
    SEPTEMBER1("september1", "1 Сентября", "1 сентября", R.drawable.ic_holiday_september1, "IconSeptember1"),
    HALLOWEEN("halloween", "Хэллоуин", "31 октября", R.drawable.ic_holiday_halloween, "IconHalloween"),
    OLD_NEW_YEAR("old_new_year", "Старый Новый год", "13–14 января", R.drawable.ic_holiday_old_new_year, "IconOldNewYear"),
    MASLENITSA("maslenitsa", "Масленица", "дата считается сама", R.drawable.ic_holiday_maslenitsa, "IconMaslenitsa"),
    NEW_YEAR("new_year", "Новый год", "20 декабря – 6 января", R.drawable.ic_holiday_new_year, "IconNewYear");

    val widgetBackground: Int
        get() = when (this) {
            BIRTHDAY -> R.drawable.widget_bg_birthday
            EASTER -> R.drawable.widget_bg_easter
            CHRISTMAS -> R.drawable.widget_bg_christmas
            VALENTINE -> R.drawable.widget_bg_valentine
            FEB23 -> R.drawable.widget_bg_feb23
            MARCH8 -> R.drawable.widget_bg_march8
            COSMONAUTICS -> R.drawable.widget_bg_cosmonautics
            MAY1 -> R.drawable.widget_bg_may1
            VICTORY -> R.drawable.widget_bg_victory
            SUMMER -> R.drawable.widget_bg_summer
            RUSSIA -> R.drawable.widget_bg_russia
            SEPTEMBER1 -> R.drawable.widget_bg_september1
            HALLOWEEN -> R.drawable.widget_bg_halloween
            OLD_NEW_YEAR -> R.drawable.widget_bg_old_new_year
            MASLENITSA -> R.drawable.widget_bg_maslenitsa
            NEW_YEAR -> R.drawable.widget_bg_new_year
        }

    /** Идёт ли праздник в этот день. birthday — «ММ-ДД». */
    fun on(day: LocalDate, birthday: String = ""): Boolean {
        val m = day.monthValue
        val d = day.dayOfMonth
        return when (this) {
            BIRTHDAY -> birthdayOn(day, birthday)
            EASTER -> day == orthodoxEaster(day.year)
            CHRISTMAS -> m == 1 && d == 7
            VALENTINE -> m == 2 && d == 14
            FEB23 -> m == 2 && d == 23
            MARCH8 -> m == 3 && d == 8
            COSMONAUTICS -> m == 4 && d == 12
            MAY1 -> m == 5 && d == 1
            VICTORY -> m == 5 && d == 9
            SUMMER -> m == 6 && d == 1
            RUSSIA -> m == 6 && d == 12
            SEPTEMBER1 -> m == 9 && d == 1
            HALLOWEEN -> m == 10 && d == 31
            OLD_NEW_YEAR -> m == 1 && d in 13..14
            MASLENITSA -> ChronoUnit.DAYS.between(day, orthodoxEaster(day.year)) in 49..55
            NEW_YEAR -> m == 12 && d >= 20 || m == 1 && d <= 6
        }
    }

    companion object {
        fun byId(id: String): Holiday? = entries.firstOrNull { it.id == id }

        /** Порядок в списке и есть порядок важности: свой день, Пасха, один день, несколько дней. */
        fun at(day: LocalDate, off: Set<String> = emptySet(), birthday: String = ""): Holiday? =
            entries.firstOrNull { it.id !in off && it.on(day, birthday) }

        private fun birthdayOn(day: LocalDate, birthday: String): Boolean {
            val date = runCatching { MonthDay.parse("--$birthday") }.getOrNull() ?: return false
            // 29 февраля в обычный год отмечаем 28-го.
            return date.atYear(day.year) == day
        }
    }
}

/** Православная Пасха: юлианский расчёт со сдвигом на 13 дней (верно до 2099 года). */
internal fun orthodoxEaster(year: Int): LocalDate {
    val d = (19 * (year % 19) + 15) % 30
    val e = (2 * (year % 4) + 4 * (year % 7) - d + 34) % 7
    val month = (d + e + 114) / 31
    val day = (d + e + 114) % 31 + 1
    return LocalDate.of(year, month, day).plusDays(13)
}

/** Сколько миллисекунд до местной полуночи. */
internal fun millisToMidnight(now: ZonedDateTime = ZonedDateTime.now()): Long =
    ChronoUnit.MILLIS.between(now, now.toLocalDate().plusDays(1).atStartOfDay(now.zone)).coerceAtLeast(1L)

/** Последние 10 секунд года; null — ещё рано. */
internal fun newYearCountdown(now: LocalDateTime): Int? =
    if (now.monthValue == 12 && now.dayOfMonth == 31 && now.hour == 23 && now.minute == 59 && now.second >= 50) 60 - now.second else null

/** Вечером и ночью огни и салют ярче. */
internal fun eveningGlow(now: LocalDateTime): Float = when (now.hour) {
    in 7..16 -> .45f
    17, 6 -> .7f
    else -> 1f
}
