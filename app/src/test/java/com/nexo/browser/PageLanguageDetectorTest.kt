package com.nexo.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageLanguageDetectorTest {
    @Test fun detectsNonLatinScriptsEvenWithWrongHtmlLang() {
        val ja = PageLanguageDetector.detect("en", "今日は東京で新しいブラウザのテストをしています。とても速いです。")
        assertEquals("ja", ja?.language)
        assertTrue(ja!!.fromText)

        val ko = PageLanguageDetector.detect("en", "안녕하세요 오늘 새로운 브라우저 기능을 테스트하고 있습니다.")
        assertEquals("ko", ko?.language)

        val zh = PageLanguageDetector.detect("zh-CN", "这是一个现代移动浏览器的页面翻译功能测试文本内容。")
        assertEquals("zh", zh?.language)

        val zhTw = PageLanguageDetector.detect("zh-TW", "這是一個現代行動瀏覽器的頁面翻譯功能測試文字內容。")
        assertEquals("zh-TW", zhTw?.language)

        val ru = PageLanguageDetector.detect("en", "Привет, это тест автоматического определения языка веб-страницы в браузере.")
        assertEquals("ru", ru?.language)

        val ar = PageLanguageDetector.detect(null, "مرحبا بكم في متصفح نيكسو الحديث والسريع للخصوصية والترجمة الفورية.")
        assertEquals("ar", ar?.language)
    }

    @Test fun detectsLatinLanguagesAndOverridesMislabeledHtmlLang() {
        val enSample = "The new browser engine brings faster rendering and better privacy controls for all your tabs when you browse the web."
        assertEquals("en", PageLanguageDetector.detect("en-US", enSample)?.language)
        assertEquals("en", PageLanguageDetector.detect("es", enSample)?.language)

        val esSample = "Este navegador moderno ofrece protección contra rastreadores y también traducción instantánea para todas las páginas que visitas."
        assertEquals("es", PageLanguageDetector.detect("en", esSample)?.language)

        val ptSample = "Este navegador também oferece tradução rápida para todas as páginas que você visita com mais privacidade e não envia seus dados."
        assertEquals("pt", PageLanguageDetector.detect("en", ptSample)?.language)

        val frSample = "Dans ce navigateur moderne, vous pouvez lire les articles avec plus de confidentialité et sans publicité pour tous vos onglets."
        assertEquals("fr", PageLanguageDetector.detect(null, frSample)?.language)

        val deSample = "Dieser moderne Browser bietet schnelles Surfen mit besserem Datenschutz und eine automatische Übersetzung für alle Seiten."
        assertEquals("de", PageLanguageDetector.detect(null, deSample)?.language)

        val itSample = "Questo browser moderno offre una navigazione veloce con maggiore privacy per tutte le pagine che visiti ogni giorno."
        assertEquals("it", PageLanguageDetector.detect(null, itSample)?.language)
    }

    @Test fun ignoresShortTextAndFallsBackToDeclaredSupportedLang() {
        assertNull(PageLanguageDetector.detect("en", "Login · OK"))
        val hu = PageLanguageDetector.detect("hu", "Ez egy hosszabb magyar szöveg amely teszteli az oldal nyelvének felismerését.")
        assertEquals("hu", hu?.language)
        assertFalse(hu!!.fromText)
    }

    @Test fun shouldOfferHonorsRulesAndSameLanguage() {
        assertTrue(
            PageLanguageDetector.shouldOffer(
                detectedLang = "ja",
                targetLang = "es",
                host = "nhk.or.jp",
                autoPromptEnabled = true,
                neverHosts = emptySet(),
                neverLangs = emptySet()
            )
        )
        assertFalse(
            PageLanguageDetector.shouldOffer(
                detectedLang = "es-MX",
                targetLang = "es",
                host = "elpais.com",
                autoPromptEnabled = true,
                neverHosts = emptySet(),
                neverLangs = emptySet()
            )
        )
        assertFalse(
            PageLanguageDetector.shouldOffer(
                detectedLang = "en",
                targetLang = "es",
                host = "www.github.com",
                autoPromptEnabled = true,
                neverHosts = setOf("github.com"),
                neverLangs = emptySet()
            )
        )
        assertFalse(
            PageLanguageDetector.shouldOffer(
                detectedLang = "en",
                targetLang = "es",
                host = "example.com",
                autoPromptEnabled = true,
                neverHosts = emptySet(),
                neverLangs = setOf("en")
            )
        )
        assertFalse(
            PageLanguageDetector.shouldOffer(
                detectedLang = "ja",
                targetLang = "es",
                host = "nhk.or.jp",
                autoPromptEnabled = false,
                neverHosts = emptySet(),
                neverLangs = emptySet()
            )
        )
    }

    @Test fun normalizesHostsForWebUrlsOnly() {
        assertEquals("github.com", PageLanguageDetector.normalizeHost("https://www.github.com/stivencop-lab/Nexo-Browser"))
        assertEquals("wikipedia.org", PageLanguageDetector.normalizeHost("https://m.wikipedia.org/wiki/Test"))
        assertNull(PageLanguageDetector.normalizeHost("about:blank"))
        assertNull(PageLanguageDetector.normalizeHost("file:///sdcard/test.html"))
    }
}
