package com.xerxes.videodroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditFixesTest {

    @Test fun mergeContainerUsesMp4ForH264Aac() {
        assertEquals("mp4", MergePolicy.containerFor("source.video.mp4", "source.audio.m4a"))
        assertEquals("mp4", MergePolicy.containerFor("clip.MP4", "sound.AAC"))
    }

    @Test fun mergeContainerUsesMkvForWebmOrOpus() {
        assertEquals("mkv", MergePolicy.containerFor("source.video.webm", "source.audio.webm"))
        assertEquals("mkv", MergePolicy.containerFor("source.video.mp4", "source.audio.webm"))
    }

    @Test fun muxArgsCopyBothStreamsWithoutShell() {
        val args = MergePolicy.muxArgs("/v.mp4", "/a.m4a", "/out.mp4", "mp4")
        val joined = args.joinToString(" ")
        assertTrue(joined.contains("-c copy"))
        assertTrue(joined.contains("-map 0:v:0"))
        assertTrue(joined.contains("-map 1:a:0"))
        assertTrue(joined.contains("-movflags +faststart"))
        assertEquals("/out.mp4", args.last())
    }

    @Test fun heightTagUsesActualOutputHeight() {
        assertEquals("720p", MergePolicy.heightTag(720, "4K"))
        assertEquals("2160p", MergePolicy.heightTag(2160, "720p"))
        assertEquals("source", MergePolicy.heightTag(0, "Source"))
    }

    @Test fun shareRejectsPlainTextAndFileUri() {
        assertNull(ShareLink.firstLink("hello"))
        assertNull(ShareLink.firstLink("just some words"))
        assertNull(ShareLink.acceptedUrl(null, "hello"))
        assertNull(ShareLink.acceptedUrl("file:///sdcard/a.mp4", null))
        assertNull(ShareLink.acceptedUrl("content://media/1", null))
    }

    @Test fun shareParsesFirstValidUrlNotFirstToken() {
        assertEquals(
            "https://example.com/watch?v=1",
            ShareLink.firstLink("look at this: https://example.com/watch?v=1 thanks!"),
        )
        assertEquals(
            "https://example.com/a",
            ShareLink.firstLink("hello\nhttps://example.com/a, more"),
        )
        assertEquals(
            "https://example.com/a",
            ShareLink.acceptedUrl(null, "hello https://example.com/a"),
        )
    }

    @Test fun shareAcceptsDataHttpUrl() {
        assertEquals(
            "https://example.com/x",
            ShareLink.acceptedUrl("https://example.com/x", null),
        )
    }

    @Test fun networkWatchdogPausesAtFiveMinutesAndResumesPausedQueue() {
        assertFalse(NetworkWatchdogPolicy.shouldPause(4))
        assertTrue(NetworkWatchdogPolicy.shouldPause(5))
        assertTrue(NetworkWatchdogPolicy.shouldPause(6))
        assertEquals("resume_all", NetworkWatchdogPolicy.restoredAction(2, true))
        assertEquals("idle", NetworkWatchdogPolicy.restoredAction(0, false))
    }

    @Test fun packagingErrorsGetHumanCopyAndNoRawFfmpeg() {
        val mapped = FormatWorker.mapError(
            "ERROR: You have requested merging of multiple formats but ffmpeg is not installed.",
        )
        assertFalse(mapped.contains("ffmpeg is not installed"))
        assertTrue(mapped.contains("combine"))
        assertTrue(MergePolicy.isPermanentPackagingError("ffmpeg is not installed"))
        assertTrue(FormatWorker.mapError("Video #1 is unavailable").contains("unavailable"))
        assertTrue(FormatWorker.mapError("Unable to download JSON metadata").contains("X"))
    }
}
