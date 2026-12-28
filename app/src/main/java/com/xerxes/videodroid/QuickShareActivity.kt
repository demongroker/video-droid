package com.xerxes.videodroid

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.xerxes.videodroid.ui.JobSettings
import java.io.File

/**
 * One-tap share target: takes a link from the share sheet, queues it with the settings the user
 * last chose in the app, and gets out of the way.
 *
 * The share sheet shows this as "VideoDroid" and MainActivity's alias as
 * "VideoDroid (choose options)" — the same link, two intents: fire and forget, or open the screen and
 * decide there. Translucent, no layout, no recents entry, its own task: the user never sees a window
 * flash between the share sheet and the toast.
 */
class QuickShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent?.action
        val data = intent?.data
        if (action == Intent.ACTION_VIEW && data != null) {
            when (ShareLink.scheme(data.toString())) {
                "content" -> {
                    copyContentAndStart(data)
                    return
                }
                "http", "https" -> {
                    startLink(ShareLink.firstLink(data.toString()))
                    return
                }
                else -> {
                    // file:// and unknown schemes are not exposed or accepted.
                    toast("No link found")
                    finish()
                    return
                }
            }
        }
        val raw = intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: intent?.getStringExtra(Intent.EXTRA_TEXT)
        startLink(ShareLink.firstLink(raw))
    }

    private fun startLink(url: String?) {
        if (url.isNullOrBlank()) {
            toast("No link found")
            finish()
            return
        }
        DownloadService.start(this, url, savedDefaults().toFormatOptions())
        toast("Sending to VideoDroid…")
        finish()
    }

    /**
     * ACTION_VIEW content://: copy the granted bytes into app storage and run the normal
     * local-file pipeline. finish() is called on the UI thread after the copy.
     */
    private fun copyContentAndStart(uri: Uri) {
        Thread {
            var copied: File? = null
            try {
                val mime = contentResolver.getType(uri).orEmpty().lowercase()
                val ext = when {
                    mime.contains("webm") -> "webm"
                    mime.contains("quicktime") -> "mov"
                    mime.contains("x-matroska") -> "mkv"
                    mime.startsWith("audio/") -> "m4a"
                    else -> "mp4"
                }
                val dir = File(filesDir, "shared").apply { mkdirs() }
                val out = File(dir, "shared_${System.currentTimeMillis()}.$ext")
                contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("no stream")
                if (out.length() <= 0L) throw IllegalStateException("empty shared file")
                copied = out
                runOnUiThread {
                    DownloadService.start(
                        this@QuickShareActivity, uri.toString(), savedDefaults().toFormatOptions(),
                        localPath = out.absolutePath,
                    )
                    toast("Sending to VideoDroid…")
                    finish()
                }
            } catch (_: Throwable) {
                copied?.delete()
                runOnUiThread {
                    toast("Couldn't read shared file")
                    finish()
                }
            }
        }.start()
    }

    /** The same snapshot MainActivity's launchJob() builds, read straight from prefs. */
    private fun savedDefaults(): JobSettings {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val quality = com.xerxes.videodroid.ui.MainCopy.normalizeQuality(prefs.getString(KEY_QUALITY, "1080p"))
        val exportOn = prefs.getBoolean(KEY_EXPORT_ON, true)
        val mode = prefs.getString(KEY_ASPECT_MODE, "Original") ?: "Original"
        val ratio = prefs.getString(KEY_ASPECT_RATIO, "Portrait 9:16") ?: "Portrait 9:16"
        val aspect = if (exportOn) aspectToken(mode, ratio) else "original"
        return JobSettings(
            quality = quality,
            exportOn = exportOn,
            aspect = aspect,
            trimOn = false,
            trimStart = readTrim(prefs, KEY_TRIM_START),
            trimEnd = readTrim(prefs, KEY_TRIM_END),
            audioOnly = prefs.getBoolean(KEY_AUDIO_ONLY, false),
        )
    }

    private fun readTrim(prefs: android.content.SharedPreferences, key: String, fallback: Int = 0): Int =
        prefs.getInt(key, fallback)

    /** Mode + grouped ratio label → FormatWorker token (original / crop:W:H / pad:W:H). */
    private fun aspectToken(mode: String, ratioLabel: String): String {
        val m = mode.trim()
        if (m.equals("Original", ignoreCase = true)) return "original"
        val spec = ratioLabel.trim().substringAfterLast(' ').replace(" ", "")
        if (m.equals("Fill", ignoreCase = true)) return "crop:$spec"
        if (m.equals("Fit", ignoreCase = true)) return "pad:$spec"
        return "original"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private companion object {
        const val PREFS = "videodroid"
        const val KEY_QUALITY = "last_quality"
        const val KEY_EXPORT_ON = "export_on"
        const val KEY_ASPECT_MODE = "last_aspect_mode"
        const val KEY_ASPECT_RATIO = "last_aspect_ratio"
        const val KEY_TRIM_START = "trim_start_s"
        const val KEY_TRIM_END = "trim_end_s"
        const val KEY_AUDIO_ONLY = "audio_only"
    }
}
