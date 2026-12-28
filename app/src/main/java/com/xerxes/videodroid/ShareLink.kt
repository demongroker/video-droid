package com.xerxes.videodroid

/** Pure parsing rules for share/VIEW inputs; no Android dependency, unit-testable. */
object ShareLink {
    private val URL_RE = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    /** First valid http(s) URL anywhere in shared text, or null. Never returns "hello". */
    fun firstLink(text: String?): String? {
        val raw = text.orEmpty()
        for (m in URL_RE.findAll(raw)) {
            val u = trimPunctuation(m.value)
            if (u.length > "https://".length + 1) return u
        }
        return null
    }

    private fun trimPunctuation(url: String): String {
        var end = url.length
        while (end > 0 && url[end - 1] in ".,;:!?)]}\u3002\uff09") end--
        return url.substring(0, end)
    }

    /** Only http/https are links here; file:// is intentionally rejected. */
    fun isWebLink(raw: String?): Boolean {
        val u = raw?.trim().orEmpty()
        return u.startsWith("http://", true) || u.startsWith("https://", true)
    }

    fun scheme(raw: String?): String {
        val u = raw?.trim().orEmpty()
        val i = u.indexOf(':')
        return if (i > 0) u.substring(0, i).lowercase() else ""
    }

    /** Shared text must contain a real link; otherwise the activity rejects it. */
    fun acceptedUrl(dataString: String?, extraText: String?): String? {
        val scheme = scheme(dataString)
        if (scheme == "http" || scheme == "https") {
            return firstLink(dataString)
        }
        // content:// and file:// are deliberately not accepted as text URLs.
        if (scheme.isNotEmpty()) return null
        return firstLink(extraText)
    }
}
