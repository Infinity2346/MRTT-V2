package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartAiApiClientEndpointTest {

    @Test
    fun buildsChatEndpointFromBaseUrl() {
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            SmartAiApiClient.buildApiUrl("https://api.example.com/v1/", "chat/completions"),
        )
    }

    @Test
    fun convertsEndpointSpecificUrlsWithoutDuplicatingSuffix() {
        assertEquals(
            "https://api.example.com/v1/responses",
            SmartAiApiClient.buildApiUrl("https://api.example.com/v1/chat/completions/", "responses"),
        )
        assertEquals(
            "https://api.example.com/v1/models",
            SmartAiApiClient.buildApiUrl("https://api.example.com/v1/responses/", "models"),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            SmartAiApiClient.buildApiUrl("https://api.example.com/v1/models/", "chat/completions"),
        )
    }

    @Test
    fun responsesSelectionMatchesPresetAndKnownHost() {
        assertTrue(SmartAiApiClient.useResponsesApi("https://api.example.com/v1", "openminds"))
        assertTrue(SmartAiApiClient.useResponsesApi("https://openminds.one/v1", "custom"))
        assertFalse(SmartAiApiClient.useResponsesApi("https://api.example.com/v1", "custom"))
    }
}
