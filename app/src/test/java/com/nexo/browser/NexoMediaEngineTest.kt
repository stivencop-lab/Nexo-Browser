package com.nexo.browser

import com.nexo.browser.media.MediaSitePrefs
import com.nexo.browser.media.NexoMediaEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoMediaEngineTest {
    @Test
    fun clampSpeedEnforcesSupportedRange() {
        assertEquals(0.25f, MediaSitePrefs.clampSpeed(0.1f), 0.001f)
        assertEquals(1.5f, MediaSitePrefs.clampSpeed(1.5f), 0.001f)
        assertEquals(3.0f, MediaSitePrefs.clampSpeed(5.0f), 0.001f)
        assertEquals(1.0f, MediaSitePrefs.clampSpeed(Float.NaN), 0.001f)
    }

    @Test
    fun clampSeekStepEnforcesSupportedRange() {
        assertEquals(3, MediaSitePrefs.clampSeekStep(0))
        assertEquals(5, MediaSitePrefs.clampSeekStep(5))
        assertEquals(15, MediaSitePrefs.clampSeekStep(15))
        assertEquals(30, MediaSitePrefs.clampSeekStep(30))
        assertEquals(60, MediaSitePrefs.clampSeekStep(99))
    }

    @Test
    fun clampOffsetAndFormatOffset() {
        assertEquals(-5000, MediaSitePrefs.clampOffsetMs(-9999))
        assertEquals(5000, MediaSitePrefs.clampOffsetMs(9999))
        assertEquals("+0.50 s", NexoMediaEngine.formatOffset(500))
        assertEquals("-0.25 s", NexoMediaEngine.formatOffset(-250))
        assertEquals("0.00 s", NexoMediaEngine.formatOffset(0))
    }

    @Test
    fun normalizeHostStripsSchemeAndWww() {
        assertEquals("youtube.com", MediaSitePrefs.normalizeHost("https://www.YouTube.com/watch?v=1"))
        assertEquals("vimeo.com", MediaSitePrefs.normalizeHost("vimeo.com"))
        assertEquals("", MediaSitePrefs.normalizeHost("   "))
    }

    @Test
    fun selectCuesAtTimeAppliesOffsetWithoutModifyingMediaTime() {
        val cues = listOf(
            NexoMediaEngine.TimedCue(0, 1.0, 3.0, "Primera línea"),
            NexoMediaEngine.TimedCue(1, 3.5, 6.0, "Segunda línea")
        )
        // Sin offset en t=2.8 -> primera línea
        assertEquals(listOf(0), NexoMediaEngine.selectCuesAtTime(cues, 2.8, 0).map { it.id })
        // Adelantar subtítulos +1.0 s -> en t=2.8 corresponde t_shifted=3.8 -> segunda línea
        assertEquals(listOf(1), NexoMediaEngine.selectCuesAtTime(cues, 2.8, 1000).map { it.id })
        // Retrasar subtítulos -1.0 s -> en t=4.0 corresponde t_shifted=3.0 (límite exclusivo) -> vacío
        assertTrue(NexoMediaEngine.selectCuesAtTime(cues, 4.0, -1000).isEmpty())
        // Tiempo negativo resultante se acota a 0.0 sin fallar
        assertTrue(NexoMediaEngine.selectCuesAtTime(cues, 0.2, -5000).isEmpty())
    }

    @Test
    fun siteConfigDefaultDetection() {
        assertTrue(MediaSitePrefs.SiteConfig().isDefault())
        assertFalse(MediaSitePrefs.SiteConfig(speed = 1.25f).isDefault())
        assertFalse(MediaSitePrefs.SiteConfig(captionOffsetMs = -250).isDefault())
    }

    @Test
    fun snapshotExtrapolatesPositionAndTracksMutedState() {
        val playing = NexoMediaEngine.MediaSnapshot(
            tabId = "t1",
            present = true,
            playing = true,
            playbackRate = 1.5f,
            currentTimeSec = 10.0,
            durationSec = 30.0,
            reportedAtMs = 1_000L,
            muted = true
        )
        assertTrue(playing.muted)
        assertEquals(13.0, playing.positionNow(3_000L), 0.001)
        assertEquals(30.0, playing.positionNow(40_000L), 0.001)

        val paused = playing.copy(playing = false, muted = false)
        assertFalse(paused.muted)
        assertEquals(10.0, paused.positionNow(9_000L), 0.001)
    }

    @Test
    fun optimisticSeekStaysInsideTheVideo() {
        assertEquals(70.0, NexoMediaEngine.optimisticSeekPosition(70.0, 120.0), 0.001)
        assertEquals(120.0, NexoMediaEngine.optimisticSeekPosition(150.0, 120.0), 0.001)
        assertEquals(0.0, NexoMediaEngine.optimisticSeekPosition(-8.0, 120.0), 0.001)
        // Sin duración (directo o metadatos pendientes) solo se evita lo negativo.
        assertEquals(500.0, NexoMediaEngine.optimisticSeekPosition(500.0, 0.0), 0.001)
        assertEquals(0.0, NexoMediaEngine.optimisticSeekPosition(Double.NaN, 120.0), 0.001)
    }

    @Test
    fun snapshotIsSeekableUnlessThePageSaysOtherwise() {
        val snap = NexoMediaEngine.MediaSnapshot(tabId = "t", present = true, durationSec = 60.0)
        assertTrue("old reports without the flag keep seeking enabled", snap.seekable)
        assertFalse(snap.copy(seekable = false).seekable)
    }

    @Test
    fun iframePlayerRoutingSendsCommandsToTheFrameThatOwnsTheVideo() {
        // Con video propio en la página principal, solo a ella (no a anuncios en iframes).
        assertEquals("top", SubframeVideo.commandTarget("seek_relative", mainVideo = true, videoFrame = null))
        // Reproductor incrustado: solo a su iframe.
        assertEquals("abc", SubframeVideo.commandTarget("seek_to", mainVideo = false, videoFrame = "abc"))
        // Sin datos: como antes, a todos los marcos.
        assertEquals(null, SubframeVideo.commandTarget("play", mainVideo = false, videoFrame = null))
        // El modo cine y el desfase de subtítulos necesitan a todos los marcos.
        assertEquals(null, SubframeVideo.commandTarget("set_nexo_player", mainVideo = false, videoFrame = "abc"))
        assertEquals(null, SubframeVideo.commandTarget("set_caption_offset", mainVideo = true, videoFrame = null))
    }

    @Test
    fun iframePlayerSelectionPrefersThePlayingOrClearlyLargerVideo() {
        assertTrue(SubframeVideo.takesOver(null, "a", false, false, 0, 100))
        assertTrue(SubframeVideo.takesOver("a", "a", true, false, 100, 100))
        assertTrue(SubframeVideo.takesOver("a", "b", false, true, 900, 100))
        assertFalse(SubframeVideo.takesOver("a", "b", true, false, 100, 900))
        assertFalse(SubframeVideo.takesOver("a", "b", false, false, 100, 140))
        assertTrue(SubframeVideo.takesOver("a", "b", false, false, 100, 200))
    }
}
