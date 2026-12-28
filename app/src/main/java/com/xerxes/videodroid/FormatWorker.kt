package com.xerxes.videodroid

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.Statistics
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FormatResult(val ok: Boolean, val message: String, val uri: Uri? = null)

data class FormatOptions(
    val dlQuality: String,
    val exportHeight: Int,
    val aspect: String,
    val fps: Int = 30,
    val crf: Int = 3,
    val trimEnabled: Boolean = true,
    val trimStart: Int = 1,
    val trimEnd: Int = 1,
    val exportEnabled: Boolean = true,
    /** Audio only: best m4a/opus stream, no video pipeline, saved as an audio file. */
    val audioOnly: Boolean = false,
) {
    fun aspectLabel(): String {
        val a = aspect.trim()
        if (a.equals("original", ignoreCase = true)) return "Original"
        if (a.startsWith("crop:", ignoreCase = true)) return "Fill ${a.substringAfter(':')}"
        if (a.startsWith("pad:", ignoreCase = true)) return "Fit ${a.substringAfter(':')}"
        return a
    }

    /** e.g. `720p · Fill 4:3 · trim off` or `720p · Fill 4:3 · trim 1s/1s` */
    fun statusDetail(): String {
        val trim = if (trimEnabled) "trim ${trimStart}s/${trimEnd}s" else "trim off"
        return "$dlQuality · ${aspectLabel()} · $trim"
    }

    companion object {
        const val DEFAULT_TRIM_S = 1
        /** Per-side cap so corrupt prefs cannot feed insane -ss/-t. */
        const val MAX_TRIM_S = 86_400

        fun clampTrimSeconds(raw: Int?, lastGood: Int = DEFAULT_TRIM_S): Int {
            val v = raw ?: return fallback(lastGood)
            if (v < 0 || v > MAX_TRIM_S) return fallback(lastGood)
            return v
        }

        fun parseTrimSeconds(text: String?, lastGood: Int = DEFAULT_TRIM_S): Int {
            return clampTrimSeconds(text?.trim()?.toIntOrNull(), lastGood)
        }

        private fun fallback(lastGood: Int): Int {
            if (lastGood in 0..MAX_TRIM_S) return lastGood
            return DEFAULT_TRIM_S
        }
    }
}

/** One FFmpeg session at a time, however many downloads run in parallel. */
private val CONVERT_LOCK = java.util.concurrent.locks.ReentrantLock()

object FormatWorker {
    /**
     * Cancel state for **per-item** stops.
     *
     * A job must stop when the shared "everything" flag is set (notification Cancel /
     * Pause all) **or** when its own queue id was cancelled. Cancelling one row used to set a
     * single global flag, which stopped every download running beside it — and each of those
     * then recorded "Cancelled" as a permanent failure.
     *
     * [cancelRequested] keeps the old call shape (`get()` / `set(false)`) so the existing
     * checks stay as they are; the job id comes from the worker thread that runs them.
     */
    private val cancelAll = AtomicBoolean(false)
    private val stopRegistry = JobStopRegistry()
    private val jobIdOfThread = ThreadLocal<String>()

    private val cancelRequested = object {
        fun get(): Boolean {
            if (cancelAll.get()) return true
            val id = jobIdOfThread.get() ?: return false
            return stopRegistry.isCancelled(id)
        }

        fun set(v: Boolean) {
            if (v) {
                cancelAll.set(true)
                return
            }
            cancelAll.set(false)
            jobIdOfThread.get()?.let { stopRegistry.clearCancel(it) }
        }
    }

    /** Active FFmpeg session only — never FFmpegKit.cancel() with no id. */
    private val activeFfmpegSessionId = AtomicLong(-1L)

    /** Queue item that owns the running FFmpeg session (per-item cancel must not kill it). */
    @Volatile
    private var activeFfmpegJobId: String? = null

    @Volatile
    private var activeWorkDir: File? = null

    /** Directory holding this source's partial download; kept between attempts. */
    fun partialDirFor(context: Context, url: String, localPath: String?): File {
        val key = when {
            url.isNotBlank() -> java.security.MessageDigest.getInstance("SHA-1")
                .digest(url.toByteArray())
                .joinToString("") { "%02x".format(it) }
            !localPath.isNullOrBlank() -> "local"
            else -> "unknown"
        }
        return File(File(context.cacheDir, "vaf"), key)
    }

    fun requestCancel() = stopEverything(deletePartials = true)

    /**
     * Stop the running item but KEEP its partial files and progress, so resuming continues
     * from where it left off. This is the whole difference from [requestCancel], which
     * deletes the work directory and loses the resume point.
     */
    fun requestPause() = stopEverything(deletePartials = false)

    /**
     * Stop **one** item: drop its partial download and leave every other queued/downloading
     * job untouched. An empty [id] falls back to the old stop-everything behaviour.
     */
    fun requestCancel(id: String, workDir: File? = null) {
        if (id.isEmpty()) {
            requestCancel()
            return
        }
        stopRegistry.cancel(id)
        cancelFfmpegFor(id)
        if (workDir != null) deletePartialLater(workDir)
    }

    /** Stop one item and keep its partial file, so it can resume. */
    fun requestPause(id: String) {
        if (id.isEmpty()) {
            requestPause()
            return
        }
        stopRegistry.cancel(id)
        cancelFfmpegFor(id)
    }

    private fun stopEverything(deletePartials: Boolean) {
        // Target only jobs that are actually running now. Never poison a shared flag
        // or the Python module: a later Resume/new job on the same thread would see
        // the stale cancel and exit immediately.
        val ids = stopRegistry.cancelAll()
        for (id in ids) cancelFfmpegFor(id)
        val sid = activeFfmpegSessionId.get()
        if (sid >= 0L && ids.isNotEmpty()) runCatching { FFmpegKit.cancel(sid) }
        // This item's partials are dead weight once cancelled — remove them,
        // but give the worker a moment to unwind first. Only this item's dir.
        if (deletePartials) activeWorkDir?.let { deletePartialLater(it) }
    }

    /** Cancel the FFmpeg session only when it belongs to [id] (the encoder is shared). */
    private fun cancelFfmpegFor(id: String) {
        val owner = activeFfmpegJobId ?: return
        if (owner.isEmpty() || owner != id) return
        val sid = activeFfmpegSessionId.get()
        if (sid >= 0L) runCatching { FFmpegKit.cancel(sid) }
    }

    private fun deletePartialLater(dir: File) {
        Thread {
            try {
                Thread.sleep(2500)
            } catch (_: InterruptedException) {
            }
            dir.deleteRecursively()
        }.start()
    }

    private fun cancelActiveFfmpegOnly() {
        val id = activeFfmpegSessionId.get()
        if (id < 0L) return
        try {
            FFmpegKit.cancel(id)
        } catch (_: Throwable) { }
    }

    fun isCancelled(): Boolean = cancelRequested.get()

    /** True when src lives in app storage (local picker copy) — never delete it. */
    private fun isPersistedSource(context: Context, src: File): Boolean {
        val dir = context.filesDir.absolutePath
        return src.absolutePath.startsWith(dir + File.separator)
    }

    /** Quick Share copies live under filesDir/shared and must not pile up. */
    fun isQuickShareTemp(context: Context, path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val shared = File(context.filesDir, "shared").absolutePath + File.separator
        return File(path).absolutePath.startsWith(shared)
    }

    /** Delete a Quick Share temp copy; returns true when it was ours and is gone. */
    fun cleanupQuickShareTemp(context: Context, path: String?): Boolean {
        if (!isQuickShareTemp(context, path)) return false
        return runCatching { File(path!!).delete() }.getOrDefault(false)
    }

    fun run(
        context: Context,
        url: String,
        opts: FormatOptions,
        status: (String) -> Unit,
        localPath: String? = null,
        id: String = "",
    ): FormatResult {
        // The job id lives on the worker thread, so every cancel check inside runInner
        // belongs to this item only. Released in `finally` so a reused thread cannot
        // inherit it.
        stopRegistry.start(id)
        jobIdOfThread.set(id)
        // Per-job diagnostics: parallel downloads must not mix their statuses or exceptions.
        JobDiag.bind(id)
        return try {
            runInner(context, url, opts, status, localPath, id)
        } finally {
            val stopped = stoppedFor(id)
            stopRegistry.finish(id)
            if (stopRegistry.activeIds().isEmpty()) cancelAll.set(false)
            // Quick Share content:// copies are temporary; drop them after success or failure.
            if (!stopped) cleanupQuickShareTemp(context, localPath)
            jobIdOfThread.remove()
            JobDiag.unbind()
        }
    }

