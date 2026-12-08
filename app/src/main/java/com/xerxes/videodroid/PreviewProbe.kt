package com.xerxes.videodroid

import java.util.Locale

/**
 * The preview clip resolved by the engine, and the words shown about it.
 *
 * The engine answers with one unit-separator delimited record rather than JSON, because the
 * parse then needs no library and runs in plain JVM unit tests (`org.json` is only stubbed
 * there). Malformed input is a plain failure, never a half-parsed clip that plays nothing.
 */
object PreviewProbe {

    private const val SEP = '\u001f'

    data class Clip(
        val height: Int,
        val muted: Boolean,
        val title: String,
        val durationSec: Int,
        val headers: Map<String, String>,
        val url: String,
    )

    sealed class Outcome {
        data class Ok(val clip: Clip) : Outcome()
        data class Fail(val message: String) : Outcome()
    }

    fun parse(raw: String?): Outcome {
        if (raw.isNullOrBlank()) return Outcome.Fail("Could not read that link")
        val parts = raw.split(SEP)
        if (parts.isEmpty()) return Outcome.Fail("Could not read that link")
        if (parts[0].trim() != "1") {
            return Outcome.Fail(readable(parts.getOrElse(1) { "Could not read that link" }))
        }
        if (parts.size < 7) return Outcome.Fail("Could not read that link")
        val url = parts[6].trim()
        if (!url.startsWith("http")) return Outcome.Fail("Could not read that link")
        return Outcome.Ok(
            Clip(
                height = parts[1].trim().toIntOrNull() ?: 0,
                muted = parts[2].trim() == "1",
                title = parts[3].trim(),
                durationSec = parts[4].trim().toIntOrNull() ?: 0,
                headers = parseHeaders(parts[5]),
                url = url,
            )
        )
    }

    internal fun parseHeaders(raw: String): Map<String, String> =
        raw.split(';')
            .mapNotNull { pair ->
                val i = pair.indexOf('=')
                if (i <= 0) null else pair.substring(0, i).trim() to pair.substring(i + 1).trim()
            }
            .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
            .toMap()

    /** yt-dlp prefixes its errors; the sheet should show the reason, not the plumbing. */
    fun readable(message: String): String {
        var m = message.trim()
        m = m.replace(Regex("^ERROR:\\s*"), "")
        m = m.replace(Regex("^\\[[^\\]]{1,24}\\]\\s*"), "")
        return m.ifBlank { "Could not read that link" }
    }

    fun caption(clip: Clip): String {
        val bits = mutableListOf<String>()
        if (clip.height > 0) bits += "${clip.height}p"
        if (clip.durationSec > 0) bits += clock(clip.durationSec)
        if (clip.muted) bits += "no sound (video only)"
        return bits.joinToString(" · ")
    }

    fun clock(totalSeconds: Int): String {
        val s = totalSeconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%d:%02d", m, sec)
    }
}
