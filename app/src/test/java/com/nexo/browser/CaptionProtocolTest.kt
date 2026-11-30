package com.nexo.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionProtocolTest {
    @Test fun listenUrlUsesStreamingOptionsAndSafeLanguage() {
        val url = CaptionProtocol.listenUrl("multi")
        assertTrue(url.startsWith("wss://api.deepgram.com/v1/listen?model=nova-3&language=multi"))
        assertTrue(url.contains("interim_results=true"))
        // nova-3 cubre ya todos los idiomas de nova-2; nova-2 queda como respaldo ante un HTTP 400.
        assertTrue(CaptionProtocol.listenUrl("es").contains("model=nova-3&language=es"))
        assertTrue(CaptionProtocol.listenUrl("pt").contains("model=nova-3&language=pt"))
        assertTrue(CaptionProtocol.listenUrl("es&x=1").contains("language=multi"))
    }

    @Test fun parsesInterimAndFinalResults() {
        val interim = CaptionProtocol.parseResult(
            """{"type":"Results","is_final":false,"speech_final":false,"channel":{"alternatives":[{"transcript":"hola a"}]}}""")
        assertEquals("hola a", interim?.text)
        assertFalse(interim!!.isFinal)
        val final = CaptionProtocol.parseResult(
            """{"type":"Results","is_final":true,"speech_final":true,"channel":{"alternatives":[{"transcript":" Hola a todos. "}]}}""")
        assertEquals("Hola a todos.", final?.text)
        assertTrue(final!!.isFinal)
        assertNull(CaptionProtocol.parseResult("""{"type":"Metadata"}"""))
        assertTrue(CaptionProtocol.isUtteranceEnd("""{"type":"UtteranceEnd","last_word_end":2.1}"""))
    }

    @Test fun parsesTranslators() {
        assertEquals("Hola mundo. Adiós.", CaptionProtocol.parseGoogle("""[[["Hola mundo. ","Hello world. ",null],["Adiós.","Bye.",null]],null,"en"]"""))
        assertNull(CaptionProtocol.parseGoogle("<html>"))
        assertEquals("Hola", CaptionProtocol.parseDeepl("""{"translations":[{"detected_source_language":"EN","text":"Hola"}]}"""))
        assertEquals("https://api-free.deepl.com/v2/translate", CaptionProtocol.deeplEndpoint("abc:fx"))
        assertEquals("EN-US", CaptionProtocol.deeplTarget("en"))
        assertTrue(CaptionProtocol.googleUrl("a b", "es").endsWith("tl=es&dt=t&q=a+b"))
    }

    @Test fun captionTextKeepsRecentLinesAndPrefersTranslations() {
        val text = CaptionText(maxChars = 40)
        val first = text.onTranscript(CaptionProtocol.Transcript("Hello everyone.", isFinal = true, speechFinal = true))!!
        text.onTranscript(CaptionProtocol.Transcript("Today we", isFinal = false, speechFinal = false))
        assertEquals("" to "Hello everyone. Today we", text.display(translating = true))
        text.setTranslation(first.id, "Hola a todos.")
        assertEquals("Hola a todos." to "Today we", text.display(translating = true))
        assertEquals("Hello everyone." to "Today we", text.display(translating = false))
        repeat(5) { text.onTranscript(CaptionProtocol.Transcript("Sentence number $it here.", isFinal = true, speechFinal = true)) }
        val (done, pending) = text.display(translating = false)
        assertTrue(done.length + pending.length <= 41)
        assertTrue(done.endsWith("number 4 here.") || pending.endsWith("number 4 here."))
    }

    @Test fun batchesTranslationsWithOneRequestInFlight() {
        val batcher = TranslationBatcher(delayMs = 1000, maxChars = 30, maxLines = 3)
        batcher.add(TranslationBatcher.Item(1, "Hello."), now = 0)
        assertEquals(1000L, batcher.dueAt())
        assertNull(batcher.take(500))
        batcher.add(TranslationBatcher.Item(2, "How are you?"), now = 400)
        val first = batcher.take(1000)!!
        assertEquals(listOf(1L, 2L), first.map { it.id })
        batcher.add(TranslationBatcher.Item(3, "Fine."), now = 1100)
        assertNull("only one request at a time", batcher.dueAt())
        batcher.done()
        // Too much text waiting: send right away, without exceeding the size of a batch.
        batcher.add(TranslationBatcher.Item(4, "A rather long subtitle line."), now = 1200)
        assertEquals(0L, batcher.dueAt())
        assertEquals(listOf(3L), batcher.take(1200)!!.map { it.id })
    }

    @Test fun batchFormatsKeepLineOrder() {
        assertEquals(listOf("Hola.", "¿Cómo estás?"),
            CaptionProtocol.parseGoogleLines("""[[["Hola.\n","Hello.\n",null],["¿Cómo estás?","How are you?",null]],null,"en"]""", 2))
        assertNull(CaptionProtocol.parseGoogleLines("""[[["Hola. ¿Cómo estás?","x",null]],null,"en"]""", 2))
        assertTrue(CaptionProtocol.deeplBatchBody(listOf("a", "b"), "es").startsWith("text=a&text=b&target_lang=ES"))
        assertEquals(listOf("x", "y"), CaptionProtocol.parseDeeplLines("""{"translations":[{"text":"x"},{"text":"y"}]}""", 2))
    }

    @Test fun aiTranslationRequestsAndParsing() {
        val openai = CaptionProtocol.aiRequest("openai", "", "", "k", "Spanish", listOf("Hi", "Bye"), listOf("Before"))
        assertEquals("https://api.openai.com/v1/chat/completions", openai.url)
        assertEquals("Bearer k", openai.headers["Authorization"])
        assertTrue(openai.body.contains("gpt-4.1-mini"))
        val user = org.json.JSONObject(openai.body).getJSONArray("messages").getJSONObject(1).getString("content")
        assertEquals("[\"Hi\",\"Bye\"]", org.json.JSONObject(user).getJSONArray("lines").toString())
        assertEquals("[\"Before\"]", org.json.JSONObject(user).getJSONArray("context").toString())
        val claude = CaptionProtocol.aiRequest("claude", "", "claude-haiku-5-5", "k", "Spanish", listOf("Hi"), emptyList())
        assertEquals("https://api.anthropic.com/v1/messages", claude.url)
        assertEquals("k", claude.headers["x-api-key"])
        assertEquals(listOf("Hola", "Adiós"), CaptionProtocol.parseAiLines(
            """{"choices":[{"message":{"content":"```json\n{\"t\":[\"Hola\",\"Adiós\"]}\n```"}}]}""", 2))
        assertEquals(listOf("Hola"), CaptionProtocol.parseAiLines(
            """{"content":[{"type":"text","text":"{\"t\":[\"Hola\"]}"}]}""", 1))
        assertNull("a wrong count never misaligns subtitles", CaptionProtocol.parseAiLines(
            """{"content":[{"type":"text","text":"{\"t\":[\"Hola\",\"extra\"]}"}]}""", 1))
    }

    @Test fun bothModeShowsOriginalUnderTranslation() {
        val text = CaptionText()
        val segment = text.onTranscript(CaptionProtocol.Transcript("Good morning.", isFinal = true, speechFinal = true))!!
        text.setTranslation(segment.id, "Buenos días.")
        assertEquals(CaptionDisplay("Buenos días.", "", "Good morning."), text.view("both", translating = true))
        assertEquals(CaptionDisplay("Buenos días.", "", ""), text.view("translated", translating = true))
        assertEquals(listOf("Good morning."), text.context())
    }

    @Test fun speculativeDraftAndProvisionalTranslationsNeverMixLanguages() {
        val text = CaptionText()
        text.onTranscript(CaptionProtocol.Transcript("I think that we should", isFinal = false, speechFinal = false))
        text.setDraftTranslation("I think that we should", "Creo que deberíamos")
        text.onTranscript(CaptionProtocol.Transcript("I think that we should go now", isFinal = false, speechFinal = false))
        // Solo la parte traducida: nunca «Creo que deberíamos go now».
        assertEquals("Creo que deberíamos", text.view("translated", translating = true).pending)
        val segment = text.onTranscript(CaptionProtocol.Transcript("I think that we should go now.", isFinal = true, speechFinal = true))!!
        text.setTranslation(segment.id, "Creo que deberíamos irnos ya.", provisional = true)
        assertEquals("Creo que deberíamos irnos ya.", text.view("translated", translating = true).primary)
        text.setTranslation(segment.id, "Creo que deberíamos irnos ahora.")
        text.setTranslation(segment.id, "respaldo tardío", provisional = true)
        assertEquals("a late fallback never replaces the final translation",
            "Creo que deberíamos irnos ahora.", text.view("translated", translating = true).primary)
        assertEquals(1, text.resetTranslations().size)
        assertEquals("I think that we should go now.", text.view("translated", translating = true).pending)
    }

    @Test fun fragmentsAreTranslatedAsOneSentence() {
        val text = CaptionText()
        // Deepgram confirma la frase en dos trozos: se traduce entera, no por partes.
        val first = text.onSpeechTranscript(CaptionProtocol.Transcript("and then we went", true, false)).single()
        assertTrue(text.takeUnits(0L).isEmpty())
        text.onSpeechTranscript(CaptionProtocol.Transcript("to the store to buy bread.", true, false))
        val unit = text.takeUnits(10L).single()
        assertEquals(first.id, unit.id)
        assertEquals("and then we went to the store to buy bread.", unit.text)
        text.setTranslation(unit.id, "y luego fuimos a la tienda a comprar pan.")
        assertEquals("y luego fuimos a la tienda a comprar pan.", text.view("translated", translating = true).primary)
        assertEquals("and then we went to the store to buy bread.", text.view("both", translating = true).secondary)
        assertEquals(listOf("and then we went to the store to buy bread."), text.context())
    }

    @Test fun aSpeakerChangeOrAPauseClosesTheSentence() {
        val text = CaptionText()
        text.onSpeechTranscript(CaptionProtocol.Transcript("Hola qué tal", true, false, listOf(
            CaptionProtocol.Word("Hola", 0.0, 0.3, 0), CaptionProtocol.Word("qué", 0.35, 0.5, 0), CaptionProtocol.Word("tal", 0.5, 0.7, 0),
        ), 0.7))
        text.onSpeechTranscript(CaptionProtocol.Transcript("muy bien", true, false, listOf(
            CaptionProtocol.Word("muy", 0.8, 1.0, 1), CaptionProtocol.Word("bien", 1.0, 1.2, 1),
        ), 1.2))
        assertEquals(listOf("Hola qué tal"), text.takeUnits(0L).map { it.text })

        // Pausa breve del habla: con pocas palabras la frase sigue abierta…
        val short = CaptionText()
        short.onSpeechTranscript(CaptionProtocol.Transcript("Bueno", true, true))
        assertTrue(short.takeUnits(0L).isEmpty())
        // …y se cierra con un segundo de silencio (UtteranceEnd)…
        val ended = CaptionText()
        ended.onSpeechTranscript(CaptionProtocol.Transcript("Bueno", true, true, listOf(CaptionProtocol.Word("Bueno", 0.0, 0.4, null)), 0.4))
        ended.onUtteranceEnd(0.4)
        assertEquals(listOf("Bueno"), ended.takeUnits(0L).map { it.text })
        // …o con una pausa si la frase ya tiene sentido propio.
        val long = CaptionText()
        long.onSpeechTranscript(CaptionProtocol.Transcript("creo que ya es tarde", true, true))
        assertEquals(listOf("creo que ya es tarde"), long.takeUnits(0L).map { it.text })
    }

    @Test fun anOpenSentenceIsTranslatedAfterAWordOrTimeLimit() {
        val text = CaptionText()
        text.onSpeechTranscript(CaptionProtocol.Transcript("sin puntuación todavía", true, false))
        assertTrue(text.takeUnits(1_000L).isEmpty())
        assertEquals(1_000L + CaptionText.MAX_UNIT_WAIT_MS, text.openUnitDueAt())
        assertEquals(listOf("sin puntuación todavía"), text.takeUnits(1_000L + CaptionText.MAX_UNIT_WAIT_MS).map { it.text })
        assertEquals(null, text.openUnitDueAt())

        val words = CaptionText()
        val many = (1..CaptionText.MAX_UNIT_WORDS).joinToString(" ") { "palabra$it" }
        words.onSpeechTranscript(CaptionProtocol.Transcript(many, true, false))
        assertEquals(1, words.takeUnits(0L).size)
    }

    @Test fun theDraftCoversTheWholeOpenSentence() {
        val text = CaptionText()
        text.onSpeechTranscript(CaptionProtocol.Transcript("and then we went", true, false))
        text.onSpeechTranscript(CaptionProtocol.Transcript("to the", false, false))
        assertEquals("and then we went to the", text.draftText)
        text.setDraftTranslation("and then we went to the", "y luego fuimos a la")
        val hidden = text.view("translated", translating = true, hideOriginal = true)
        assertEquals(CaptionDisplay("", "y luego fuimos a la"), hidden)
        // Un borrador que ya no corresponde a la frase en curso no se muestra.
        text.setDraftTranslation("something else", "otra cosa")
        assertEquals("y luego fuimos a la", text.view("translated", translating = true).pending)
    }

    @Test fun languageCodesPerService() {
        assertEquals("zh-CN", CaptionProtocol.googleTarget("zh"))
        assertEquals("iw", CaptionProtocol.googleTarget("he"))
        assertTrue(CaptionProtocol.deeplSupports("es"))
        assertFalse(CaptionProtocol.deeplSupports("hi"))
        assertEquals("ZH-HANT", CaptionProtocol.deeplTarget("zh-TW"))
        assertEquals(37, CaptionProtocol.TARGET_LANGUAGES.size)
        assertEquals("Japanese", CaptionProtocol.LANGUAGE_NAMES["ja"])
        assertFalse(CaptionProtocol.listenUrl("multi").contains("smart_format"))
    }

    private fun texts(list: List<CaptionProtocol.Transcript>) = list.map { (if (it.isFinal) "F:" else "I:") + it.text }

    @Test fun domTrackerTurnsGrowingLinesIntoInterimText() {
        val tracker = DomCaptionTracker()
        assertEquals(listOf("I:Hello"), texts(tracker.update("Hello")))
        assertEquals(listOf("I:Hello there"), texts(tracker.update("Hello  there")))
        assertTrue(tracker.update("Hello there").isEmpty())
        assertEquals("Hello there", tracker.settle()?.text)
        assertNull(tracker.settle())
        // Tras darlo por terminado solo se envía lo nuevo.
        assertEquals(listOf("I:friend"), texts(tracker.update("Hello there friend")))
    }

    @Test fun domTrackerDoesNotRepeatLinesThatScrollUp() {
        val tracker = DomCaptionTracker()
        tracker.update("line one text line two text")
        assertEquals(
            listOf("F:line one text line two text", "I:line three"),
            texts(tracker.update("line two text line three"))
        )
        assertEquals(listOf("F:line three"), texts(tracker.update("")))
    }

    @Test fun domTrackerReplacesWholeSentences() {
        val tracker = DomCaptionTracker()
        tracker.update("Where are you going?")
        assertEquals(listOf("F:Where are you going?", "I:Home."), texts(tracker.update("Home.")))
    }

    @Test fun domOverlapRespectsWordBoundaries() {
        assertEquals(9, DomCaptionTracker.overlap("we went home", "went home now"))
        assertEquals(0, DomCaptionTracker.overlap("the cathedral", "dral is old"))
        assertEquals(0, DomCaptionTracker.overlap("abc", "xyz"))
    }

    @Test fun nova2FallbackRefusesMultiLanguageAndSingleRetry() {
        assertFalse("nova-2 rejects language=multi with HTTP 400",
            CaptionProtocol.shouldFallbackToNova2(400, "nova-3", "multi", alreadyTried = false))
        assertFalse(CaptionProtocol.shouldFallbackToNova2(403, "nova-3", "multi", alreadyTried = false))
        assertTrue(CaptionProtocol.shouldFallbackToNova2(400, "nova-3", "en", alreadyTried = false))
        assertTrue(CaptionProtocol.shouldFallbackToNova2(400, "nova-3", "es", alreadyTried = false))
        assertFalse("HTTP 401 is an auth error and must not retry with nova-2",
            CaptionProtocol.shouldFallbackToNova2(401, "nova-3", "es", alreadyTried = false))
        assertFalse(CaptionProtocol.shouldFallbackToNova2(400, "nova-3", "en", alreadyTried = true))
        assertFalse(CaptionProtocol.shouldFallbackToNova2(400, "nova-2", "en", alreadyTried = false))
        assertFalse(CaptionProtocol.shouldFallbackToNova2(500, "nova-3", "en", alreadyTried = false))
    }

    @Test fun audioChunkRateLimiterAllowsInitialWebmHeaderBurst() {
        val limiter = AudioChunkRateLimiter(burstCapacity = 12, refillIntervalMs = 40L)
        repeat(12) { idx ->
            assertTrue("initial header/cluster chunk #$idx must not be dropped", limiter.tryAcquire(1000L))
        }
        assertFalse("13th instantaneous chunk exceeds burst cap", limiter.tryAcquire(1000L))
        assertFalse("no refill before 40ms", limiter.tryAcquire(1020L))
        assertTrue("refills 1 token after 40ms", limiter.tryAcquire(1040L))
        assertFalse("spent refilled token", limiter.tryAcquire(1040L))
        limiter.reset()
        assertTrue("reset restores burst capacity", limiter.tryAcquire(2000L))
    }

    @Test fun silenceDoesNotRenewReconnectBudget() {
        val budget = CaptionReconnectBudget()
        repeat(3) { attempt ->
            assertEquals(attempt, budget.next(3))
            budget.onTranscript("  ")
        }
        assertNull(budget.next(3))
        budget.onTranscript("Hola")
        assertEquals(0, budget.next(3))
    }

    @Test fun speakerDetectionIsAnOptInForBothAudioSources() {
        assertFalse(CaptionProtocol.listenUrl("es").contains("diarize_model"))
        assertTrue(CaptionProtocol.listenUrl("multi", separateSpeakers = true).contains("&diarize_model=latest"))
        val pcm = PlaybackPcm.listenUrl("es", "nova-2", separateSpeakers = true)
        assertTrue(pcm.contains("&diarize_model=latest&encoding=linear16"))
    }

    @Test fun confirmedWordsSeparateSpeakersWithoutSendingMarkersToTheTranslator() {
        val transcript = CaptionProtocol.parseResult("""
            {"type":"Results","start":0,"duration":2,"is_final":true,"speech_final":true,
             "channel":{"alternatives":[{"transcript":"Hola. ¿Qué tal?","words":[
               {"word":"hola","punctuated_word":"Hola.","start":0.05,"end":0.5,"speaker":0},
               {"word":"qué","punctuated_word":"¿Qué","start":0.55,"end":0.8,"speaker":1},
               {"word":"tal","punctuated_word":"tal?","start":0.8,"end":1.1,"speaker":1}
             ]}]}}
        """.trimIndent())!!
        val text = CaptionText()
        text.onSpeechTranscript(transcript.copy(isFinal = false))
        assertEquals("Hola. ¿Qué tal?", text.view("original", translating = false).pending)
        assertEquals(listOf(0, 1, 1), transcript.words.map { it.speaker })
        val (a, b) = text.onSpeechTranscript(transcript)
        assertEquals("Hola.", a.original)
        assertEquals("¿Qué tal?", b.original)
        assertEquals("Hola.\n— ¿Qué tal?", text.view("original", translating = false).primary)
        text.setTranslation(a.id, "Hello.")
        text.setTranslation(b.id, "How are you?")
        assertEquals(CaptionDisplay("Hello.\n— How are you?", "", "Hola.\n— ¿Qué tal?"),
            text.view("both", translating = true))
    }

    @Test fun aShortEndpointDoesNotBreakTheLineButALongGapInsideAResultDoes() {
        val text = CaptionText()
        text.onSpeechTranscript(CaptionProtocol.Transcript("Hola", true, true, listOf(
            CaptionProtocol.Word("Hola", 0.0, 0.2, 0)
        ), 0.45))
        text.onSpeechTranscript(CaptionProtocol.Transcript("amiga. Bienvenida.", true, false, listOf(
            CaptionProtocol.Word("amiga.", 0.5, 0.8, 0),
            CaptionProtocol.Word("Bienvenida.", 1.5, 1.8, 0)
        ), 1.9))
        assertEquals("Hola amiga.\nBienvenida.", text.view("original", translating = false).primary)
    }

    @Test fun recognizesAnUtteranceEndOnlyForTheLatestFinishedWords() {
        val text = CaptionText()
        text.onSpeechTranscript(CaptionProtocol.Transcript("Uno.", true, false, listOf(
            CaptionProtocol.Word("Uno.", 0.4, 0.9, null)
        ), 0.9))
        text.onUtteranceEnd(0.2)
        text.onSpeechTranscript(CaptionProtocol.Transcript("Dos.", true, false, listOf(
            CaptionProtocol.Word("Dos.", 1.1, 1.3, null)
        ), 1.3))
        assertEquals("Uno. Dos.", text.view("original", translating = false).primary)
        text.onUtteranceEnd(1.3)
        text.onSpeechTranscript(CaptionProtocol.Transcript("Tres.", true, false))
        assertEquals("Uno. Dos.\nTres.", text.view("original", translating = false).primary)
        assertNull(CaptionProtocol.parseMessage("""{"type":"UtteranceEnd","last_word_end":-1}"""))
    }

    @Test fun thePartOfAnInterimAfterTheFinalResultRemainsVisible() {
        val text = CaptionText()
        val first = CaptionProtocol.Word("Hola", 0.1, 0.4, null)
        val second = CaptionProtocol.Word("mundo", 0.9, 1.2, null)
        text.onSpeechTranscript(CaptionProtocol.Transcript("Hola mundo", false, false, listOf(first, second), 1.3))
        text.onSpeechTranscript(CaptionProtocol.Transcript("", false, false, end = 1.35))
        assertEquals("Hola mundo", text.interimText)
        text.onSpeechTranscript(CaptionProtocol.Transcript("Hola", true, true, listOf(first), 0.7))
        assertEquals(CaptionDisplay("Hola", "mundo"), text.view("original", translating = false))
        text.onSpeechTranscript(CaptionProtocol.Transcript("mundo", true, true, listOf(second), 1.3))
        assertEquals(CaptionDisplay("Hola\nmundo", ""), text.view("original", translating = false))
    }

    @Test fun resetOfTheStreamClockDoesNotCompareSpeakerIdsAcrossConnections() {
        val text = CaptionText()
        text.onSpeechTranscript(CaptionProtocol.Transcript("Antes.", true, false, listOf(
            CaptionProtocol.Word("Antes.", 40.0, 41.0, 2)
        ), 41.0))
        text.resetSpeechClock()
        text.onSpeechTranscript(CaptionProtocol.Transcript("Después.", true, false, listOf(
            CaptionProtocol.Word("Después.", 0.0, 0.6, 0)
        ), 0.6))
        assertEquals("Antes.\nDespués.", text.view("original", translating = false).primary)
    }

    @Test fun captionTextHasTranslationTracksProvisionalAndFinal() {
        val text = CaptionText()
        val seg = text.onTranscript(CaptionProtocol.Transcript("Hello world", isFinal = true, speechFinal = true))!!
        assertFalse(text.hasTranslation(seg.id))
        text.setTranslation(seg.id, "Hola mundo", provisional = true)
        assertTrue(text.hasTranslation(seg.id))
        text.resetTranslations()
        assertFalse(text.hasTranslation(seg.id))
    }

    @Test fun japaneseAndUnspacedScriptsSegmentJoinAndDraftWithoutSpaces() {
        // 8 caracteres japoneses equivalen a ~4 palabras: cierra en pausa y se une sin espacios.
        assertEquals(4, CaptionProtocol.effectiveWordCount("今日はいい天気だ"))
        assertEquals("今日はいい天気ですね。", CaptionProtocol.joinCaptionParts("今日はいい", "天気ですね。"))
        assertEquals("ja", CaptionProtocol.inferScriptLanguage("今日は天気"))
        assertEquals("ko", CaptionProtocol.inferScriptLanguage("안녕하세요"))
        assertNull(CaptionProtocol.inferScriptLanguage("Hello world"))

        val text = CaptionText()
        text.onSpeechTranscript(CaptionProtocol.Transcript("今日はいい", isFinal = true, speechFinal = false))
        text.onSpeechTranscript(CaptionProtocol.Transcript("天気ですね", isFinal = false, speechFinal = false))
        assertEquals("今日はいい天気ですね", text.draftText)
        text.setDraftTranslation("今日はいい", "Hoy hace buen")
        assertEquals("Hoy hace buen", text.view("translated", translating = true).pending)

        text.onSpeechTranscript(CaptionProtocol.Transcript("天気ですね", isFinal = true, speechFinal = true))
        val unit = text.takeUnits(0L).single()
        assertEquals("今日はいい天気ですね", unit.text)

        val dom = DomCaptionTracker()
        dom.update("今日は本当にいい天気です")
        val next = dom.update("いい天気ですね明日も")
        assertEquals(listOf("F:今日は本当にいい天気です", "I:ね明日も"), texts(next))
    }

    @Test fun antiHallucinationFilterDropsMusicNoiseAndKeepsRealSpeech() {
        val musicBracket = CaptionProtocol.Transcript("[♪ Music ♪]", isFinal = true, speechFinal = true, confidence = 0.95)
        assertNull(CaptionProtocol.filterTranscript(musicBracket, recentSpeech = false))

        val musicLoop = CaptionProtocol.Transcript("あああああ", isFinal = true, speechFinal = true, confidence = 0.72)
        assertNull(CaptionProtocol.filterTranscript(musicLoop, recentSpeech = false))

        val syllableLoop = CaptionProtocol.Transcript("la la la la", isFinal = true, speechFinal = true, confidence = 0.70)
        assertNull(CaptionProtocol.filterTranscript(syllableLoop, recentSpeech = false))

        val lowConfidence = CaptionProtocol.Transcript("some random noise", isFinal = true, speechFinal = true, confidence = 0.35)
        assertNull(CaptionProtocol.filterTranscript(lowConfidence, recentSpeech = true))

        val ghostOutro = CaptionProtocol.Transcript("ご視聴ありがとうございました", isFinal = true, speechFinal = true, confidence = 0.75)
        assertNull(CaptionProtocol.filterTranscript(ghostOutro, recentSpeech = false))

        val realJapanese = CaptionProtocol.Transcript("今日は東京に行きます。", isFinal = true, speechFinal = true, confidence = 0.92, detectedLanguage = "ja")
        assertEquals(realJapanese, CaptionProtocol.filterTranscript(realJapanese, recentSpeech = false))

        val realThanks = CaptionProtocol.Transcript("Thank you for watching.", isFinal = true, speechFinal = true, confidence = 0.96)
        assertEquals(realThanks, CaptionProtocol.filterTranscript(realThanks, recentSpeech = true))
    }

    @Test fun explicitSourceLanguageAndSameLanguageShortCircuit() {
        assertTrue(CaptionProtocol.listenUrl("ja").contains("filler_words=false"))
        assertTrue(CaptionProtocol.googleBatchUrl("ja").contains("sl=ja"))
        assertTrue(CaptionProtocol.googleBatchUrl("multi").contains("sl=auto"))
        assertTrue(CaptionProtocol.deeplBatchBody(listOf("こんにちは"), "es", "ja").contains("&source_lang=JA"))
        assertFalse(CaptionProtocol.deeplBatchBody(listOf("hi"), "es", "multi").contains("source_lang"))
        assertTrue(CaptionProtocol.aiSystemPrompt("Spanish", "Japanese").contains("from Japanese into Spanish"))
        assertTrue(CaptionProtocol.sameLanguage("ja-JP", "ja"))
        assertFalse(CaptionProtocol.sameLanguage("ja", "es"))
        assertFalse(CaptionProtocol.sameLanguage("multi", "es"))
    }

    @Test fun parsesSpeechStartedDetectedLanguageAndDeduplicatesInterimBoundary() {
        val started = CaptionProtocol.parseMessage("""{"type":"SpeechStarted","timestamp":1.25}""")
        assertTrue(started is CaptionProtocol.StreamMessage.SpeechStarted)

        val res = CaptionProtocol.parseResult(
            """{"type":"Results","is_final":true,"speech_final":true,"channel":{"alternatives":[{"transcript":"こんにちは","confidence":0.94,"languages":["ja"],"words":[{"word":"こんにちは","start":0.1,"end":0.8,"confidence":0.95,"language":"ja"}]}]}}"""
        )!!
        assertEquals("ja", res.detectedLanguage)
        assertEquals(0.94, res.confidence, 0.001)

        // Jitter en el límite: si la palabra final coincide con la primera del borrador dentro de 0,15 s, no se repite.
        val text = CaptionText()
        val w1 = CaptionProtocol.Word("hello", 0.10, 0.40, null)
        val w2 = CaptionProtocol.Word("world", 0.45, 0.70, null)
        val w3 = CaptionProtocol.Word("today", 0.80, 1.10, null)
        text.onSpeechTranscript(CaptionProtocol.Transcript("hello world today", false, false, listOf(w1, w2, w3), 1.15))
        text.onSpeechTranscript(CaptionProtocol.Transcript("hello world", true, false, listOf(w1, w2.copy(end = 0.65)), 0.65))
        assertEquals("today", text.interimText)
    }

    @Test fun batcherRetainDropsOffscreenUnits() {
        val batcher = TranslationBatcher(delayMs = 0, maxChars = 500, maxLines = 10)
        batcher.add(TranslationBatcher.Item(1, "old"), now = 100)
        batcher.add(TranslationBatcher.Item(2, "visible"), now = 110)
        batcher.retain { it.id == 2L }
        assertEquals(listOf(2L), batcher.take(120)!!.map { it.id })
    }

    @Test fun japaneseCleanupStripsAsrSpacesAndInlineMusicTags() {
        assertEquals("今日は学校に行きました。", CaptionProtocol.cleanTranscriptText("今日 は 学校 に 行き ました 。"))
        assertEquals("本当にありがとう", CaptionProtocol.cleanTranscriptText("[Music] ♪ 本当 に ありがとう (拍手)"))
        assertEquals("Hello world today", CaptionProtocol.cleanTranscriptText("♪ Hello [Music] world today"))
        assertEquals("今日はいい天気です", CaptionProtocol.normalizeCacheText("今日はいい天気です。"))
        assertEquals("Hello world", CaptionProtocol.normalizeCacheText("Hello world."))
    }

    @Test fun preferredAutoLanguageDetectsPredominantlyJapaneseAndKoreanTitles() {
        assertEquals("ja", CaptionProtocol.preferredAutoLanguage("【アニメ】進撃の巨人 第1話"))
        assertEquals("ko", CaptionProtocol.preferredAutoLanguage("한국어 뉴스 생방송"))
        assertEquals("multi", CaptionProtocol.preferredAutoLanguage("Reviewing 進撃の巨人 Episode 1 in English"))
        assertEquals("multi", CaptionProtocol.preferredAutoLanguage("Cómo aprender programación"))
    }

    @Test fun antiHallucinationPrunesEdgeNoiseAndBlocksMusicPairAndCrossSegmentLoops() {
        // Bucle de 2 palabras / par repetido típico de canciones.
        val pairLoop = CaptionProtocol.Transcript("oh yeah oh yeah", isFinal = true, speechFinal = true, confidence = 0.85)
        assertNull(CaptionProtocol.filterTranscript(pairLoop, recentSpeech = false))

        val doubleWord = CaptionProtocol.Transcript("la la", isFinal = true, speechFinal = true, confidence = 0.80)
        assertNull(CaptionProtocol.filterTranscript(doubleWord, recentSpeech = false))

        // Parcial flojo durante música (sin voz confirmada reciente) nunca parpadea en pantalla.
        val weakInterim = CaptionProtocol.Transcript("okay", isFinal = false, speechFinal = false, confidence = 0.65)
        assertNull(CaptionProtocol.filterTranscript(weakInterim, recentSpeech = false))

        // Palabra fantasma de bajísima confianza (< 0.35) pegada al inicio de una frase real se recorta.
        val withEdgeNoise = CaptionProtocol.Transcript(
            text = "uh Today we build",
            isFinal = true,
            speechFinal = true,
            words = listOf(
                CaptionProtocol.Word("uh", 0.0, 0.1, null, confidence = 0.20),
                CaptionProtocol.Word("Today", 0.2, 0.5, null, confidence = 0.96),
                CaptionProtocol.Word("we", 0.5, 0.6, null, confidence = 0.95),
                CaptionProtocol.Word("build", 0.6, 0.9, null, confidence = 0.94)
            ),
            confidence = 0.88
        )
        val cleaned = CaptionProtocol.filterTranscript(withEdgeNoise, recentSpeech = true)!!
        assertEquals("Today we build", cleaned.text)
        assertEquals(3, cleaned.words.size)

        // Bucle entre segmentos consecutivos durante música continua.
        val guard = CaptionProtocol.HallucinationLoopGuard(windowMs = 12_000L)
        assertFalse(guard.shouldSuppress("Thank you.", confidence = 0.85, nowMs = 1_000L))
        assertTrue("segunda repetición dudosa en <12 s se descarta",
            guard.shouldSuppress("Thank you!", confidence = 0.85, nowMs = 4_000L))
        assertFalse("pasada la ventana vuelve a aceptarse",
            guard.shouldSuppress("Thank you.", confidence = 0.85, nowMs = 20_000L))
    }

    @Test fun incompleteJapaneseAndLatinClausesWaitForPredicateBeforeTranslating() {
        assertTrue(CaptionText.endsWithIncompleteClause("今日は学校に"))
        assertTrue(CaptionText.endsWithIncompleteClause("それは本当じゃ"))
        assertTrue(CaptionText.endsWithIncompleteClause("I went home because"))
        assertFalse(CaptionText.endsWithIncompleteClause("今日は学校に行きませんでした。"))

        // En japonés SOV, una pausa breve tras «に» o «じゃ» NO corta la frase antes de la negación «ない».
        val text = CaptionText()
        text.onSpeechTranscript(CaptionProtocol.Transcript("それは本当じゃ", isFinal = true, speechFinal = true))
        assertTrue("no debe traducir aún la cláusula inconclusa", text.takeUnits(0L).isEmpty())
        text.onSpeechTranscript(CaptionProtocol.Transcript("ないと思います。", isFinal = true, speechFinal = true))
        val unit = text.takeUnits(10L).single()
        assertEquals("それは本当じゃないと思います。", unit.text)

        // Un borrador anticipado diminuto no congela una frase larga que ya cambió de sentido.
        val stale = CaptionText()
        stale.onSpeechTranscript(CaptionProtocol.Transcript("今日は雨が", isFinal = false, speechFinal = false))
        stale.setDraftTranslation("今日は雨が", "Hoy la lluvia")
        stale.onSpeechTranscript(CaptionProtocol.Transcript("今日は雨が降らないと思いますから傘は要りません", isFinal = false, speechFinal = false))
        assertEquals("Hoy la lluvia no debe congelarse sobre la frase larga negada",
            "今日は雨が降らないと思いますから傘は要りません", stale.view("translated", translating = true).pending)
    }
}
