package com.xerxes.videodroid

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AuditRegressionTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @After fun cleanupQueue() {
        DownloadQueue.clear(ctx)
    }

    private fun opts(q: String = "1080p") = FormatOptions(
        dlQuality = q, exportHeight = 1080, aspect = "original", exportEnabled = false,
    )

    @Test fun subtitleArgsMapsExtraInputsAndMovesText() {
        val args = MergePolicy.subtitleArgs(
            "/work/merged.mp4",
            listOf("/work/source.video.en.srt", "/work/source.video.id.srt"),
            "/work/subtitled.mp4",
            "mp4",
        ).joinToString(" ")
        assertTrue(args.contains("-map 0:v:0 -map 0:a:0"))
        assertTrue(args.contains("-map 1:0 -map 2:0"))
        assertTrue(args.contains("-c copy -c:s mov_text"))
        assertTrue(args.contains("-metadata:s:s:0 language=en"))
        assertTrue(args.contains("-metadata:s:s:1 language=id"))
        assertTrue(args.endsWith("/work/subtitled.mp4"))
    }

    @Test fun pausedJobDoesNotCancelOtherActiveJobAndResumeIsClean() {
        val r = JobStopRegistry()
        r.start("a")
        r.start("b")
        assertTrue(r.cancel("a"))
        assertTrue(r.isCancelled("a"))
        assertFalse(r.isCancelled("b"))
        assertTrue(r.isActive("b"))
        // Worker A unwinds; its stop mark must not leak into the resumed run.
        r.finish("a")
        r.start("a")
        assertFalse(r.isCancelled("a"))
        assertTrue(r.isActive("a"))
        assertTrue(r.isActive("b"))
    }

    @Test fun manualPauseSurvivesNetworkRestore() {
        DownloadQueue.clear(ctx)
        val a = QueuedJob(url = "https://example.com/a", opts = opts())
        val b = QueuedJob(url = "https://example.com/b", opts = opts())
        val c = QueuedJob(url = "https://example.com/c", opts = opts())
        DownloadQueue.enqueue(ctx, a)
        DownloadQueue.enqueue(ctx, b)
        DownloadQueue.enqueue(ctx, c)
        val jobs = DownloadQueue.all(ctx)
        DownloadQueue.pause(ctx, jobs[0].id) // owner's manual pause
        val netIds = DownloadQueue.pauseAllForNetwork(ctx)
        assertEquals(2, netIds.size)
        assertEquals(3, DownloadQueue.pausedCount(ctx))
        assertEquals(2, DownloadQueue.networkPausedCount(ctx))
        assertEquals(2, DownloadQueue.resumeNetworkPaused(ctx))
        val after = DownloadQueue.all(ctx).associateBy { it.id }
        assertTrue(after[jobs[0].id]!!.paused)
        assertFalse(after[jobs[0].id]!!.networkPaused)
        assertFalse(after[jobs[1].id]!!.paused)
        assertFalse(after[jobs[2].id]!!.paused)
    }

    @Test fun quickShareTempIsCleanedButOtherAppFilesAreKept() {
        val shared = File(ctx.filesDir, "shared").apply { mkdirs() }
        val tmp = File(shared, "share-1.mp4").apply { writeText("x") }
        val keep = File(ctx.filesDir, "local_input.mp4").apply { writeText("x") }
        assertTrue(FormatWorker.isQuickShareTemp(ctx, tmp.absolutePath))
        assertTrue(FormatWorker.cleanupQuickShareTemp(ctx, tmp.absolutePath))
        assertFalse(tmp.exists())
        assertFalse(FormatWorker.isQuickShareTemp(ctx, keep.absolutePath))
        assertFalse(FormatWorker.cleanupQuickShareTemp(ctx, keep.absolutePath))
        assertTrue(keep.exists())
        keep.delete()
    }
}
