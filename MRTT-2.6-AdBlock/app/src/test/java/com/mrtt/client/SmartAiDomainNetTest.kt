package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SmartAiDomainNetTest {

    @Test
    fun classifiesRussianForeignAdsAndProtectsMedia() {
        val weights = File.createTempFile("ai_weights_", ".json").apply { delete() }
        try {
            val net = OnDeviceDomainNet(weights)

            val ru = net.predict(
                OnDeviceDomainNet.Features(
                    domain = "gosuslugi.ru",
                    inRuLists = true,
                    inAdBlockLists = false,
                    inAdBlockAllow = false,
                    inBypassRoutes = false,
                )
            )
            assertTrue("Expected Russian high prob, got ${ru.pRussian}", ru.pRussian > 0.75f)
            assertTrue("Expected Direct high prob, got ${ru.pDirect}", ru.pDirect > 0.70f)
            assertTrue("Expected non-ad, got ${ru.pAdTracker}", ru.pAdTracker < 0.45f)

            val ad = net.predict(
                OnDeviceDomainNet.Features(
                    domain = "ads.doubleclick.net",
                    inRuLists = false,
                    inAdBlockLists = true,
                    inAdBlockAllow = false,
                    inBypassRoutes = false,
                )
            )
            assertTrue("Expected AdTracker high prob, got ${ad.pAdTracker}", ad.pAdTracker > 0.70f)

            val video = net.predict(
                OnDeviceDomainNet.Features(
                    domain = "rr1.googlevideo.com",
                    inRuLists = false,
                    inAdBlockLists = false,
                    inAdBlockAllow = false,
                    inBypassRoutes = false,
                )
            )
            assertTrue("Expected Media high prob, got ${video.pMedia}", video.pMedia > 0.60f)
            assertTrue("Expected video NOT flagged as ad, got ${video.pAdTracker}", video.pAdTracker < 0.45f)
            assertTrue("Expected YouTube video via VPN, got pDirect=${video.pDirect}", video.pDirect < 0.35f)
        } finally {
            weights.delete()
        }
    }

    @Test
    fun onlineLearningUpdatesWeightsAndPersists() {
        val weights = File.createTempFile("ai_train_", ".json").apply { delete() }
        try {
            val net = OnDeviceDomainNet(weights)
            val f = OnDeviceDomainNet.Features(
                domain = "custom-local-service.example",
                inRuLists = false,
                inAdBlockLists = false,
                inAdBlockAllow = false,
                inBypassRoutes = false,
            )
            val before = net.predict(f)
            net.trainOnline(
                f = f,
                targetRussian = 1f,
                targetAdTracker = 0f,
                targetMedia = 0f,
                targetDirect = 1f,
                learningRate = 0.15f,
                epochs = 8,
            )
            val after = net.predict(f)
            assertTrue("Expected pDirect to increase after training: ${before.pDirect} -> ${after.pDirect}", after.pDirect > before.pDirect)
            assertEquals(1, net.trainingSteps)

            // Reload from persisted weights file
            val reloaded = OnDeviceDomainNet(weights)
            assertEquals(1, reloaded.trainingSteps)
            val afterReload = reloaded.predict(f)
            assertEquals(after.pDirect, afterReload.pDirect, 1e-4f)
        } finally {
            weights.delete()
        }
    }

    @Test
    fun parsesValidGgufHeaderAndRejectsCorruptedFile() {
        val valid = File.createTempFile("qwen3_", ".gguf")
        val bad = File.createTempFile("bad_", ".gguf")
        try {
            val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            buf.put('G'.code.toByte()).put('G'.code.toByte()).put('U'.code.toByte()).put('F'.code.toByte())
            buf.putInt(3)
            buf.putLong(311L)
            buf.putLong(29L)
            valid.writeBytes(buf.array())

            val meta = GgufModelManager.parseGgufHeader(valid)
            assertEquals(3, meta.version)
            assertEquals(311L, meta.tensorCount)

            bad.writeText("<html>not a gguf file</html>")
            var failed = false
            try {
                GgufModelManager.parseGgufHeader(bad)
            } catch (_: IllegalStateException) {
                failed = true
            }
            assertTrue("Expected invalid GGUF to fail validation", failed)
        } finally {
            valid.delete()
            bad.delete()
        }
    }

    @Test
    fun adSignatureEngineDetectsPureAdsAndProtectsMedia() {
        val yandexAd = AdSignatureEngine.match("an.yandex.ru")
        assertTrue(yandexAd.isAd && yandexAd.confidence >= 0.95f)
        val doubleclick = AdSignatureEngine.match("pagead2.doubleclick.net")
        assertTrue(doubleclick.isAd && doubleclick.confidence >= 0.95f)
        val ytVideo = AdSignatureEngine.match("rr3---sn.googlevideo.com")
        assertTrue(!ytVideo.isAd)
        val yaStatic = AdSignatureEngine.match("yastatic.net")
        assertTrue(!yaStatic.isAd)
        // Brand-new unlisted ad domain caught by Tier-3 structural heuristic
        val unlistedAd = AdSignatureEngine.match("trk-9821.promo-ad.xyz")
        assertTrue(unlistedAd.isAd && unlistedAd.confidence >= 0.90f)
    }
}
