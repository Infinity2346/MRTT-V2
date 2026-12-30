package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalDoctorTest {
    @Test
    fun findsKnownReasons() {
        val password = JournalDoctor.diagnose("12:00:00 [ВОРКЕР #1] Ошибка\n12:00:01 FATAL_AUTH: неверный пароль подключения")!!
        assertTrue(password.why.contains("Пароль"))
        assertEquals(JournalDoctor.Fix.NONE, password.fix)
        assertTrue(password.line.contains("FATAL_AUTH"))
        assertEquals(JournalDoctor.Fix.AUTO_DNS,
            JournalDoctor.diagnose("[DNS] Выбранный DNS не отвечает — запросы идут через Яндекс (77.88.8.8)")!!.fix)
        assertEquals(JournalDoctor.Fix.RECONNECT, JournalDoctor.diagnose("[ВОРКЕР #3] Сервер не отвечает 31 с — поток мёртв")!!.fix)
    }

    /** Ошибка до удачного подключения уже не причина, а незнакомую строку нельзя объяснять выдумкой. */
    @Test
    fun staysHonest() {
        assertNull(JournalDoctor.diagnose("[ГРУППА #1] Flood control\n[ВОРКЕР #1] [READY] Туннель готов к работе ✓\n[СЕТЬ] всё спокойно"))
        assertNull(JournalDoctor.diagnose("[ВОРКЕР #2] Ошибка Reader: странная ошибка"))
    }

    @Test
    fun digestIsShortAndPrivate() {
        val journal = (1..8000).joinToString("\n") { "12:00:00 [ВОРКЕР #$it] Ошибка соединения с 13.141.51.231:56000" } +
            "\n[TURN] Ошибка: аккаунт vk1 не ответил, my-site.example.ru, user@mail.ru, https://a.b/c?token=1" +
            "\n[SRV] fd00:1:2::5 отказ «Мой сервер» abcdefghijklmnopqrstuvwxyz012345"
        val digest = JournalDoctor.digest(journal)
        assertTrue(digest.lines().size <= 24)
        for (secret in listOf("13.141", "vk1", "example", "mail.ru", "token", "fd00", "Мой сервер", "abcdefghij"))
            assertFalse(secret, digest.contains(secret))
        assertTrue(digest.contains("Ошибка"))
    }

    @Test
    fun understandsQuestions() {
        assertTrue(JournalDoctor.asksAbout("почему не подключилось?"))
        assertTrue(JournalDoctor.asksAbout("посмотри логи"))
        assertTrue(JournalDoctor.asksAbout("что с туннелем не так"))
        assertFalse(JournalDoctor.asksAbout("логика и диалоги"))
        assertFalse(JournalDoctor.asksAbout("зайди на сайт озон"))
    }
}
