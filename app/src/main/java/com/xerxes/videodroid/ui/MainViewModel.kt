package com.xerxes.videodroid.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.xerxes.videodroid.DownloadQueue
import com.xerxes.videodroid.DownloadService
import com.xerxes.videodroid.FormatOptions
import com.xerxes.videodroid.FormatResult
import com.xerxes.videodroid.ClipboardLink
import com.xerxes.videodroid.SiteRules
import com.xerxes.videodroid.StorageGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Snapshot of the settings the user picked, read from the views and handed to
 * the ViewModel. Keeping this a plain data class means the ViewModel never
 * touches widgets.
 */
data class JobSettings(
    val quality: String,
    val exportOn: Boolean,
    val aspect: String,
    val trimOn: Boolean,
    val trimStart: Int,
    val trimEnd: Int,
    /** Audio-only job: no video pipeline, saved as m4a/opus. */
    val audioOnly: Boolean = false,
) {
    fun toFormatOptions(): FormatOptions =
        FormatOptions(quality, 0, aspect, 0, 3, trimOn, trimStart, trimEnd, exportOn, audioOnly)
}

/** Everything the screen renders. Immutable so the Activity can diff cheaply. */
data class MainUiState(
    val busy: Boolean = false,
    val queueCount: Int = 0,
    /** Jobs not failed and not paused — only these justify "working" and Cancel. */
    val activeJobs: Int = 0,
    val waiting: Int = 0,
    val statusText: String = "",
    val progressVisible: Boolean = false,
    val progressIndeterminate: Boolean = false,
    val progressPercent: Int? = null,
    val resultUri: Uri? = null,
    val lastFailUrl: String? = null,
    val openFailedVisible: Boolean = false,
    /** Epoch ms until which [statusText] must not be overwritten by the live status stream. */
    val stickyStatusUntil: Long = 0L,
)

/**
 * Screen text that only makes sense while something is queued or running.
 *
 * `refreshFromQueue()` used to leave the state untouched when the queue was empty, so after a
 * cancel (or a drained queue) the Download screen kept showing "Working…", a lit **Cancel
 * current** button and a "working" status pill with nothing queued at all.
 */
object QueueStatusText {

    private val PREFIXES = listOf(
        "Queued (",
        "Working...",
        "Working…",
        "Starting",
        "Cancelling",
        "Resuming",
        "Paused",
        "Stopped",
        "Downloading",
        "Waiting for connection",
    )

    fun isTransient(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        return PREFIXES.any { t.startsWith(it) }
    }
}