    /** True when this item — or everything — was asked to stop. */
    private fun stoppedFor(id: String): Boolean =
        cancelAll.get() || stopRegistry.isCancelled(id)

    private fun runInner(
        context: Context,
        url: String,
        opts: FormatOptions,
        status: (String) -> Unit,
        localPath: String? = null,
        id: String = "",
    ): FormatResult {
        // 2.5.5: a starting job must never clear the shared cancel flag — with parallel
        // downloads that silently un-cancelled jobs the owner had just cancelled.
        JobDiag.beginJob(opts)
        OpenPageActivity.storeJobUrl(context, url)
        val emit: (String) -> Unit = { msg ->
            JobDiag.noteStatus(msg)
            status(msg)
        }
        try {
        } catch (_: Throwable) { }

        // One directory per source. A shared dir used to be wiped on every
        // job start, which threw away the .part file and forced a restart from
        // zero. Partials now survive; they are only dropped when the user
        // cancels that specific item.
        val work = partialDirFor(context, url, localPath)
        work.mkdirs()
        activeWorkDir = work

        return try {
            if (cancelRequested.get()) return FormatResult(false, "Cancelled")

            // Source: 1) explicit local file (SAF/gallery), 2) fresh download.
            val src: File
            val title: String
            var width: Int
            var height: Int
            var duration: Double
            /** Size the site advertised, so a short transfer can be detected later. */
            var expectedBytes = 0L

            val picked = if (!localPath.isNullOrBlank()) File(localPath) else null
            if (picked == null || !picked.exists()) {
                // An X post's status tag is known from the link, so a duplicate can be refused
                // BEFORE downloading it. The log showed the same 425 MB video downloaded three
                // times and thrown away each time because the save stage rejected it.
                val earlyTag = MediaIdentity.statusTag(MediaIdentity.twitterStatusId(url))
                val earlyPattern = MediaIdentity.tagLikePattern(earlyTag)
                if (earlyPattern != null) {
                    findSavedLike(context, earlyPattern)?.let { existing ->
                        emit("Already in library — skipped")
                        JobDiag.finishJob()
                        return FormatResult(true, "Already in library — skipped", existing)
                    }
                }
            }
            if (picked != null && picked.exists()) {
                src = picked
                title = picked.nameWithoutExtension
                if (title.isNotBlank()) emit("TITLE:$title")
                emit("Using local file…")
                val probe = probeVideo(picked)
                width = probe.first; height = probe.second; duration = probe.third
            } else if (picked != null) {
                return FormatResult(false, "Local file missing")
            } else {
                emit("Downloading...")
                val py = Python.getInstance()
                val cookies = XCookies.file(context)
                val cookiePath = if (cookies.isFile && cookies.length() > 0) cookies.absolutePath else ""
                // Per-job stop check handed to Python: cancelling this row must not abort the
                // other downloads. Same Java-object-with-invoke() bridge the progress callback
                // already uses.
                val cancelToken: () -> Boolean = { stoppedFor(id) }
                // Per-job progress sink. The old design polled a module-global status string,
                // so with parallel downloads one job's percentages were shown on another
                // (device log: 22 %, 85 %, 23 %, 24 % inside a single job). The callback is
                // handed to Python, which calls it on this job's own thread.
                val progressCb: (String) -> Unit = { msg -> emit(msg) }
                val dlModule = py.getModule("dl")
                var usedPath = "native"
                val result = try {
                    val native = runCatching {
                        val subs = SubtitlePrefs.resolve(context)
                        dlModule.callAttr(
                            "download", url, opts.dlQuality, work.absolutePath,
                            "source", cookiePath, opts.exportEnabled,
                            progressCb, null, null, null, false, cancelToken,
                            opts.audioOnly, subs.mode, subs.language,
                        ).toString()
                    }
                    native.getOrElse { first ->
                        if (!isUnsupportedUrl(first)) throw first

                        emit("Site not supported — trying page fallback…")
                        // Step 1: let yt-dlp's generic extractor try the page.
                        usedPath = "generic"
                        val generic = runCatching {
                            dlModule.callAttr(
                                "download", url, opts.dlQuality, work.absolutePath,
                                "source", cookiePath, opts.exportEnabled,
                                progressCb, null, null, null, true, cancelToken,
                            ).toString()
                        }
                        generic.getOrElse { second ->
                            if (!isUnsupportedUrl(second)) throw second

                            // Step 2a: STATIC HTML first. The interesting
                            // markup is in the page source (lazyloaded iframe
                            // + base64 ?q= player param), and a WebView adds
                            // timing/ROM variables we cannot control.
                            val page = StaticPageFetcher.fetch(context, url)
                            JobDiag.noteStatus(
                                "static: HTTP ${page.status} len=${page.length} " +
                                    "title=" + LogPrivacy.title(
                                        page.title,
                                        LogPrivacy.includeTitles(context),
                                    ) + " " +
                                    "blocked=${page.blocked ?: "-"} " +
                                    "final=${page.finalUrl.take(90)} " +
                                    "err=${page.error ?: "-"}",
                            )
                            val parsed = MediaUrlParser.parse(page.html)
                            JobDiag.noteStatus(
                                "decoded q: " + (parsed.decodedPayloads.firstOrNull()?.take(300) ?: "(none)"),
                            )
                            JobDiag.noteStatus("frames: " + parsed.frames.take(6).joinToString(" | "))

                            val candidates = parsed.media.toMutableList()
                            // One level deep: player-x.php / embed iframes.
                            for (frame in parsed.frames.take(3)) {
                                val sub = StaticPageFetcher.fetchRaw(
                                    context, frame, referer = page.finalUrl, depth = 1,
                                )
                                val subParsed = MediaUrlParser.parse(sub.html)
                                candidates.addAll(subParsed.media)
                                JobDiag.noteStatus(
                                    "frame: HTTP ${sub.status} len=${sub.length} " +
                                        "media=${subParsed.media.size} err=${sub.error ?: "-"}",
                                )
                            }

                            var refererForDl = page.finalUrl
                            // Field bug: the fallback grabbed a 5 MB CDN ad instead of the
                            // video. Rank candidates first (skip clips, prefer the page's own
                            // host, then the largest) and only then fall back to pickBest().
                            val pageHost = runCatching { java.net.URI(page.finalUrl).host.orEmpty() }
                                .getOrDefault("")
                            val pickable = candidates.distinct().take(8).map { c ->
                                CandidatePicker.Candidate(
                                    url = c,
                                    sameHostAsPage = pageHost.isNotEmpty() && runCatching {
                                        java.net.URI(c).host.orEmpty().endsWith(pageHost)
                                    }.getOrDefault(false),
                                )
                            }
                            // 2.5.2: tiny clips from a foreign CDN mean the real video lives behind
                            // an embedded player the static sniffer cannot see. Do NOT download the
                            // clip — skip the static candidate and let the WebView sniffer look for
                            // the real media, which is what the owner is watching in the browser.
                            val tinyForeign = CandidatePicker.onlyTinyForeign(pickable)
                            if (tinyForeign) {
                                emit("Only small clips here — scanning the page properly…")
                                JobDiag.noteStatus("fallback: tiny foreign clips, skipping static candidate")
                            }
                            val ranked = if (tinyForeign) null else CandidatePicker.choose(pickable)?.url
                            var found = (ranked ?: if (tinyForeign) null else MediaUrlParser.pickBest(candidates))?.let { mediaUrl ->
                                SniffedMedia(mediaUrl, page.title, page.finalUrl, PageSniffer.DESKTOP_UA)
                            }
                            if (found != null) usedPath = "static"

                            // Step 2b: only now bother with the WebView.
                            if (found == null) {
                                emit("Searching page for video…")
                                val sniff = PageSniffer.sniff(context, url) { msg -> emit(msg) }
                                found = sniff.media
                                if (found != null) {
                                    refererForDl = found.referer
                                    usedPath = "sniffer"
                                } else {
                                    JobDiag.noteStatus(
                                        "sniff: no media. candidates=" +
                                            sniff.candidates.take(15).joinToString(" | "),
                                    )
                                    JobDiag.noteStatus(
                                        "sniff frames=" + sniff.frames.take(10).joinToString(" | "),
                                    )
                                    // Last resort: let yt-dlp try the embeds.
                                    var frameResult: String? = null
                                    for (frame in (sniff.frames + parsed.frames).distinct().take(4)) {
                                        val r = runCatching {
                                            dlModule.callAttr(
                                                "download", frame, opts.dlQuality, work.absolutePath,
                                                "source", cookiePath, opts.exportEnabled,
                                                progressCb, url, PageSniffer.DESKTOP_UA, null, false,
                                                cancelToken,
                                            ).toString()
                                        }
                                        if (r.isSuccess) {
                                            frameResult = r.getOrNull()
                                            usedPath = "iframe"
                                            break
                                        }
                                    }
                                    if (frameResult == null) throw NoMediaOnPageException()
                                    return@getOrElse frameResult
                                }
                            }

                            emit("Found video on page — downloading…")
                            JobDiag.noteStatus(
                                "fallback: path=$usedPath host=" +
                                    runCatching { android.net.Uri.parse(found.url).host }.getOrNull(),
                            )
                            val resolved = found ?: throw NoMediaOnPageException()
                            if (resolved.title.isNotBlank()) {
                                emit("TITLE:${resolved.title.replace('\n', ' ').replace('\r', ' ')}")
                            }
                            dlModule.callAttr(
                                "download", resolved.url, opts.dlQuality, work.absolutePath,
                                "source", cookiePath, opts.exportEnabled,
                                progressCb, refererForDl, resolved.userAgent, resolved.title, false,
                                cancelToken,
                            ).toString()
                        }
                    }
                } finally {
                    // Statuses are delivered by progressCb (per job) — nothing to drain here.
                }
                JobDiag.noteStatus("fallback path: $usedPath")
                if (cancelRequested.get()) return FormatResult(false, "Cancelled")
                var info = JSONObject(result)
                if (info.optBoolean("stale_cookies", false)) {
                    // The cookie file was present but X rejected it, so this job ran as a guest.
                    // Move the dead file aside (never delete it) and say so, instead of letting
                    // it break every future download.
                    if (XCookies.quarantine(context)) {
                        emit("X login expired — cleared. Sign in again in Settings.")
                    }
                }
                var dl = File(info.getString("path"))
                if (info.optBoolean("merge_required", false)) {
                    val vpart = File(info.getString("video_path"))
                    val apart = File(info.getString("audio_path"))
                    if (!vpart.exists() || !apart.exists()) {
                        return FormatResult(false, "Couldn't combine video and audio — no file saved.")
                    }
                    emit("Combining video + audio…")
                    val merged = muxSplit(vpart, apart, work) { emit(it) }
                    if (merged != null) {
                        vpart.delete()
                        apart.delete()
                        dl = merged
                        val mp = probeStreams(merged)
                        info.put("width", mp.width)
                        info.put("height", mp.height)
                        info.put("duration", mp.duration)
                        info.put("expected", merged.length())
                        emit("Merged video + audio")
                    } else {
                        // Merge failed: never expose raw "ffmpeg is not installed".
                        // Try the best pre-merged single-file version instead.
                        vpart.delete()
                        apart.delete()
                        if (cancelRequested.get()) return FormatResult(false, "Cancelled")
                        emit("Couldn't combine streams — trying a single-file version…")
                        val fb = runCatching {
                            dlModule.callAttr(
                                "download_single", url, opts.dlQuality, work.absolutePath,
                                "fallback", cookiePath, opts.exportEnabled,
                                progressCb, null, PageSniffer.DESKTOP_UA, null, false,
                                cancelToken,
                            ).toString()
                        }.getOrNull()
                        if (fb == null) {
                            JobDiag.noteStatus("merge failed and single-file fallback failed")
                            return FormatResult(
                                false,
                                "Couldn't combine video and audio — no single-file version available.",
                            )
                        }
                        info = JSONObject(fb)
                        dl = File(info.getString("path"))
                        emit("Downloaded single-file version")
                    }
                }
                // Subtitles are downloaded alongside the video fragment; embed them with
                // bundled FFmpegKit after the mux so the split path is not silently subtitle-free.
                val subArr: JSONArray? = info.optJSONArray("subtitle_paths")
                val subtitleFiles = ArrayList<File>()
                if (!opts.audioOnly && subArr != null) {
                    for (i in 0 until subArr.length()) {
                        val p = subArr.optString(i, "")
                        if (p.isNotBlank()) {
                            val f = File(p)
                            if (f.exists() && f.length() > 0) subtitleFiles.add(f)
                        }
                    }
                }
                if (subtitleFiles.isNotEmpty()) {
                    emit("Embedding subtitles…")
                    val withSubs = runCatching {
                        embedSubtitles(dl, subtitleFiles, work) { emit(it) }
                    }.getOrNull()
                    if (withSubs != null) {
                        if (dl.absolutePath != withSubs.absolutePath) dl.delete()
                        dl = withSubs
                        val sp = probeStreams(dl)
                        if (sp.duration > 0.0) info.put("duration", sp.duration)
                        info.put("expected", dl.length())
                        emit("Subtitles embedded")
                    } else {
                        JobDiag.noteStatus("subtitle embed failed (${subtitleFiles.size} file(s))")
                        emit("Couldn't embed subtitles — saved video without them")
                    }
                    subtitleFiles.forEach { runCatching { it.delete() } }
                }
                if (!dl.exists()) return FormatResult(false, "Download produced no file")
                src = dl
                title = info.optString("title", "")
                width = info.getInt("width")
                height = info.getInt("height")
                duration = info.optDouble("duration", 0.0)
                expectedBytes = info.optLong("expected", 0L)
                emit("Downloaded: ${src.length() / 1024 / 1024} MB")
                // Integrity gate: a transfer that ended early must never reach MediaStore as
                // "Saved". Cut the network mid-download and yt-dlp *usually* errors — but the
                // direct-download fallback can end cleanly on a short body, and the save path
                // used to trust the path blindly.
                run {
                    val probed = if (width > 0 || height > 0 || duration > 0.0) {
                        Triple(width, height, duration)
                    } else {
                        probeVideo(src)
                    }
                    val why = DownloadIntegrity.rejection(
                        src.name, src.length(), expectedBytes,
                        probed.first, probed.second, probed.third,
                    ) ?: return@run
                    JobDiag.noteStatus("integrity: $why (${src.length()} bytes)")
                    val msg = DownloadIntegrity.failureMessage(why)
                    emit(msg)
                    JobDiag.finishJob()
                    return FormatResult(false, msg)
                }
            }

            // ---- duplicate guard -------------------------------------------------------
            // The same video must never be stored twice. Owners paste the same X post with a
            // `?s=09` tail, and the fallback path returns bare tweet text where the native path
            // returned "<account>_-_<text>-[<id>]", so an exact name match alone is not enough:
            // match on the tweet's status tag first, then on the exact file name.
            JobDiag.noteUrl(url)
            val nameTitle = titleWithTweetId(url, title)

            fun fileNameFor(ext: String): String = fileName(opts, ext, nameTitle, url, context, height)

            val originalAspect = opts.aspect.equals("original", ignoreCase = true)
            // Export off, or Original + trim off: never re-encode.
            if (!opts.exportEnabled || (originalAspect && !opts.trimEnabled)) {
                if (cancelRequested.get()) return FormatResult(false, "Cancelled")
                val ext = src.extension.ifEmpty { "mp4" }
                val name = fileNameFor(ext)
                val srcHash = FileDigest.sha256(src)
                savedDuplicate(context, name, url, srcHash)?.let { existing ->
                    if (!isPersistedSource(context, src)) src.delete()
                    emit("Already in library — skipped")
                    JobDiag.finishJob()
                    return FormatResult(true, "Already in library — skipped", existing)
                }
                val uri = saveToDownloads(context, src, name, mimeForExt(ext))
                SavedHashIndex.remember(context, srcHash, mediaIdOf(uri))
                SavedLinkIndex.remember(context, url)
                if (!isPersistedSource(context, src)) src.delete()
                if (uri == null) return FormatResult(false, "Could not save to Downloads")
                emit("Saved")
                JobDiag.finishJob()
                return FormatResult(true, "Saved", uri)
            }

            if (width <= 0 || height <= 0) { width = 1280; height = 720 }
            if (duration <= 0) duration = probeDuration(src)
            var tStart = if (opts.trimEnabled) FormatOptions.clampTrimSeconds(opts.trimStart) else 0
            val tEnd = if (opts.trimEnabled) FormatOptions.clampTrimSeconds(opts.trimEnd) else 0
            val known = duration > 0
            JobDiag.noteDuration(known, duration)
            val keep = if (known) duration - tStart - tEnd else Double.NaN
            val vf = if (originalAspect) null else buildFilter(width, height, opts.aspect)

            if (cancelRequested.get()) return FormatResult(false, "Cancelled")
            val out = File(work, "out.mp4")
            val remux = File(work, "remux.mp4")
            val expectedMs = when {
                opts.trimEnabled && known && keep > 1.0 -> keep * 1000.0
                duration > 0 -> duration * 1000.0
                else -> 0.0
            }

            var encodeSrc = src
            // True when the mpeg4 last-resort encoder produced the output.
            // The saved file then plays on the phone but is not X-uploadable.
            var usedMpeg4 = false
            fun remuxSource(): Boolean {
                if (cancelRequested.get()) return false
                if (remux.exists()) remux.delete()
                emit("Remuxing...")
                val copyRemux = arrayOf(
                    "-y", "-v", "error", "-i", src.absolutePath,
                    "-c", "copy", "-movflags", "+faststart", remux.absolutePath,
                )
                var rs = executeConvert(copyRemux, 0.0, emit, "Remuxing")
                JobDiag.noteFfmpeg(rs.returnCode?.toString() ?: "null", rs.output)
                if (!ReturnCode.isSuccess(rs.returnCode) || !remux.exists() || remux.length() <= 0L) {
                    if (remux.exists()) remux.delete()
                    if (cancelRequested.get()) return false
                    val aacRemux = arrayOf(
                        "-y", "-v", "error", "-i", src.absolutePath,
                        "-c:v", "copy", "-c:a", "aac", "-b:a", "128k",
                        "-movflags", "+faststart", remux.absolutePath,
                    )
                    rs = executeConvert(aacRemux, 0.0, emit, "Remuxing")
                    JobDiag.noteFfmpeg(rs.returnCode?.toString() ?: "null", rs.output)
                }
                if (!ReturnCode.isSuccess(rs.returnCode) || !remux.exists() || remux.length() <= 0L) {
                    if (remux.exists()) remux.delete()
                    return false
                }
                encodeSrc = remux
                return true
            }

            var session: com.arthenica.ffmpegkit.FFmpegSession? = null
            if (originalAspect && opts.trimEnabled) {
                emit("Trimming (copy)...")
                val copyArgs = buildFfmpegArgs(src, out, null, opts, tStart, tEnd, known, keep, copy = true, srcHeight = height)
                session = executeConvert(copyArgs, expectedMs, emit, "Trimming")
                JobDiag.noteFfmpeg(session.returnCode?.toString() ?: "null", session.output)
            }

            if (session == null || !ReturnCode.isSuccess(session.returnCode)) {
                if (out.exists()) out.delete()
                if (cancelRequested.get()) return FormatResult(false, "Cancelled")
                if (!isCleanMp4(src)) remuxSource()
                if (cancelRequested.get()) return FormatResult(false, "Cancelled")

                // One encode attempt; returns null on any failure. Critically, an
                // rc:0 with an empty/header-only output (< 1024 bytes, e.g. the
                // 261-byte HEVC hwaccel file) is treated as FAILURE, never success.
                fun tryEncode(
                    input: File,
                    useHwaccel: Boolean,
                    vfOverride: String?,
                ): com.arthenica.ffmpegkit.FFmpegSession? {
                    if (cancelRequested.get()) return null
                    if (out.exists()) out.delete()
                    emit("Converting (fast)...")
                    val filter = vfOverride ?: vf
                    val args = buildFfmpegArgs(
                        input, out, filter, opts, tStart, tEnd, known, keep,
                        "h264_mediacodec", srcHeight = height, noHwaccel = !useHwaccel,
                    )
                    val s = executeConvert(args, expectedMs, emit, "Converting (fast)")
                    JobDiag.noteFfmpeg(s.returnCode?.toString() ?: "null", s.output)
                    if (cancelRequested.get()) return null
                    val produced = out.exists() && out.length() >= 1024
                    if (!ReturnCode.isSuccess(s.returnCode) || !produced) {
                        JobDiag.noteFfmpeg(
                            "encode-failed",
                            "rc=${s.returnCode?.value ?: "?"} bytes=${if (out.exists()) out.length() else 0} hwaccel=$useHwaccel",
                        )
                        if (out.exists()) out.delete()
                        return null
                    }
                    return s
                }

                // Attempt 1: hardware decode (mediacodec) + h264_mediacodec encode.
                session = tryEncode(encodeSrc, true, null)
                // Original invalid-data remedy: remux the source (e.g. webm→mp4) and retry.
                if (session == null && encodeSrc === src) {
                    if (remuxSource()) {
                        if (cancelRequested.get()) return FormatResult(false, "Cancelled")
                        session = tryEncode(encodeSrc, true, null)
                    }
                }
                // Attempt 2: software decode (no hwaccel) + h264_mediacodec encode.
                // Some HEVC sources fail to produce frames under mediacodec hwaccel
                // on certain devices; ffmpeg's software decoder still handles them.
                if (session == null && !cancelRequested.get()) {
                    session = tryEncode(encodeSrc, false, null)
                }
                // Attempt 3: software decode + force pixel conversion via -vf format=yuv420p
                // appended to the chain, in case the crop/pad filter output format
                // does not match what h264_mediacodec accepts.
                if (session == null && !cancelRequested.get()) {
                    val vfWithFormat = if (vf.isNullOrBlank()) "format=yuv420p" else "$vf,format=yuv420p"
                    session = tryEncode(encodeSrc, false, vfWithFormat)
                }
                // Attempt 4 (final): mpeg4 software encoder — last-resort fallback for
                // sources the h264_mediacodec path cannot decode (e.g. rc 69 invalid
                // data, empty output). Software decode + mpeg4 encode handles whatever
                // the software decoder can read. Output plays on the phone but is NOT
                // X-uploadable (X rejects MPEG-4 Part 2).
                if (session == null && !cancelRequested.get()) {
                    if (out.exists()) out.delete()
                    emit("Converting (fallback)...")
                    val fbArgs = buildFfmpegArgs(
                        encodeSrc, out, vf, opts, tStart, tEnd, known, keep,
                        "mpeg4", srcHeight = height, noHwaccel = true,
                    )
                    session = executeConvert(fbArgs, expectedMs, emit, "Converting (fallback)")
                    JobDiag.noteFfmpeg(session.returnCode?.toString() ?: "null", session.output)
                    if (cancelRequested.get()) return FormatResult(false, "Cancelled")
                    val produced = out.exists() && out.length() >= 1024
                    if (!ReturnCode.isSuccess(session.returnCode) || !produced) {
                        JobDiag.noteFfmpeg(
                            "encode-failed",
                            "rc=${session.returnCode?.value ?: "?"} bytes=${if (out.exists()) out.length() else 0} mpeg4-fallback",
                        )
                        if (out.exists()) out.delete()
                        session = null
                    } else {
                        usedMpeg4 = true
                    }
                }
            }
            if (cancelRequested.get()) return FormatResult(false, "Cancelled")
            fun keepDownloaded(reason: String): FormatResult {
                if (out.exists()) out.delete()
                if (remux.exists()) remux.delete()
                // Saving a truncated source because the convert failed just moves the problem
                // into the Library.
                run {
                    val probed = probeVideo(src)
                    val why = DownloadIntegrity.rejection(
                        src.name, src.length(), expectedBytes,
                        probed.first, probed.second, probed.third,
                    ) ?: return@run
                    JobDiag.noteStatus("integrity(keep): $why")
                    val msg = DownloadIntegrity.failureMessage(why)
                    emit(msg)
                    JobDiag.finishJob()
                    return FormatResult(false, msg)
                }
                val ext = src.extension.ifEmpty { "mp4" }
                val name = fileNameFor(ext)
                val srcHash = FileDigest.sha256(src)
                savedDuplicate(context, name, url, srcHash)?.let { existing ->
                    if (!isPersistedSource(context, src)) src.delete()
                    JobDiag.finishJob()
                    emit("Already in library — skipped")
                    return FormatResult(true, "Already in library — skipped", existing)
                }
                val uri = saveToDownloads(context, src, name, mimeForExt(ext))
                SavedHashIndex.remember(context, srcHash, mediaIdOf(uri))
                val msg = if (uri != null) {
                    if (!isPersistedSource(context, src)) src.delete()
                    "Convert failed. Kept original in Downloads. $reason"
                } else {
                    "Convert failed. Original download kept. $reason"
                }
                emit(msg)
                JobDiag.finishJob()
                return FormatResult(false, msg, uri)
            }
            if (session == null) {
                return keepDownloaded("Could not decode this video on this phone (even the mpeg4 fallback). Try a 1080p H.264 source instead of a 4K/HEVC one.")
            }
            val done = session ?: return keepDownloaded("FFmpeg produced no output")
            if (!ReturnCode.isSuccess(done.returnCode)) {
                val tail = (done.output ?: "").takeLast(400)
                return keepDownloaded(mapError("FFmpeg error: $tail"))
            }
            if (!out.exists()) return keepDownloaded("FFmpeg produced no output")

            emit("Saving to phone...")
            val name = fileNameFor("mp4")
            val outHash = FileDigest.sha256(out)
            savedDuplicate(context, name, url, outHash)?.let { existing ->
                if (!isPersistedSource(context, src)) src.delete()
                out.delete()
                if (remux.exists()) remux.delete()
                emit("Already in library — skipped")
                JobDiag.finishJob()
                return FormatResult(true, "Already in library — skipped", existing)
            }
            val uri = saveToDownloads(context, out, name)
            SavedHashIndex.remember(context, outHash, mediaIdOf(uri))
            SavedLinkIndex.remember(context, url)
            if (uri == null) return FormatResult(false, "Could not save to Downloads")
            if (!isPersistedSource(context, src)) src.delete()
            out.delete(); if (remux.exists()) remux.delete()
            JobDiag.finishJob()
            if (usedMpeg4) {
                val msg = "Saved (mpeg4 — plays on phone, not X-uploadable)"
                emit(msg)
                FormatResult(true, msg, uri)
            } else {
                FormatResult(true, "Saved", uri)
            }
        } catch (e: Throwable) {
            JobDiag.noteException(e.message ?: e.toString())
            JobDiag.finishJob()
            if (cancelRequested.get() || isCancelMessage(e.message)) {
                FormatResult(false, "Cancelled")
            } else {
                // Non-fatal: the worker survived, but the job failed — keep a record.
                // Normal cancellations are not errors and must not be logged as such.
                CrashLog.writeNonFatal(context, "download", e)
                FormatResult(false, mapError(e.message ?: e.toString(), url))
            }
        }
    }

