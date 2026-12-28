package com.xerxes.videodroid

import com.xerxes.videodroid.ui.QueueCopy
import com.xerxes.videodroid.ui.QueueTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The queue row's wording and actions are a contract with the field logs, so they are pinned
 * here rather than left inside a layout binder.
 */
class QueueCopyTest {

    private fun state(
        failed: Boolean = false,
        failReason: String = "",
        url: String = "https://example.com/v",
        paused: Boolean = false,
        running: Boolean = false,
        online: Boolean = true,
        progress: Int = 0,
    ) = QueueCopy.state(failed, failReason, url, paused, running, online, progress)

    @Test
    fun failureReasonLivesInTheStateLineNotTheTitle() {
        val s = state(failed = true, failReason = "HTTP 403")
        assertEquals("Failed", s.label)
        assertEquals("The site refused the download (403)", s.text)
        assertEquals(QueueTone.BAD, s.tone)
        // the title is the real name, never the error
        assertEquals("[Studio] Some Scene", QueueCopy.title("[Studio] Some Scene", "https://x"))
    }

    @Test
    fun blankFailureReasonStillSaysSomethingUseful() {
        val s = state(failed = true, failReason = "")
        assertEquals("Failed", s.label)
        assertTrue(s.text.isNotBlank())
    }

    @Test
    fun pausedKeepsItsProgress() {
        assertEquals("Paused", state(paused = true, progress = 40).label)
        assertEquals("40% complete", state(paused = true, progress = 40).text)
        assertEquals("Ready to resume", state(paused = true, progress = 0).text)
        assertEquals(QueueTone.WARN, state(paused = true).tone)
    }

    @Test
    fun runningShowsPercentOrEllipsis() {
        assertEquals("Downloading", state(running = true, progress = 12).label)
        assertEquals("12%", state(running = true, progress = 12).text)
        assertEquals("Starting…", state(running = true, progress = 0).text)
        assertEquals(QueueTone.BUSY, state(running = true).tone)
    }

    @Test
    fun offlineWordingIsExact() {
        val s = state(online = false)
        assertEquals("Waiting", s.label)
        assertEquals("No connection", s.text)
        assertFalse(s.text.contains("resumes automatically"))
    }

    @Test
    fun queuedIsTheFallback() {
        assertEquals("Queued", state(progress = 7).label)
        assertEquals("7%", state(progress = 7).text)
        assertEquals("Waiting to start", state().text)
        assertEquals(QueueTone.NEUTRAL, state().tone)
    }

    @Test
    fun failedOutranksPausedAndRunning() {
        val s = state(failed = true, failReason = "boom", paused = true, running = true, progress = 90)
        assertEquals("Failed", s.label)
    }

    @Test
    fun detailCarriesQualityAndSpeedNeverTheState() {
        assertEquals("1080p · 2.1 MB/s · 00:42", QueueCopy.detail("1080p", "2.1 MB/s · 00:42"))
        assertEquals("720p", QueueCopy.detail("720p", ""))
        assertEquals("", QueueCopy.detail("", ""))
    }

    @Test
    fun failedRowSaysRemoveAndHasNoPause() {
        assertEquals("Remove", QueueCopy.cancelLabel(failed = true))
        assertEquals("Cancel", QueueCopy.cancelLabel(failed = false))
        assertFalse(QueueCopy.showPause(failed = true))
        assertTrue(QueueCopy.showPause(failed = false))
    }

    @Test
    fun pauseLabelFollowsState() {
        assertEquals("Resume", QueueCopy.pauseLabel(paused = true))
        assertEquals("Pause", QueueCopy.pauseLabel(paused = false))
    }

    @Test
    fun retryOnlyForRetryableFailures() {
        assertFalse(QueueCopy.showRetry(failed = false, failReason = "HTTP 500"))
        assertFalse(QueueCopy.showRetry(failed = true, failReason = "no video in this tweet"))
        assertFalse(QueueCopy.showRetry(failed = true, failReason = "This account is private"))
        assertTrue(QueueCopy.showRetry(failed = true, failReason = "HTTP 503"))
    }

    @Test
    fun progressBarOnlyWhenThereIsSomethingToShow() {
        assertTrue(QueueCopy.showProgress(progress = 1, running = false))
        assertTrue(QueueCopy.showProgress(progress = 0, running = true))
        assertFalse(QueueCopy.showProgress(progress = 0, running = false))
    }

    @Test
    fun bulkPauseLabelCountsPausedRows() {
        assertEquals("Pause all", QueueCopy.bulkPauseLabel(0))
        assertEquals("Resume all (3)", QueueCopy.bulkPauseLabel(3))
    }

    @Test
    fun clearFailedLabelCarriesTheCount() {
        assertEquals("Clear failed (1)", QueueCopy.clearFailedLabel(1))
        assertEquals("Clear failed (4)", QueueCopy.clearFailedLabel(4))
    }

    @Test
    fun mainRowNeverShowsATechnicalDump() {
        val s = state(
            failed = true,
            failReason = "DownloadError: ERROR: You have requested merging of multiple formats " +
                "but ffmpeg is not installed. Aborting due to --abort-on-error",
        )
        assertEquals("Failed", s.label)
        assertFalse(s.text.contains("DownloadError"))
        assertFalse(s.text.contains("ffmpeg"))
        assertTrue(s.text.contains("Details"))
    }

    @Test
    fun detailsCarriesRedactedTechnicalReasonAndHost() {
        val job = QueuedJob(
            url = "https://x.com/a/status/1?token=secret",
            opts = FormatOptions(
                dlQuality = "Source",
                exportHeight = 0,
                aspect = "original",
                trimEnabled = false,
                exportEnabled = true,
            ),
            failed = true,
            failReason = "DownloadError: ERROR: https://x.com/a/status/1?token=secret failed",
            progress = 12,
            attempts = 2,
        )
        val d = QueueCopy.details(job, "Failed")
        assertTrue(d.contains("State: Failed"))
        assertTrue(d.contains("Settings: Source · Original · trim off"))
        assertTrue(d.contains("Source: x.com"))
        assertTrue(d.contains("Attempts: 2"))
        assertTrue(d.contains("Error detail:"))
        assertFalse(d.contains("secret"))
    }

    @Test
    fun titleFallsBackToUrlAndTrims() {
        assertEquals("https://x/v", QueueCopy.title("", "https://x/v"))
        assertEquals("Name", QueueCopy.title("  Name  ", "https://x/v"))
    }

    @Test
    fun urlIsSecondaryOnlyWhenATitleExists() {
        assertEquals("", QueueCopy.secondaryUrl("", "https://x/v"))
        assertEquals("https://x/v", QueueCopy.secondaryUrl("Name", " https://x/v "))
    }

    @Test
    fun pausedReasonSaysWhy() {
        assertEquals("Paused by you", QueueCopy.pausedReason(networkPaused = false))
        assertEquals("No connection — resumes when online", QueueCopy.pausedReason(networkPaused = true))
    }

    @Test
    fun screenReaderCopyForStateAndQueueButton() {
        assertEquals(
            "Paused at 20 percent",
            QueueCopy.stateDescription("Paused", "20% complete", paused = true, progress = 20),
        )
        assertEquals(
            "Paused by you",
            QueueCopy.stateDescription("Paused", "Ready to resume", paused = true, progress = 0),
        )
        assertEquals("Queue, 1 item", QueueCopy.queueButtonDescription(1))
        assertEquals("Queue, 5 items", QueueCopy.queueButtonDescription(5))
        assertEquals("20 percent", QueueCopy.progressDescription(20))
    }
}
