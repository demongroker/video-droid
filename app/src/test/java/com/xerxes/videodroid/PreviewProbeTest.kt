package com.xerxes.videodroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The preview parses one flat engine record. A malformed or truncated record must fail
 * cleanly — a half-parsed clip would open a black player with no explanation.
 */
class PreviewProbeTest {

    private val okRecord = listOf(
        "1", "720", "1", "Big Buck Bunny", "635",
        "User-Agent=Mozilla/5.0;Referer=https://youtube.com/",
        "https://rr3---sn-x.googlevideo.com/videoplayback?a=b",
    ).joinToString("\u001f")

    @Test
    fun parsesAFullRecord() {
        val outcome = PreviewProbe.parse(okRecord)
        assertTrue(outcome is PreviewProbe.Outcome.Ok)
        val clip = (outcome as PreviewProbe.Outcome.Ok).clip
        assertEquals(720, clip.height)
        assertTrue(clip.muted)
        assertEquals("Big Buck Bunny", clip.title)
        assertEquals(635, clip.durationSec)
        assertEquals("Mozilla/5.0", clip.headers["User-Agent"])
        assertEquals("https://youtube.com/", clip.headers["Referer"])
        assertTrue(clip.url.startsWith("https://rr3"))
    }

    @Test
    fun engineFailureBecomesItsReason() {
        val outcome = PreviewProbe.parse("0\u001fERROR: [generic] nope: HTTP Error 404")
        assertTrue(outcome is PreviewProbe.Outcome.Fail)
        assertEquals("nope: HTTP Error 404", (outcome as PreviewProbe.Outcome.Fail).message)
    }

    @Test
    fun truncatedRecordFailsInsteadOfHalfParsing() {
        val trunc = "1\u001f720\u001f1\u001fTitle"
        assertTrue(PreviewProbe.parse(trunc) is PreviewProbe.Outcome.Fail)
    }

    @Test
    fun blankOrJunkFails() {
        assertTrue(PreviewProbe.parse(null) is PreviewProbe.Outcome.Fail)
        assertTrue(PreviewProbe.parse("") is PreviewProbe.Outcome.Fail)
        assertTrue(PreviewProbe.parse("\u001f\u001f") is PreviewProbe.Outcome.Fail)
    }

    @Test
    fun nonHttpUrlIsRefused() {
        val rec = listOf("1", "720", "0", "t", "1", "", "file:///etc/passwd").joinToString("\u001f")
        assertTrue(PreviewProbe.parse(rec) is PreviewProbe.Outcome.Fail)
    }

    @Test
    fun captionSaysWhatYouAreLookingAt() {
        val clip = PreviewProbe.Clip(720, muted = true, title = "t", durationSec = 635, headers = emptyMap(), url = "https://x/a")
        assertEquals("720p · 10:35 · no sound (video only)", PreviewProbe.caption(clip))
        val withAudio = clip.copy(muted = false, durationSec = 3725)
        assertEquals("720p · 1:02:05", PreviewProbe.caption(withAudio))
        assertEquals("no sound (video only)", PreviewProbe.caption(clip.copy(height = 0, durationSec = 0)))
    }

    @Test
    fun headersSkipJunkPairs() {
        assertEquals(
            mapOf("A" to "1", "B" to "2"),
            PreviewProbe.parseHeaders("A=1;garbage;B=2;=x;"),
        )
    }
}
