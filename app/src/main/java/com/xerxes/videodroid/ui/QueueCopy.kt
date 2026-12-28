package com.xerxes.videodroid.ui

import com.xerxes.videodroid.ErrorText
import com.xerxes.videodroid.JobLog
import com.xerxes.videodroid.Privacy
import com.xerxes.videodroid.QueuedJob

/** Semantic tone of a queue row's state line. The UI maps tone → colour; copy never carries one. */
enum class QueueTone { NEUTRAL, GOOD, WARN, BAD, BUSY }

data class QueueStateLine(
    /** Short state badge: Failed / Downloading / Paused / Queued / Waiting. */
    val label: String,
    /** Human row message. Never an unprocessed yt-dlp/Python traceback. */
    val text: String,
    val tone: QueueTone,
)

/**
 * Pure copy + action rules for one queue row.
 *
 * The wording is a contract with the field logs and with the owner: the row shows a short
 * state badge and human message, the redacted technical reason lives behind Details, and a
 * failed row says Remove rather than Cancel. Keeping it here makes those rules unit-testable
 * instead of buried in a RecyclerView binder.
 */
object QueueCopy {

  fun state(
    failed: Boolean,
    failReason: String,
    url: String,
    paused: Boolean,
    running: Boolean,
    online: Boolean,
    progress: Int,
  ): QueueStateLine = when {
    failed -> QueueStateLine(
      label = "Failed",
      text = if (failReason.isBlank()) "Download failed" else ErrorText.queueMessage(failReason, url),
      tone = QueueTone.BAD,
    )
    paused -> QueueStateLine(
      label = "Paused",
      text = if (progress > 0) "$progress% complete" else "Ready to resume",
      tone = QueueTone.WARN,
    )
    running -> QueueStateLine(
      label = "Downloading",
      text = if (progress > 0) "$progress%" else "Starting…",
      tone = QueueTone.BUSY,
    )
    !online -> QueueStateLine("Waiting", "No connection", tone = QueueTone.WARN)
    else -> QueueStateLine(
      label = "Queued",
      text = if (progress > 0) "$progress%" else "Waiting to start",
      tone = QueueTone.NEUTRAL,
    )
  }

  /** Quality tag + live speed/ETA, never the state (that is its own line). */
  fun detail(quality: String, liveDetail: String): String =
    listOf(quality, liveDetail).filter { it.isNotBlank() }.joinToString(" · ")

  /**
   * The Details dialog. It is allowed to carry the redacted technical reason;
   * the main row is not. Host only — never the full link/title in this text.
   */
  fun details(job: QueuedJob, statusLabel: String): String {
    val out = StringBuilder()
    if (statusLabel.isNotBlank()) out.append("State: ").append(statusLabel).append('\n')
    out.append("Settings: ").append(job.opts.statusDetail()).append('\n')
    out.append("Source: ").append(JobLog.hostOf(job.url)).append('\n')
    if (job.attempts > 0) out.append("Attempts: ").append(job.attempts).append('\n')
    if (job.progress > 0) out.append("Progress: ").append(job.progress).append("%\n")
    val reason = Privacy.redact(job.failReason).trim()
    if (reason.isNotBlank()) {
      out.append('\n').append("Error detail:").append('\n').append(reason)
    }
    return out.toString().trimEnd()
  }

  fun title(displayName: String, url: String): String = displayName.ifBlank { url }.trim()

  /** The raw URL is shown as small secondary copy only once a real title exists. */
  fun secondaryUrl(displayName: String, url: String): String =
    if (displayName.isBlank()) "" else url.trim()

  /** Why a paused row is paused; "Paused" alone never answers "why". */
  fun pausedReason(networkPaused: Boolean): String =
    if (networkPaused) "No connection — resumes when online" else "Paused by you"

  /** Screen-reader copy for a row's state line; "Paused at 20 percent" beats "Paused · 20%". */
  fun stateDescription(
    label: String,
    text: String,
    paused: Boolean,
    progress: Int,
    networkPaused: Boolean = false,
  ): String = when {
    paused && progress > 0 -> "Paused at $progress percent"
    paused -> pausedReason(networkPaused)
    else -> "$label, $text"
  }

  /** Header badge copy: "Queue, 5 items" (singular for one). */
  fun queueButtonDescription(count: Int): String =
    if (count == 1) "Queue, 1 item" else "Queue, $count items"

  /** Progress bar copy; never leaves a bare bar with no spoken value. */
  fun progressDescription(progress: Int): String = "${progress.coerceIn(0, 100)} percent"

  /** Pause is meaningless on a failed row. */
  fun showPause(failed: Boolean): Boolean = !failed

  fun pauseLabel(paused: Boolean): String = if (paused) "Resume" else "Pause"

  /** Same call, clearer word: a failed row is removed, a live one is cancelled. */
  fun cancelLabel(failed: Boolean): String = if (failed) "Remove" else "Cancel"

  /** Retry only when the error is actually retryable — "no video in this post" is not. */
  fun showRetry(failed: Boolean, failReason: String): Boolean =
    failed && ErrorText.retryable(failReason)

  /** A progress bar is worth showing once there is progress or an active transfer. */
  fun showProgress(progress: Int, running: Boolean): Boolean = progress > 0 || running

  fun bulkPauseLabel(pausedCount: Int): String =
    if (pausedCount > 0) "Resume all ($pausedCount)" else "Pause all"

  /** Visible Clear failed chip next to Pause all; same wording as the More menu entry. */
  fun clearFailedLabel(failedCount: Int): String = "Clear failed ($failedCount)"
}
