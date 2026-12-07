package com.nexo.browser

import com.nexo.browser.ai.NexoAiSecurity
import com.nexo.browser.extensions.nxr.NxrWebResources
import com.nexo.browser.shield.CosmeticEngine
import com.nexo.browser.shield.NetworkEngine
import com.nexo.browser.shield.PageChannel
import com.nexo.browser.shield.ShieldDecision
import com.nexo.browser.shield.ShieldPolicy
import com.nexo.browser.shield.ShieldSettings
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas de regresión JVM para los hallazgos de seguridad, privacidad,
 * PhantomShield y rendimiento corregidos en la auditoría integral.
 */
class AuditSecurityAndShieldRegressionTest {

    @Test
    fun ssrfBlocksOctalShorthandHexAndNonCanonicalIpv6() {
        val privateOrLocal = listOf(
            "0177.0.0.1",
            "0177.00.00.01",
            "127.1",
            "10.1",
            "0x7f.0.0.1",
            "169.254.169.254",
            "0:0:0:0:0:0:0:1",
            "0000::1",
            "::1",
            "fe80::1",
            "fe90::1",
            "febf::1234",
            "fc00::1",
            "fd12:3456::1",
            "0:0:0:0:0:ffff:127.0.0.1",
            "0:0:0:0:0:ffff:169.254.169.254",
            "64:ff9b::127.0.0.1",
            "metadata.google.internal"
        )
        for (host in privateOrLocal) {
            assertTrue("Expected SSRF block for $host", NexoAiSecurity.isLocalOrPrivateHost(host))
        }

        val publicHosts = listOf(
            "8.8.8.8",
            "1.1.1.1",
            "2606:4700:4700::1111",
            "example.com",
            "en.wikipedia.org"
        )
        for (host in publicHosts) {
            assertFalse("Expected public host allowed: $host", NexoAiSecurity.isLocalOrPrivateHost(host))
        }
    }

    @Test
    fun nxrWebResourcesGlobIsLinearTimeWithoutReDoS() {
        assertTrue(NxrWebResources.globMatches("img/*.png", "img/logo.png"))
        assertFalse(NxrWebResources.globMatches("img/*.png", "js/app.js"))

        // Patrón adversarial que provocaba backtracking exponencial con Regex(".*").
        val pattern = "*a".repeat(20) + "*b"
        val input = "a".repeat(80)
        val t0 = System.nanoTime()
        assertFalse(NxrWebResources.globMatches(pattern, input))
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected linear-time glob (<100ms), took ${elapsedMs}ms", elapsedMs < 100L)
    }

    @Test
    fun pageChannelFiltersMainFrameOnlyEventsFromSubframes() {
        val channel = PageChannel()
        var subPayload: String? = null
        var mainPayload: String? = null

        channel.awaitEvents(since = 0L, waiterKey = "sub1", mainFrame = false) { subPayload = it }
        channel.awaitEvents(since = 0L, waiterKey = "main1", mainFrame = true) { mainPayload = it }

        channel.push(JSONObject().put("event", "bridge").put("to", "top").put("message", JSONObject().put("type", "pip_mode")).toString())

        val subJson = JSONObject(requireNotNull(subPayload))
        val mainJson = JSONObject(requireNotNull(mainPayload))
        assertFalse("Subframe must not receive to=top events", subJson.has("events"))
        assertTrue("Main frame must receive to=top events", mainJson.optJSONArray("events")?.length() == 1)
    }

    @Test
    fun cosmeticEngineSupportsNegatedDomains() {
        val engine = CosmeticEngine()
        assertTrue(engine.addLine("example.com,~app.example.com##.promo-banner"))
        assertFalse(engine.addLine("~safe.org##.global-annoyance"))

        assertTrue(".promo-banner" in engine.forHost("www.example.com").selectors)
        assertFalse(".promo-banner" in engine.forHost("app.example.com").selectors)
    }

    @Test
    fun networkEngineBitmaskPslAndPopupSettingWorkCorrectly() {
        val engine = NetworkEngine()
        assertTrue(engine.addRule(engine.createRule("||ads.example.net^\$script,third-party")))
        assertTrue(engine.addRule(engine.createRule("||api.tracker.io/log\$fetch,domain=news.com|~clean.news.com")))
        assertTrue(engine.addRule(engine.createRule("||bad.doc.test^\$doc")))
        engine.finalizeRules()

        assertTrue(engine.shouldBlock("https://ads.example.net/a.js", "script", "https://site.com/"))
        assertFalse(engine.shouldBlock("https://ads.example.net/a.png", "image", "https://site.com/"))
        assertFalse(engine.shouldBlock("https://ads.example.net/a.js", "script", "https://ads.example.net/"))

        assertTrue(engine.shouldBlock("https://api.tracker.io/log", "xmlhttprequest", "https://news.com/"))
        assertFalse(engine.shouldBlock("https://api.tracker.io/log", "xmlhttprequest", "https://clean.news.com/"))

        // OkHttp PSL: dos sitios distintos bajo .co.in son de terceros entre sí.
        assertTrue(engine.isThirdPartyRequest("https://tracker.co.in/s.js", "https://shop.co.in/"))
        assertFalse(engine.isThirdPartyRequest("https://cdn.shop.co.in/s.js", "https://shop.co.in/"))

        // popupBlockEnabled = false debe permitir navegación main_frame aunque esté en popupHosts.
        val settingsOff = ShieldSettings(popupBlockEnabled = false)
        val decision = ShieldPolicy.decide(
            engine = engine,
            settings = settingsOff,
            popupHosts = listOf("pop.example.test"),
            url = "https://pop.example.test/landing",
            type = "main_frame",
            topHost = "pop.example.test",
            documentUrl = "https://pop.example.test/landing"
        )
        assertTrue(decision === ShieldDecision.Allow)
    }
}
