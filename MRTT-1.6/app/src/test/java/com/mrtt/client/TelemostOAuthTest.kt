package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelemostOAuthTest {
    private val token = "ya29.a0AfH6SMA_example-access-token"

    @Test
    fun acceptsRawAccessToken() {
        assertEquals(token, extractYandexAccessToken(token))
    }

    @Test
    fun extractsAccessTokenFromVerificationUrlFragment() {
        val url = "https://oauth.yandex.ru/verification_code#access_token=$token&token_type=bearer&expires_in=31536000"
        assertEquals(token, extractYandexAccessToken(url))
    }

    @Test
    fun extractsEncodedAccessTokenFromQueryOrPastedFragment() {
        val encoded = "token%2Dwith%2Dsafe%2Dcharacters%2D123456"
        assertEquals("token-with-safe-characters-123456",
            extractYandexAccessToken("https://oauth.yandex.ru/verification_code?access_token=$encoded"))
        assertEquals("token-with-safe-characters-123456",
            extractYandexAccessToken("#access_token=$encoded&state=ignored"))
    }

    @Test
    fun rejectsMissingOrMalformedTokenAndNeverTreatsCodeAsAccessToken() {
        assertNull(extractYandexAccessToken(""))
        assertNull(extractYandexAccessToken("https://oauth.yandex.ru/verification_code?code=abc123"))
        assertNull(extractYandexAccessToken("access_token=short"))
        assertNull(extractYandexAccessToken("token containing whitespace and enough length"))
        assertNull(extractYandexAccessToken("https://example.invalid/?access_token=$token"))
    }
}
