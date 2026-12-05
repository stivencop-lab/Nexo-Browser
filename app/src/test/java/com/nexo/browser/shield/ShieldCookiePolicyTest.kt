package com.nexo.browser.shield

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Política «solo cookies propias» con el sitio de primer nivel que da Cefrium 0.23.0. */
class ShieldCookiePolicyTest {
    @Test fun usesTheEngineFirstPartySiteWhenGiven() {
        assertTrue(ShieldPolicy.isFirstPartyCookie("https://cdn.news.example/a.js", "https://news.example/", "other.org"))
        assertTrue(ShieldPolicy.isFirstPartyCookie("https://login.example.co.uk/", "https://www.example.co.uk/", null))
        assertFalse(ShieldPolicy.isFirstPartyCookie("https://tracker.net/p", "https://news.example/", "tracker.net"))
    }

    @Test fun emptyFirstPartySiteMeansThirdParty() {
        // A cross-site frame between the request and the top page: Chromium gives an empty site.
        assertFalse(ShieldPolicy.isFirstPartyCookie("https://news.example/widget", "", "news.example"))
    }

    @Test fun fallsBackToTheTabTopHostOnTheOldSignature() {
        assertTrue(ShieldPolicy.isFirstPartyCookie("https://img.news.example/", null, "www.news.example"))
        assertFalse(ShieldPolicy.isFirstPartyCookie("https://ads.net/", null, "news.example"))
        // No page known yet: allowed, as before.
        assertTrue(ShieldPolicy.isFirstPartyCookie("https://news.example/", null, null))
    }

    @Test fun rejectsUrlsWithoutHost() {
        assertFalse(ShieldPolicy.isFirstPartyCookie(null, "https://news.example/", null))
        assertFalse(ShieldPolicy.isFirstPartyCookie("data:text/plain,x", "https://news.example/", null))
    }
}