/**
 * Screen logic for MainActivity: job state machine, background IO and
 * DownloadService callbacks. The Activity only binds views and forwards
 * user intent here.
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(MainUiState())
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    /** Re-read the persisted queue after returning to the screen. */
    fun refreshFromQueue() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val q = DownloadQueue.size(getApplication())
                val active = DownloadQueue.activeCount(getApplication())
                val waiting = if (active > 0) DownloadQueue.waiting(getApplication()) else 0
                val corrupt = DownloadQueue.consumeCorruptNotice()
                QueueSnapshot(q, active, waiting, corrupt)
            }
            val q = snapshot.size
            val active = snapshot.active
            val waiting = snapshot.waiting
            val corrupt = snapshot.corrupt
            _state.update {
                when {
                    corrupt != null -> it.copy(statusText = corrupt, queueCount = q, activeJobs = active)
                    active > 0 -> it.copy(
                        busy = true,
                        queueCount = q,
                        activeJobs = active,
                        waiting = waiting,
                        statusText = if (waiting > 0) "Queued ($waiting)\nWorking..." else "Working...",
                        progressVisible = false,
                    )
                    else -> it.copy(
                        // No live jobs is the truth: the screen must not keep claiming
                        // "Working..." with a lit "Cancel current" button after the queue has
                        // drained, been cancelled, or only failed rows remain. The failed rows
                        // stay visible on the Queue tab, so queueCount keeps the real total.
                        busy = false,
                        queueCount = q,
                        activeJobs = 0,
                        waiting = 0,
                        progressVisible = false,
                        progressIndeterminate = false,
                        progressPercent = null,
                        statusText = if (QueueStatusText.isTransient(it.statusText)) "" else it.statusText,
                    )
                }
            }
        }
    }

    fun setStatus(msg: String) = _state.update { it.copy(statusText = msg) }

    /** Copy a SAF content:// video into app storage so FFmpeg can read it. */
    fun importLocalVideo(uri: Uri, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(statusText = "Reading local video…") }
            val path = withContext(Dispatchers.IO) {
                try {
                    val ctx = getApplication<Application>()
                    val mime = ctx.contentResolver.getType(uri) ?: "video/mp4"
                    val ext = when {
                        mime.contains("quicktime") -> "mov"
                        mime.contains("webm") -> "webm"
                        mime.contains("mkv") -> "mkv"
                        mime.contains("mp2t") -> "ts"
                        mime.contains("avi") -> "avi"
                        else -> "mp4"
                    }
                    val dest = File(ctx.filesDir, "local_input.$ext")
                    ctx.contentResolver.openInputStream(uri)?.use { ins ->
                        dest.outputStream().use { outs -> ins.copyTo(outs) }
                    }
                    if (dest.exists() && dest.length() > 0) dest.absolutePath else null
                } catch (_: Throwable) {
                    null
                }
            }
            if (path == null) _state.update { it.copy(statusText = "Could not read that video") }
            onResult(path)
        }
    }

    /**
     * Queue a job. [url] may be empty when [localPath] points at an imported file.
     */
    fun startJob(url: String, localPath: String?, settings: JobSettings) {
        val ctx = getApplication<Application>()
        // A paste can carry several links. Queue the lot instead of downloading only the
        // first one and leaving the rest in the field where they would be overwritten.
        val batch = if (localPath.isNullOrBlank()) ClipboardLink.splitLinks(url) else emptyList()
        if (batch.size > 1) {
            startBatch(batch, settings)
            return
        }
        _state.update {
            it.copy(
                busy = true,
                activeJobs = maxOf(it.activeJobs, 1),
                resultUri = null,
                lastFailUrl = url.ifEmpty { null },
                openFailedVisible = false,
                progressVisible = false,
                progressIndeterminate = false,
                progressPercent = null,
                stickyStatusUntil = 0L,
            )
        }
        viewModelScope.launch {
            // Duplicates must say so out loud. The service's enqueue() returns -1 for a link
            // that is already queued, but start() is fire-and-forget, so before this check the
            // owner tapped Add and saw nothing happen.
            val duplicate = withContext(Dispatchers.IO) {
                url.isNotEmpty() && DownloadQueue.has(ctx, url)
            }
            if (duplicate) {
                _state.update {
                    it.copy(
                        busy = false,
                        statusText = "Already in queue — that link is waiting.\nSee the Queue tab.",
                        stickyStatusUntil = System.currentTimeMillis() + 3000L,
                    )
                }
                return@launch
            }
            // A full disk cannot be retried into existence. Say so before anything starts.
            val freeBytes = withContext(Dispatchers.IO) {
                ((ctx.getExternalFilesDir(null) ?: ctx.filesDir)).usableSpace
            }
            StorageGuard.cannotStart(freeBytes)?.let { reason ->
                _state.update {
                    it.copy(
                        busy = false,
                        statusText = reason,
                        stickyStatusUntil = System.currentTimeMillis() + 5000L,
                    )
                }
                return@launch
            }
            // Second download from the same site: reuse what was picked last time instead of
            // asking again. The remembered value is what THIS job actually used, so one tap
            // with a different quality is enough to change it.
            val saved = withContext(Dispatchers.IO) {
                if (url.isEmpty()) null else SiteRules.saved(ctx, url)
            }
            val effective = if (saved == null) settings else settings.copy(
                quality = if (saved.audioOnly) settings.quality else saved.quality,
                audioOnly = saved.audioOnly,
                exportOn = if (saved.audioOnly) false else saved.exportOn,
            )
            val queuedAndActive = withContext(Dispatchers.IO) {
                val already = DownloadQueue.size(ctx)
                if (url.isNotEmpty()) {
                    runCatching { com.xerxes.videodroid.OpenPageActivity.storeJobUrl(ctx, url) }
                }
                DownloadService.start(ctx, url, effective.toFormatOptions(), localPath.orEmpty())
                if (url.isNotEmpty()) {
                    runCatching {
                        SiteRules.remember(
                            ctx,
                            url,
                            SiteRules.Rule(settings.quality, settings.audioOnly, settings.exportOn),
                        )
                    }
                }
                Pair(already, DownloadQueue.activeCount(ctx))
            }
            val queued = queuedAndActive.first
            val activeNow = queuedAndActive.second
            val host = SiteRules.host(url)
            _state.update {
                it.copy(
                    queueCount = queued,
                    activeJobs = activeNow,
                    statusText = when {
                        saved != null && host.isNotEmpty() && saved.quality != settings.quality ->
                            SiteRules.describe(host, saved)
                        queued > 0 -> "Queued ($queued)\nStarting..."
                        else -> "Starting..."
                    },
                )
            }
        }
    }

    /** Several links from one paste: one storage check, one status line, one queue entry each. */
    private fun startBatch(links: List<String>, settings: JobSettings) {
        val ctx = getApplication<Application>()
        _state.update {
            it.copy(busy = true, progressVisible = false, stickyStatusUntil = 0L)
        }
        viewModelScope.launch {
            val freeBytes = withContext(Dispatchers.IO) {
                (ctx.getExternalFilesDir(null) ?: ctx.filesDir).usableSpace
            }
            StorageGuard.cannotStart(freeBytes)?.let { reason ->
                _state.update {
                    it.copy(busy = false, statusText = reason, stickyStatusUntil = System.currentTimeMillis() + 5000L)
                }
                return@launch
            }
            val added = withContext(Dispatchers.IO) {
                var n = 0
                links.forEach { link ->
                    if (DownloadQueue.has(ctx, link)) return@forEach
                    val saved = SiteRules.saved(ctx, link)
                    val effective = if (saved == null) settings else settings.copy(
                        quality = if (saved.audioOnly) settings.quality else saved.quality,
                        audioOnly = saved.audioOnly,
                        exportOn = if (saved.audioOnly) false else saved.exportOn,
                    )
                    runCatching { com.xerxes.videodroid.OpenPageActivity.storeJobUrl(ctx, link) }
                    DownloadService.start(ctx, link, effective.toFormatOptions(), "")
                    runCatching {
                        SiteRules.remember(
                            ctx,
                            link,
                            SiteRules.Rule(settings.quality, settings.audioOnly, settings.exportOn),
                        )
                    }
                    n += 1
                }
                n
            }
            _state.update {
                it.copy(
                    busy = added > 0,
                    queueCount = DownloadQueue.size(ctx),
                    activeJobs = DownloadQueue.activeCount(ctx),
                    statusText = if (added == 0) {
                        "All ${links.size} links are already in the queue."
                    } else {
                        "Queued $added of ${links.size} links\nStarting..."
                    },
                    stickyStatusUntil = if (added == 0) System.currentTimeMillis() + 4000L else 0L,
                )
            }
        }
    }

    fun cancel() {
        val ctx = getApplication<Application>()
        _state.update {
            it.copy(statusText = "Cancelling...", progressVisible = false, openFailedVisible = false)
        }
        DownloadService.cancel(ctx)
    }

    /** DownloadService.Listener callback — download progress / stage text. */
    fun onServiceStatus(msg: String) {
        // A sticky notice (e.g. "Already in queue") must hold against the live
        // status stream, or it flashes for one frame and is overwritten the
        // moment the running job emits its next progress line.
        if (_state.value.stickyStatusUntil > System.currentTimeMillis()) return
        val active = msg.contains("Downloading") ||
            msg.contains("Converting") ||
            msg.contains("Trimming")
        if (!active) {
            _state.update { it.copy(statusText = msg, progressVisible = false) }
            return
        }
        val pct = JOB_PCT_RE.find(msg)?.groupValues?.get(1)?.toIntOrNull()
        _state.update {
            it.copy(
                statusText = msg,
                progressVisible = true,
                progressIndeterminate = pct == null || pct !in 0..100,
                progressPercent = pct?.takeIf { p -> p in 0..100 },
            )
        }
    }

    /** DownloadService.Listener callback — job finished (ok / cancelled / failed). */
    fun onServiceFinished(result: FormatResult) {
        viewModelScope.launch {
            val (remaining, active, waiting) = withContext(Dispatchers.IO) {
                val r = DownloadQueue.size(getApplication())
                val a = DownloadQueue.activeCount(getApplication())
                Triple(r, a, if (a > 0) DownloadQueue.waiting(getApplication()) else 0)
            }
            val prefix = if (remaining > 0) {
                if (waiting > 0) "Queued ($waiting)\n" else ""
            } else ""
            _state.update {
                if (result.ok && result.uri != null) {
                    // A duplicate is "finished" too, but it did not save anything — say what
                    // actually happened instead of claiming a new file was written.
                    val line = if (result.message.contains("Already", ignoreCase = true)) {
                        result.message
                    } else {
                        "Saved. Tap to open\n${result.uri}"
                    }
                    it.copy(
                        busy = active > 0,
                        queueCount = remaining,
                        activeJobs = active,
                        waiting = waiting,
                        resultUri = result.uri,
                        lastFailUrl = null,
                        openFailedVisible = false,
                        statusText = prefix + line,
                        progressVisible = false,
                        progressIndeterminate = false,
                        progressPercent = null,
                    )
                } else {
                    val cancelled = result.message.equals("Cancelled", ignoreCase = true)
                    it.copy(
                        busy = active > 0,
                        queueCount = remaining,
                        activeJobs = active,
                        waiting = waiting,
                        resultUri = null,
                        openFailedVisible = !cancelled && remaining == 0,
                        statusText = prefix + result.message,
                        progressVisible = false,
                        progressIndeterminate = false,
                        progressPercent = null,
                    )
                }
            }
        }
    }

    companion object {
        /** Honest bar: only real N% values; never invent a percentage. */
        private val JOB_PCT_RE =
            Regex("""(?:Downloading|Converting(?: \([^)]+\))?|Trimming) (\d+)%""")
    }

    private data class QueueSnapshot(
        val size: Int,
        val active: Int,
        val waiting: Int,
        val corrupt: String?,
    )
}