    /** MediaStore id from a freshly inserted row, or -1. */
    private fun mediaIdOf(uri: Uri?): Long =
        uri?.lastPathSegment?.toLongOrNull() ?: -1L

    /** True when yt-dlp has no extractor for this site. */
    private fun isUnsupportedUrl(t: Throwable): Boolean {
        var cur: Throwable? = t
        var guard = 0
        while (cur != null && guard++ < 6) {
            val m = (cur.message ?: "").lowercase()
            if (m.contains("unsupported url") || m.contains("unsupported site") ||
                m.contains("no suitable extractor") || m.contains("no extractor")
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private class NoMediaOnPageException : Exception("No downloadable video found on this page")

    /**
     * Host of a shared link, lowercased; empty string when there isn't one.
     *
     * Only used to decide which advice to show — it never decides whether a download is allowed.
     */
    internal fun hostOf(url: String?): String {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val withScheme = if (raw.contains("://")) raw else "https://$raw"
        return runCatching { java.net.URI(withScheme).host?.lowercase().orEmpty() }.getOrDefault("")
    }

    /** x.com / twitter.com and their subdomains are the only hosts that need X cookies. */
    internal fun isXHost(host: String): Boolean =
        host == "x.com" || host == "twitter.com" ||
            host.endsWith(".x.com") || host.endsWith(".twitter.com")

    /** Any YouTube surface whose "sign in" is a bot check, not an X problem. */
    internal fun isYouTubeHost(host: String): Boolean =
        host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")

    /**
     * Turn a raw yt-dlp error into something the owner can act on.
     *
     * [url] matters for the X/Twitter cases: yt-dlp says "No video in this tweet" both for a
     * post that genuinely has no video **and** for a profile/timeline URL, which is by far the
     * commonest mistake when pasting links. Telling the user to open the post is only useful
     * advice when they actually pasted a profile.
     */
    fun mapError(raw: String, url: String? = null): String {
        val s = raw.lowercase()
        val looksLikePost = url?.contains("/status/", ignoreCase = true) == true
        if (s.contains("cancel")) return "Cancelled"
        if (s.contains("no downloadable video")) {
            return "No downloadable video found on this page"
        }
        if (s.contains("incomplete")) {
            return "Download incomplete — the connection dropped. Nothing was saved."
        }
        if (MergePolicy.isPermanentPackagingError(raw)) {
            return "Couldn't combine video and audio — no file saved. Try a single-file Source."
        }
        if (s.contains("video #1 is unavailable") || s.contains("is unavailable")) {
            return "That X video is unavailable — deleted, private, or region-limited."
        }
        if (s.contains("unable to download json metadata")) {
            return "Couldn't read that X post — X may be rate limiting. Check X login in Settings."
        }
        if (s.contains("no single-file version")) {
            return "Couldn't combine video and audio — no single-file version available."
        }
        if (s.contains("unsupported url") || s.contains("unsupported site")) {
            return ErrorText.human("unsupported site")
        }
        if (s.contains("404") || s.contains("not found")) {
            return "File gone (404)"
        }
        if (s.contains("requested format is not available") || s.contains("format is not available")) {
            return "That format is gone. Try 1080 or Open page."
        }
        // TLS before No network. Match ssl / certificate / hostname mismatch / CERTIFICATE_VERIFY_FAILED
        // explicitly — do not use loose "timeout" (that class stays No network).
        if (s.contains("certificate_verify_failed")
            || s.contains("hostname mismatch")
            || s.contains("ssl")
            || s.contains("certificate")
        ) {
            return "Site TLS bad. Open page."
        }
        if (s.contains("need x login")) {
            return "Need X login — Settings → Log in to X"
        }
        if (s.contains("x refused") || s.contains("rate limited")) {
            return "X refused this request — post may be private, deleted or rate limited"
        }
        if (s.contains("no video in this tweet") || s.contains("no video could be found in this tweet")) {
            return if (looksLikePost) {
                "No video in that post (or X login needed)"
            } else {
                "That's a profile link, not a post — open the post and share its link"
            }
        }
        if (s.contains("sign in") || s.contains("login") || s.contains("cookie")
            || s.contains("authentication") || s.contains("private video")
            || s.contains("confirm you’re not a bot") || s.contains("confirm you're not a bot")
        ) {
            // The host decides the advice. A YouTube bot check is not an X login problem, and
            // sending people to "Settings → Log in to X" for a youtu.be link was simply wrong.
            val host = hostOf(url)
            return when {
                isXHost(host) -> "Need X login"
                isYouTubeHost(host) ->
                    "YouTube is asking for a sign-in — the network looks automated. Try again later."
                else -> "Site needs sign-in."
            }
        }
        if (s.contains("unknown host") || s.contains("unable to resolve")
            || s.contains("network is unreachable") || s.contains("failed to connect")
            || s.contains("timeout") || s.contains("timed out")
            || s.contains("no address associated") || s.contains("enotconn")
            || s.contains("econnrefused") || s.contains("offline")
            || s.contains("no network after")) {
            return "No network"
        }
        val cleaned = raw.replace(Regex("(?i)cookie[^\\n]*"), "").trim()
        return cleaned.take(160).ifEmpty { "Download failed" }
    }

    private fun isCancelMessage(msg: String?): Boolean {
        val s = msg?.lowercase() ?: return false
        return s.contains("cancel")
    }

    /** Container already MP4/M4V — skip pre-encode remux unless decode fails. */
    private fun isCleanMp4(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext == "mp4" || ext == "m4v"
    }

    /** FFmpeg AVERROR_INVALIDDATA (69) or "Invalid data found when processing input". */
    private fun isInvalidData(session: com.arthenica.ffmpegkit.FFmpegSession): Boolean {
        val rc = session.returnCode?.value ?: 0
        val tail = session.output ?: ""
        return rc == 69 || tail.contains("Invalid data", ignoreCase = true)
    }

    /**
     * Thrown when a worker is asked to stop while blocked on the shared encoder.
     *
     * The message must contain "cancel" — [isCancelMessage] maps it to a user cancellation
     * rather than a failure, so the row is released instead of being parked as broken.
     */
    private class WorkerCancelled : RuntimeException("Cancelled")

    /** How long a cancelled FFmpeg session is waited on before the worker gives up on it. */
    private const val CANCEL_WAIT_LIMIT_MS = 5_000L

    /**
     * Percent = stats.time_ms / expectedMs. Unknown duration: elapsed wall time, no fake %.
     * Throttle ~2% or 500ms. Cancel uses FFmpegKit.cancel(sessionId) for this job only.
     */
    private fun executeConvert(
        args: Array<String>,
        expectedMs: Double,
        status: (String) -> Unit,
        label: String = "Converting",
    ): com.arthenica.ffmpegkit.FFmpegSession {
        // Downloads run in parallel, the converter does not: one FFmpeg session
        // at a time, whatever the queue is doing.
        //
        // The wait MUST be cancellable and bounded. An unbounded `lock()` here kept a
        // cancelled job's worker thread alive forever; the service then refused to stop
        // because a worker was still running, which is how the notification stayed stuck on
        // "Cancelling…" with an empty queue.
        var locked = CONVERT_LOCK.tryLock()
        if (!locked) {
            status("Waiting for converter…")
            while (!locked) {
                if (cancelRequested.get()) throw WorkerCancelled()
                locked = try {
                    CONVERT_LOCK.tryLock(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw WorkerCancelled()
                }
            }
        }
        try {
            if (cancelRequested.get()) throw WorkerCancelled()
            return executeConvertLocked(args, expectedMs, status, label)
        } finally {
            CONVERT_LOCK.unlock()
        }
    }

    private fun executeConvertLocked(
        args: Array<String>,
        expectedMs: Double,
        status: (String) -> Unit,
        label: String = "Converting",
    ): com.arthenica.ffmpegkit.FFmpegSession {
        val lastPct = AtomicInteger(-1)
        val lastUiMs = AtomicLong(0L)
        val convertStart = System.currentTimeMillis()
        val done = CountDownLatch(1)
        val session = FFmpegKit.executeWithArgumentsAsync(
            args,
            { _ -> done.countDown() },
            null,
            { stats: Statistics ->
                if (!cancelRequested.get()) {
                    val now = System.currentTimeMillis()
                    val timeMs = stats.time.toDouble()
                    if (expectedMs > 0) {
                        val pct = ((timeMs / expectedMs) * 100.0).toInt().coerceIn(0, 99)
                        if (pct >= lastPct.get() + 2 || now - lastUiMs.get() >= 500) {
                            lastPct.set(pct)
                            lastUiMs.set(now)
                            status("$label $pct%")
                        }
                    } else if (now - lastUiMs.get() >= 500) {
                        lastUiMs.set(now)
                        val elapsedSec = ((now - convertStart) / 1000L).toInt()
                        status("$label… ${elapsedSec}s")
                    }
                }
            },
        )
        activeFfmpegSessionId.set(session.sessionId)
        activeFfmpegJobId = jobIdOfThread.get()
        var cancelledWaitMs = 0L
        try {
            while (!done.await(200, TimeUnit.MILLISECONDS)) {
                if (cancelRequested.get()) {
                    cancelActiveFfmpegOnly()
                    cancelledWaitMs += 200
                    // A wedged session must not pin the worker thread forever — stop waiting
                    // and let the caller treat it as a failure.
                    if (cancelledWaitMs >= CANCEL_WAIT_LIMIT_MS) break
                }
            }
        } finally {
            if (activeFfmpegSessionId.compareAndSet(session.sessionId, -1L)) {
                activeFfmpegJobId = null
            }
        }
        return session
    }

    /** Probe downloaded file; 0 if unknown. Never invent a duration. */
    fun probeDuration(file: File): Double {
        return try {
            val info = FFprobeKit.getMediaInformation(file.absolutePath)?.mediaInformation
            val d = info?.duration?.toDoubleOrNull() ?: 0.0
            if (d > 0) d else 0.0
        } catch (_: Throwable) {
            0.0
        }
    }

    /** Video-stream dimensions + duration for local/re-used files (no yt-dlp info). */
    private fun probeVideo(file: File): Triple<Int, Int, Double> {
        return try {
            val mi = FFprobeKit.getMediaInformation(file.absolutePath)?.mediaInformation
                ?: return Triple(0, 0, 0.0)
            var w = 0; var h = 0
            val d = mi.duration?.toDoubleOrNull() ?: 0.0
            val streams = mi.streams ?: return Triple(0, 0, d)
            for (s in streams) {
                if (s.type.equals("video", true)) {
                    w = (s.width ?: 0).toInt()
                    h = (s.height ?: 0).toInt()
                    if (w > 0 && h > 0) break
                }
            }
            Triple(w, h, d)
        } catch (_: Throwable) {
            Triple(0, 0, 0.0)
        }
    }

    data class StreamProbe(
        val hasVideo: Boolean,
        val hasAudio: Boolean,
        val width: Int,
        val height: Int,
        val duration: Double,
    )

    /** Stream-level probe used to verify a merge really contains both tracks. */
    fun probeStreams(file: File): StreamProbe {
        return try {
            val mi = FFprobeKit.getMediaInformation(file.absolutePath)?.mediaInformation
                ?: return StreamProbe(false, false, 0, 0, 0.0)
            val d = mi.duration?.toDoubleOrNull() ?: 0.0
            var hasV = false
            var hasA = false
            var w = 0
            var h = 0
            val streams = mi.streams ?: return StreamProbe(false, false, 0, 0, d)
            for (s in streams) {
                if (s.type.equals("video", true)) {
                    hasV = true
                    if (w == 0 && h == 0) {
                        w = (s.width ?: 0).toInt()
                        h = (s.height ?: 0).toInt()
                    }
                } else if (s.type.equals("audio", true)) {
                    hasA = true
                }
            }
            StreamProbe(hasV, hasA, w, h, d)
        } catch (_: Throwable) {
            StreamProbe(false, false, 0, 0, 0.0)
        }
    }

    /**
     * Add downloaded subtitle tracks without touching the video/audio streams.
     * Returns null on failure so the caller can keep the subtitle-free video.
     */
    private fun embedSubtitles(
        video: File,
        subs: List<File>,
        outDir: File,
        status: (String) -> Unit,
    ): File? {
        val container = MergePolicy.containerFor(video.name, video.name)
        val out = File(outDir, "subtitled.$container")
        val session = executeConvert(
            MergePolicy.subtitleArgs(
                video.absolutePath,
                subs.map { it.absolutePath },
                out.absolutePath,
                container,
            ),
            0.0,
            status,
            "Embedding subtitles",
        )
        if (!ReturnCode.isSuccess(session.returnCode) || !out.exists()) return null
        val probe = probeStreams(out)
        if (!probe.hasVideo || !probe.hasAudio || probe.duration <= 0.0) return null
        return out
    }

    /**
     * Mux video-only + audio-only fragments using the bundled FFmpegKit JNI (never a shell).
     * Returns null when ffmpeg fails or the output lacks either stream/duration.
     */
    private fun muxSplit(
        video: File,
        audio: File,
        outDir: File,
        status: (String) -> Unit,
    ): File? {
        val container = MergePolicy.containerFor(video.name, audio.name)
        val out = File(outDir, "merged.$container")
        val session = executeConvert(
            MergePolicy.muxArgs(video.absolutePath, audio.absolutePath, out.absolutePath, container),
            0.0,
            status,
            "Merging",
        )
        if (!ReturnCode.isSuccess(session.returnCode) || !out.exists()) return null
        val probe = probeStreams(out)
        if (!probe.hasVideo || !probe.hasAudio || probe.duration <= 0.0) return null
        return out
    }

    /**
     * Trim off: encode entire input (no -ss, no -t).
     * Trim on: -ss start if > 0; -t only when duration is known and > start+end.
     * Unknown duration never gets -t (never -t 100).
     */
    fun buildFfmpegArgs(
        src: File,
        out: File,
        vf: String?,
        opts: FormatOptions,
        tStart: Int,
        tEnd: Int,
        knownDuration: Boolean,
        keep: Double,
        encoder: String = "h264_mediacodec",
        copy: Boolean = false,
        srcHeight: Int = 720,
        noHwaccel: Boolean = false,
    ): Array<String> {
        val args = ArrayList<String>()
        args.addAll(listOf("-y", "-v", "error"))
        if (opts.trimEnabled && tStart > 0) {
            args.addAll(listOf("-ss", tStart.toString()))
        }
        if (!copy && encoder == "h264_mediacodec" && !noHwaccel) {
            // HW decode for HEVC/H.265: mediacodec feeds h264_mediacodec encoder only.
            // yuv420p (not nv12): NV12 output is not universally playable and breaks crop filters.
            // Structural rule: hwaccel is h264_mediacodec-ONLY. The mpeg4 fallback never gets
            // -hwaccel mediacodec — hardware decode fails on HEVC streams (rc 69 invalid data),
            // so mpeg4 always runs pure software decode + software encode.
            args.addAll(listOf("-hwaccel", "mediacodec", "-hwaccel_output_format", "yuv420p"))
        }
        args.addAll(listOf("-i", src.absolutePath))
        if (opts.trimEnabled && knownDuration && keep > 1.0 && tEnd >= 0) {
            args.addAll(listOf("-t", keep.toString()))
        }
        if (copy) {
            args.addAll(listOf("-c", "copy", "-movflags", "+faststart", out.absolutePath))
            return args.toTypedArray()
        }
        if (!vf.isNullOrBlank()) {
            args.addAll(listOf("-vf", vf))
        }
        args.addAll(listOf("-c:v", encoder))
        if (encoder == "mpeg4") {
            // mpeg4 software encoder: quality-based, not bitrate-based.
            args.addAll(listOf("-q:v", "4"))
        } else {
            // h264_mediacodec: 16M below 1080p, 24M at >=1080p, bufsize 2x.
            // No libx264 (not in ffmpeg-kit-full 7.1.5).
            val bv = if (srcHeight >= 1080) "24M" else "16M"
            args.addAll(listOf("-b:v", bv, "-maxrate", bv, "-bufsize", if (srcHeight >= 1080) "48M" else "32M"))
        }
        // Keep source fps: never pass -r.
        args.addAll(
            listOf(
                "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", out.absolutePath,
            )
        )
        return args.toTypedArray()
    }

    /** Crop/pad only. Even width via -2:ih. No fps filter, no export-height scale. */
    fun buildFilter(win: Int, hin: Int, aspect: String): String {
        if (aspect == "original") return "scale=trunc(iw/2)*2:trunc(ih/2)*2"
        var mode = "crop"; var spec = aspect
        if (aspect.startsWith("crop:") || aspect.startsWith("pad:")) {
            mode = aspect.substringBefore(":")
            spec = aspect.substringAfter(":")
        }
        val ab = spec.split(":")
        val r = ab[0].toFloat() / ab[1].toFloat()
        val sr = win.toFloat() / hin.toFloat()
        val num = ab[0].trim()
        val den = ab[1].trim()
        // Fit: pad W/H from bitstream iw/ih (not yt-dlp metadata). max() so pad
        // is never smaller than the current frame; ceil to even. Do not pick a
        // Kotlin branch — swapped/rotated metadata vs file blew up pad:3:4 @ 720p
        // (e.g. pad=ih*3/4:ih → 540x720 on a 1280x720 frame).
        val padVf =
            "pad=ceil(max(iw\\,ih*$num/$den)/2)*2:ceil(max(ih\\,iw*$den/$num)/2)*2:(ow-iw)/2:(oh-ih)/2:black"
        return when {
            mode == "crop" && sr >= r -> "crop=ih*$r:ih:(iw-ih*$r)/2:0,scale=-2:ih"
            mode == "crop"          -> "crop=iw:iw/$r:0:(ih-iw/$r)/2,scale=-2:ih"
            else                    -> padVf
        }
    }

    fun qualityTag(opts: FormatOptions, actualHeight: Int = 0): String {
        // An audio job has no resolution to advertise.
        if (opts.audioOnly) return "audio"
        if (actualHeight > 0) return "${actualHeight}p"
        val q = opts.dlQuality.trim()
        if (q.equals("best", ignoreCase = true)) return "best"
        val digits = q.filter { it.isDigit() }
        return if (digits.isNotEmpty()) "${digits}p" else q.replace(" ", "")
    }

    fun aspectFileTag(opts: FormatOptions): String {
        val a = opts.aspect.trim()
        if (a.equals("original", ignoreCase = true)) return "Original"
        val mode = when {
            a.startsWith("crop:", ignoreCase = true) -> "Fill"
            a.startsWith("pad:", ignoreCase = true) -> "Fit"
            else -> ""
        }
        val spec = a.substringAfter(':').replace(":", "")
        return "$mode$spec"
    }

    fun shortTitle(raw: String?): String {
        val sb = StringBuilder()
        for (c in raw.orEmpty()) {
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9') {
                sb.append(c)
                if (sb.length >= 20) break
            }
        }
        return if (sb.isEmpty()) "video" else sb.toString()
    }

    /** OPT-VIDEODROID-006: build a sortable, identifiable base name. */
    fun fileNameBase(opts: FormatOptions, title: String?, url: String = "", actualHeight: Int = 0): String {
        val raw = title.orEmpty()
        val idMatch = Regex("\\[(\\d{10,25})\\]").find(raw)
        if (idMatch == null) {
            // 2.5.4: a page that hands us a real scene name keeps it. Only nameless downloads fall
            // back to <title>_<date>_<quality> (field report: "[FamilyTherapyXXX] Lola Cheeks –
            // Foot Freak" was saved as an unreadable date/quality string).
            PrettyName.clean(title)?.let { return it }
            // not a tweet-style name: unchanged behaviour, just sanitised
            val head = shortTitle(title)
            // "video" means the extractor gave us nothing usable (a direct MP4 resolved by the
            // page fallback has no title). Every such download used to be called
            // video_720p_Original.mp4, so the next one collided and was written again with a
            // timestamp suffix — a duplicate file under a different name. Tie it to the link.
            // Stage 5 naming: <title>_<date>_<quality>.<ext> — the aspect tag no longer pads
            // the name, and the day stamp keeps related downloads grouped when sorted.
            val dateTag = todayTag()
            val head2 = if (head == "video") "video_${MediaIdentity.shortTag(url)}" else head
            return "${head2}_${dateTag}_${qualityTag(opts, actualHeight)}"
        }
        val statusId = idMatch.groupValues[1]
        val head = raw.substring(0, idMatch.range.first).trim().trimEnd('-', '_', ' ')
        val parts = head.split("_-_", limit = 2)
        val account = shortTitle(parts.getOrNull(0)?.trim()?.trimStart('@'))
        val text = shortTitle(parts.getOrNull(1)?.trim())
        val date = tweetDate(statusId)
        val sid = statusId.takeLast(6)
        // Stage 5 ordering: title first, then the tweet date, then the quality. The short
        // status id stays in the name because that is what the duplicate gate anchors on.
        val ordered = listOf(account, text, date, sid, qualityTag(opts, actualHeight))
            .filter { it.isNotBlank() && it != "video" }
            .joinToString("_")
        return ordered
    }

    /**
     * `<base>.<ext>`, else `<base>_2.<ext>`, `<base>_3.<ext>` … then a timestamp past _99.
     * Pure and injectable so the collision rule can be tested without touching a filesystem.
     */
    fun numberedName(base: String, ext: String, exists: (String) -> Boolean): String {
        val plain = "$base.$ext"
        if (!exists(plain)) return plain
        for (i in 2..99) {
            val numbered = "${base}_$i.$ext"
            if (!exists(numbered)) return numbered
        }
        return "${base}_${System.currentTimeMillis()}.$ext"
    }

    /** yyyyMMdd, local time — the date component of a file name. */
    fun todayTag(): String {
        val fmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        return fmt.format(java.util.Date())
    }

    /** OPT-VIDEODROID-006: a Twitter status id is a snowflake — ms since 2010-11-04. */
    private fun tweetDate(statusId: String): String {
        return try {
            val ms = statusId.toLongOrNull()?.shr(22) ?: return ""
            val epoch = 1288834974657L + ms
            val fmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
            fmt.format(java.util.Date(epoch))
        } catch (e: Throwable) {
            ""
        }
    }

    fun fileName(
        opts: FormatOptions,
        ext: String,
        title: String? = null,
        url: String = "",
        context: Context? = null,
        actualHeight: Int = 0,
    ): String {
        // OPT-VIDEODROID-006: identifiable + sortable. Kept INSIDE the existing
        // function so no call site changes and nothing else is rewritten.
        // For X/Twitter the title is "<account>_-_<post text>-[<status id>]": pull it
        // apart so account, post date and a short stable id lead the name instead of
        // a single word. Non-tweet titles keep exactly the old behaviour.
        val base = fileNameBase(opts, title, url, actualHeight)
        // Stage 5b: same title + date + quality must never overwrite. The second copy is
        // _2, the third _3, and so on; the timestamp is only a last resort past _99.
        return numberedName(base, ext) { name -> downloadNameExists(context, name) }
    }

    /** Does [name] already exist in the configured (SAF tree) or default Downloads folder? */
    private fun downloadNameExists(context: Context?, name: String): Boolean {
        if (context != null) {
            val tree = DownloadRoot.savedTreeUri(context)
            if (tree != null) return treeHasFile(context, tree, name)
        }
        return File(DownloadRoot.defaultDir(), name).exists()
    }

    /** True when a child document with this display name already exists in the tree. */
    private fun treeHasFile(context: Context, treeUri: Uri, name: String): Boolean {
        val names = treeFileNames(context, treeUri)
        return names.any { it == name }
    }

    /** Display names of the files directly inside the granted SAF tree root. */
    private fun treeFileNames(context: Context, treeUri: Uri): List<String> {
        val out = ArrayList<String>()
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        runCatching {
            context.contentResolver.query(
                DownloadRoot.treeChildrenUri(treeUri),
                projection,
                null,
                null,
                null,
            )?.use { c ->
                val col = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (col >= 0) {
                    while (c.moveToNext()) {
                        c.getString(col)?.let { out.add(it) }
                    }
                }
            }
        }
        return out
    }

    /** Find a saved file inside the granted SAF tree, matching the old name/LIKE rules. */
    private fun findInTree(
        context: Context,
        treeUri: Uri,
        pattern: String,
        exactMatch: Boolean,
    ): Uri? {
        val names = treeFileNames(context, treeUri)
        val match: String? = if (exactMatch) {
            names.firstOrNull { it == pattern }
        } else {
            val needle = "_" + pattern.trim('%').trim('\\', '_') + "_"
            names.firstOrNull { it.contains(needle) }
        }
        val name = match ?: return null
        val resolver = context.contentResolver
        return runCatching {
            val parent = DownloadRoot.treeChildrenUri(treeUri)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            )
            resolver.query(parent, projection, null, null, null)?.use { c ->
                val idCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (c.moveToNext()) {
                    if (nameCol >= 0 && c.getString(nameCol) == name && idCol >= 0) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(
                            treeUri,
                            c.getString(idCol),
                        )
                    }
                }
                null
            }
        }.getOrNull()
    }

    /** Make the name carry the tweet id even when the fallback path returned only bare text. */
    private fun titleWithTweetId(url: String, title: String): String {
        val id = MediaIdentity.twitterStatusId(url) ?: return title
        if (title.contains("[$id]")) return title
        return title.ifBlank { "x" } + " [$id]"
    }

    /**
     * The copy of this media that is already in the library, or null.
     *
     * Nothing is overwritten or deleted here — a duplicate is simply not created.
     */
    private fun savedDuplicate(
        context: Context,
        name: String,
        url: String,
        fileHash: String? = null,
    ): Uri? {
        // Stage 5: same bytes under any name is still a duplicate. Checked before the name
        // and link gates because it is the strongest signal we have.
        SavedHashIndex.contains(context, fileHash)?.let { id ->
            if (id > 0) {
                return android.content.ContentUris.withAppendedId(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    id,
                )
            }
        }
        findSaved(context, name, exact = true)?.let { return it }
        val tag = MediaIdentity.statusTag(MediaIdentity.twitterStatusId(url)) ?: return null
        // Anchored on its own underscore-delimited segment. A bare LIKE '%<tag>%' matched any
        // file whose name happened to contain those six digits anywhere, so a brand-new
        // download was rejected as "Already in library — skipped" — the user's report was
        // "always crashes", and the log showed 425 MB downloaded and thrown away.
        return findSavedLike(context, MediaIdentity.tagLikePattern(tag) ?: return null)
    }

    /** Exact display-name lookup inside the app's own Downloads folder. */
    private fun findSaved(context: Context, name: String, exact: Boolean): Uri? {
        if (exact) return findSavedLike(context, name, exactMatch = true)
        return findSavedLike(context, name)
    }

    /**
     * @param pattern display name (exact) or a LIKE pattern; LIKE patterns use `\` to escape
     *                `_`, which would otherwise match any single character
     */
    private fun findSavedLike(
        context: Context,
        pattern: String,
        exactMatch: Boolean = false,
    ): Uri? {
        // A chosen SAF folder is the whole library root: look there, never in the default one.
        DownloadRoot.savedTreeUri(context)?.let { tree ->
            return findInTree(context, tree, pattern, exactMatch)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val op = if (exactMatch) "=" else "LIKE ? ESCAPE '\\'"
            // Quarantined copies live in the `duplicates` subfolder and must not count as
            // "already in library", or moving them aside would never free the name up.
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} $op" +
                " AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" +
                " AND ${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE ?"
            val args = arrayOf(pattern, "%VideoDroid%", "%duplicates%")
            runCatching {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    selection,
                    args,
                    null,
                )?.use { c ->
                    if (c.moveToFirst()) {
                        return ContentUris.withAppendedId(collection, c.getLong(0))
                    }
                }
            }
            return null
        }
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "VideoDroid",
        )
        if (exactMatch) {
            val f = File(dir, pattern)
            return if (f.isFile && f.length() > 0) Uri.fromFile(f) else null
        }
        val needle = "_" + pattern.trim('%').trim('\\', '_') + "_"
        val hit = dir.listFiles()?.firstOrNull { it.name.contains(needle) }
        return if (hit != null && hit.isFile && hit.length() > 0) Uri.fromFile(hit) else null
    }

    fun saveToDownloads(context: Context, file: File, name: String, mime: String = "video/mp4"): Uri? {
        DownloadRoot.savedTreeUri(context)?.let { tree ->
            saveToTree(context, tree, file, name, mime)?.let { return it }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/VideoDroid")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (e: Throwable) {
                resolver.delete(uri, null, null)
                return null
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "VideoDroid")
            if (!dir.exists()) dir.mkdirs()
            val dest = File(dir, name)
            file.inputStream().use { ins -> dest.outputStream().use { it.copyFrom(ins) } }
            return Uri.fromFile(dest)
        }
    }

    /** Write [file] as [name] directly inside the granted SAF tree folder. */
    private fun saveToTree(
        context: Context,
        treeUri: Uri,
        file: File,
        name: String,
        mime: String,
    ): Uri? {
        val resolver = context.contentResolver
        return try {
            val uri = DocumentsContract.createDocument(
                resolver,
                DownloadRoot.treeDocumentUri(treeUri),
                mime,
                name,
            ) ?: return null
            var ok = false
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
                ok = true
            }
            if (!ok) {
                runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                return null
            }
            uri
        } catch (_: Throwable) {
            null
        }
    }

    private fun mimeForExt(ext: String): String = when (ext.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "m4a" -> "audio/mp4"
        "opus", "ogg", "oga" -> "audio/ogg"
        "mp3" -> "audio/mpeg"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "ts", "mts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        else -> "application/octet-stream"
    }

    private fun java.io.OutputStream.copyFrom(input: java.io.InputStream) {
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf); if (n < 0) break; write(buf, 0, n)
        }
    }
}
