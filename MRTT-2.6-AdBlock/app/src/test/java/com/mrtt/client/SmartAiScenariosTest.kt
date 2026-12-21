package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Проверка всех 8 реальных сетевых сценариев адаптации и online-обучения
 * MRTT Smart AI (SmartAiTrafficGuardian + OnDeviceDomainNet + AdSignatureEngine).
 */
class SmartAiScenariosTest {

    @Before
    fun setUp() {
        SmartAiTrafficGuardian.resetHealth()
    }

    @Test
    fun scenario1_russianSiteFastDirect() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "shop-fast.ru",
                isRussian = true,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = true,
                directLatencyMs = 42,
                activeDnsId = "yandex",
                fastestDnsId = "yandex",
                fastestDnsMs = 18,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.RU_FAST_DIRECT, d.scenario)
        assertEquals(AiRouteAction.DIRECT, d.route)
        assertEquals("yandex", d.dnsPreset)
        assertEquals(1f, d.trainTargetDirect, 0.01f)
    }

    @Test
    fun scenario2_russianSiteSlowDirectFallsBackToVpn() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "ozon.ru",
                isRussian = true,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = true,
                directLatencyMs = 3400,
                activeDnsId = "yandex",
                fastestDnsId = "nsdi",
                fastestDnsMs = 25,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.RU_SLOW_FALLBACK_VPN, d.scenario)
        assertEquals(AiRouteAction.VPN, d.route)
        assertEquals(0f, d.trainTargetDirect, 0.01f)
    }

    @Test
    fun scenario3_suddenDnsFailureTriggersInstantFailover() {
        SmartAiTrafficGuardian.recordDnsOutcome("cloudflare", "example.org", ok = false, latencyMs = 1500)
        SmartAiTrafficGuardian.recordDnsOutcome("cloudflare", "example.org", ok = false, latencyMs = 1500)
        assertTrue(SmartAiTrafficGuardian.isDnsDegraded("cloudflare"))

        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "example.org",
                isRussian = false,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                activeDnsId = "cloudflare",
                activeDnsFailed = true,
                fastestDnsId = "google",
                fastestDnsMs = 24,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.DNS_SUDDEN_FAILOVER, d.scenario)
        assertEquals("google", d.dnsPreset)
        assertTrue(d.shouldSwitchGlobalDns)
    }

    @Test
    fun scenario4_geminiAndAiStudioGeoBlockedSwitchToXboxDns() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "gemini.google.com",
                isRussian = false,
                isProtectedForeign = true,
                isGeoAi = true,
                isMedia = false,
                directReachable = false,
                httpStatus = 403,
                activeDnsId = "cloudflare",
                fastestDnsId = "xbox",
                fastestDnsMs = 45,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.GEO_AI_UNLOCK, d.scenario)
        assertEquals(AiRouteAction.VPN, d.route)
        assertEquals("xbox", d.dnsPreset)
        assertTrue(d.shouldSwitchGlobalDns)
    }

    @Test
    fun scenario5_newAdAppearingLaterIsCutImmediatelyAndTrainsNet() {
        val weights = File.createTempFile("mrtt_ai_sc5_", ".bin")
        weights.delete()
        try {
            val net = OnDeviceDomainNet(weights)
            val domain = "an.yandex.ru"
            val d = SmartAiTrafficGuardian.evaluateScenario(
                SmartAiTrafficGuardian.LiveTrafficSignal(
                    domain = domain,
                    isRussian = true,
                    isProtectedForeign = false,
                    isGeoAi = false,
                    isMedia = false,
                )
            )
            assertEquals(SmartAiTrafficGuardian.TrafficScenario.NEW_AD_INTERCEPTED, d.scenario)
            assertEquals(AiAdAction.BLOCK, d.adAction)
            assertTrue(d.shouldAutoBlockAd)

            val feats = OnDeviceDomainNet.Features(
                domain = domain,
                inRuLists = true,
                inAdBlockLists = false,
                inAdBlockAllow = false,
                inBypassRoutes = false,
            )
            repeat(8) {
                net.trainOnline(feats, d.trainTargetRussian, d.trainTargetAd, d.trainTargetMedia, d.trainTargetDirect, 0.12f, epochs = 1)
            }
            assertTrue(net.predict(feats).pAdTracker > 0.70f)
            assertTrue(net.trainingSteps >= 8)
            // The binary weight tensor is about 5 KB before GZIP; require a compact file
            // without imposing a threshold smaller than the tensor itself.
            assertTrue(weights.isFile && weights.length() < 6144L)
        } finally {
            weights.delete()
        }
    }

    @Test
    fun scenario6_mediaCdnStrictlyProtected() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "rr2---sn.googlevideo.com",
                isRussian = false,
                isProtectedForeign = true,
                isGeoAi = false,
                isMedia = true,
                directReachable = true,
                directLatencyMs = 80,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.MEDIA_PROTECTED, d.scenario)
        assertEquals(AiAdAction.ALLOW, d.adAction)
        assertFalse(d.shouldAutoBlockAd)
    }

    @Test
    fun scenario7_slowImageOrFileTriggersTunnelBoost() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "cdn.files.example.com",
                isRussian = false,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = true,
                directReachable = true,
                directLatencyMs = 4200,
                activeDnsId = "auto",
                fastestDnsId = "cloudflare",
                fastestDnsMs = 19,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.SLOW_MEDIA_BOOST, d.scenario)
        assertTrue(d.shouldBoostTunnel)
        assertTrue(d.shouldSwitchGlobalDns)
        assertEquals("cloudflare", d.dnsPreset)
    }

    @Test
    fun scenario8_foreignProtectedSiteAlwaysUsesVpn() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "youtube.com",
                isRussian = false,
                isProtectedForeign = true,
                isGeoAi = false,
                isMedia = false,
                fastestDnsId = "cloudflare",
                fastestDnsMs = 21,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.FOREIGN_VPN, d.scenario)
        assertEquals(AiRouteAction.VPN, d.route)
        assertEquals("cloudflare", d.dnsPreset)
    }

    @Test
    fun scenario9_deadRussianSiteDoesNotWasteVpnTunnel() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "dead-shop-example.ru",
                isRussian = true,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = false,
                tunnelReachable = false,
                httpStatus = 503,
            ),
            nowMs = 10_000L,
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.SITE_DEAD_DOWN, d.scenario)
        assertEquals(AiRouteAction.DIRECT, d.route)
        assertTrue(d.skipTunnelWaste)
        assertTrue(SmartAiTrafficGuardian.isDomainInDeadCache("dead-shop-example.ru", nowMs = 20_000L))
    }

    @Test
    fun scenario10_ispDpiThrottlingForcesVpn() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "vimeo.com",
                isRussian = false,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = false,
                tunnelReachable = true,
                fastestDnsId = "doh-cloudflare",
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.ISP_DPI_THROTTLED, d.scenario)
        assertEquals(AiRouteAction.VPN, d.route)
    }

    @Test
    fun scenario11_captivePortalAlwaysDirect() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "connectivitycheck.gstatic.com",
                isRussian = false,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.CAPTIVE_PORTAL_DIRECT, d.scenario)
        assertEquals(AiRouteAction.DIRECT, d.route)
        assertEquals(AiAdAction.ALLOW, d.adAction)
    }

    @Test
    fun scenario12_russianBankStrictlyDirectWithRuDns() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "online.sberbank.ru",
                isRussian = true,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = true,
                directLatencyMs = 60,
                fastestDnsId = "yandex",
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.RU_CRITICAL_DIRECT, d.scenario)
        assertEquals(AiRouteAction.DIRECT, d.route)
        assertEquals("yandex", d.dnsPreset)
    }

    @Test
    fun scenario13_antiFlapGuardPreventsRapidRouteOscillation() {
        val d1 = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "shop-oscillate.ru",
                isRussian = true,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = true,
                directLatencyMs = 50,
            ),
            nowMs = 100_000L,
        )
        assertEquals(AiRouteAction.DIRECT, d1.route)

        val d2 = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "shop-oscillate.ru",
                isRussian = true,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = true,
                directLatencyMs = 2800,
                tunnelReachable = true,
            ),
            nowMs = 115_000L,
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.FLAP_STABILIZED, d2.scenario)
        assertEquals(AiRouteAction.DIRECT, d2.route)
    }

    @Test
    fun scenario14_telemetryFloodBlockedImmediately() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "appmetrica.yandex.ru",
                isRussian = true,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                repeatCount = 5,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.TELEMETRY_FLOOD_BLOCKED, d.scenario)
        assertEquals(AiAdAction.BLOCK, d.adAction)
        assertTrue(d.shouldAutoBlockAd)
    }

    @Test
    fun scenario15_gameDirectLowPingActivatesGameMode() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "gs-eu.standoff2.com",
                isRussian = false,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = true,
                directLatencyMs = 28,
                fastestDnsId = "cloudflare",
            ),
            nowMs = 200_000L,
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.GAME_DIRECT_LOW_PING, d.scenario)
        assertEquals(AiRouteAction.DIRECT, d.route)
        assertEquals(AiAdAction.ALLOW, d.adAction)
        assertTrue(SmartAiTrafficGuardian.isGameModeActive(nowMs = 210_000L))
    }

    @Test
    fun scenario16_gameBrokenDomainBypassesThroughVpn() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "game.brawlstarsgame.com",
                isRussian = false,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = false,
                tunnelReachable = true,
                activeDnsId = "auto",
                fastestDnsId = "xbox",
            ),
            nowMs = 300_000L,
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.GAME_BROKEN_DOMAIN_VPN_BYPASS, d.scenario)
        assertEquals(AiRouteAction.VPN, d.route)
        assertEquals("xbox", d.dnsPreset)
        assertTrue(d.shouldBoostTunnel)
    }

    @Test
    fun scenario17_gamePingSpikeStabilizesRoute() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "matchmaking.roblox.com",
                isRussian = false,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = false,
                directReachable = true,
                directLatencyMs = 230,
                tunnelReachable = true,
                activeDnsId = "auto",
                fastestDnsId = "cloudflare",
            ),
            nowMs = 350_000L,
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.GAME_PING_SPIKE_STABILIZE, d.scenario)
        assertEquals(AiRouteAction.VPN, d.route)
        assertTrue(d.shouldBoostTunnel)
    }

    @Test
    fun scenario18_voiceVideoCallLowJitter() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "voice.discord.media",
                isRussian = false,
                isProtectedForeign = true,
                isGeoAi = false,
                isMedia = true,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.VOICE_VIDEO_CALL_LOW_JITTER, d.scenario)
        assertEquals(AiRouteAction.VPN, d.route)
        assertEquals(AiAdAction.ALLOW, d.adAction)
    }

    @Test
    fun scenario19_messengerKeepalive() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "web.telegram.org",
                isRussian = false,
                isProtectedForeign = true,
                isGeoAi = false,
                isMedia = false,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.MESSENGER_KEEPALIVE, d.scenario)
        assertEquals(AiRouteAction.VPN, d.route)
        assertEquals(AiAdAction.ALLOW, d.adAction)
    }

    @Test
    fun scenario20_largeUpdateCdnMaxThroughput() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "dl.google.com",
                isRussian = false,
                isProtectedForeign = false,
                isGeoAi = false,
                isMedia = true,
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.LARGE_UPDATE_CDN_BOOST, d.scenario)
        assertEquals(AiAdAction.ALLOW, d.adAction)
    }

    @Test
    fun speedBenchmark_thousandEvaluationsAreInstant() {
        val weights = File.createTempFile("mrtt_ai_bench_", ".bin")
        weights.delete()
        try {
            val net = OnDeviceDomainNet(weights)
            // Warm up JIT and lazy signature/table initialization before measuring.
            val warmupFeatures = OnDeviceDomainNet.Features(
                domain = "warmup.ru",
                inRuLists = true,
                inAdBlockLists = false,
                inAdBlockAllow = false,
                inBypassRoutes = false,
            )
            net.predict(warmupFeatures)
            SmartAiTrafficGuardian.evaluateScenario(
                SmartAiTrafficGuardian.LiveTrafficSignal(
                    domain = "warmup.ru",
                    isRussian = true,
                    isProtectedForeign = false,
                    isGeoAi = false,
                    isMedia = false,
                ),
                nowMs = 499_000L,
            )
            val t0 = System.nanoTime()
            repeat(1000) { i ->
                val dom = if (i % 3 == 0) "an.yandex.ru" else "site$i.ru"
                val feats = OnDeviceDomainNet.Features(
                    domain = dom,
                    inRuLists = true,
                    inAdBlockLists = false,
                    inAdBlockAllow = false,
                    inBypassRoutes = false,
                )
                net.predict(feats)
                SmartAiTrafficGuardian.evaluateScenario(
                    SmartAiTrafficGuardian.LiveTrafficSignal(
                        domain = dom,
                        isRussian = true,
                        isProtectedForeign = false,
                        isGeoAi = false,
                        isMedia = false,
                    ),
                    nowMs = 500_000L + i,
                )
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("1000 AI evaluations took ${elapsedMs}ms, expected < 1000ms", elapsedMs < 1000L)
        } finally {
            weights.delete()
        }
    }

    @Test
    fun scenario21_dnsSpoofingSwitchesToEncryptedDoh() {
        val d = SmartAiTrafficGuardian.evaluateScenario(
            SmartAiTrafficGuardian.LiveTrafficSignal(
                domain = "youtube.com",
                isRussian = false,
                isProtectedForeign = true,
                isGeoAi = false,
                isMedia = false,
                dnsSpoofDetected = true,
                activeDnsId = "cloudflare",
            )
        )
        assertEquals(SmartAiTrafficGuardian.TrafficScenario.DNS_SPOOF_DETECTED_ENCRYPTED_FAILOVER, d.scenario)
        assertEquals("doh-cloudflare", d.dnsPreset)
        assertTrue(d.shouldSwitchGlobalDns)
    }

    @Test
    fun apiJsonImportParsesOpenCodeProviderConfig() {
        val sample = """
            {
              "provider": {
                "openai": {
                  "options": {
                    "baseURL": "https://openminds.one/v1",
                    "apiKey": "sk-test-demo-key"
                  },
                  "models": {
                    "gpt-6": {"name": "GPT-6"},
                    "gpt-6-astra": {"name": "GPT-6 Astra"}
                  }
                }
              }
            }
        """.trimIndent()
        val parsed = SmartAiApiClient.parseConfigJson(sample)
        assertTrue(parsed != null)
        assertEquals("https://openminds.one/v1", parsed!!.baseUrl)
        assertEquals("sk-test-demo-key", parsed.apiKey)
        assertEquals(2, parsed.availableModels.size)
        assertEquals("gpt-6", parsed.model)
    }
}
