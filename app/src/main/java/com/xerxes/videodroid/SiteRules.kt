package com.xerxes.videodroid

import android.content.Context
import android.content.SharedPreferences

/**
 * Remembers the options actually used per site, so the second download from youtube.com does
 * not re-ask the same questions. One line per host inside one prefs key.
 *
 * Deliberately text, not JSON: this runs in plain JVM unit tests (no android.jar, no
 * org.json) and a hand-rolled format is auditable in `adb shell run-as` dumps.
 *
 * Format: `host|quality|audio|export` per line. Unknown/corrupt lines are dropped, never
 * guessed at — a bad rule must not silently change what gets downloaded.
 */
object SiteRules {

    private const val PREFS = "vd_site_rules"
    private const val KEY = "rules"

    /** Lowercase host without `www.`, port or userinfo; empty when the URL has none. */
    fun host(url: String): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        val afterScheme = raw.substringAfter("://", raw)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfter('@')
        var host = hostPort.substringBefore(':').lowercase()
        if (host.startsWith("www.")) host = host.removePrefix("www.")
        // A host needs a dot and must not be an IP-looking bare number.
        if (!host.contains('.') || host.isEmpty()) return ""
        return host
    }

    data class Rule(val quality: String, val audioOnly: Boolean, val exportOn: Boolean) {
        fun line(host: String): String = "$host|$quality|${if (audioOnly) 1 else 0}|${if (exportOn) 1 else 0}"
    }

    fun encode(rules: Map<String, Rule>): String =
        rules.entries.joinToString("\n") { it.value.line(it.key) }

    fun decode(raw: String?): Map<String, Rule> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, Rule>()
        raw.lineSequence().forEach { line ->
            val parts = line.split('|')
            if (parts.size != 4) return@forEach
            val host = parts[0].trim()
            val quality = parts[1].trim()
            if (host.isEmpty() || quality.isEmpty()) return@forEach
            out[host] = Rule(quality, parts[2].trim() == "1", parts[3].trim() == "1")
        }
        return out
    }

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saved(ctx: Context, url: String): Rule? {
        val h = host(url)
        if (h.isEmpty()) return null
        return decode(prefs(ctx).getString(KEY, null))[h]
    }

    fun remember(ctx: Context, url: String, rule: Rule) {
        val h = host(url)
        if (h.isEmpty()) return
        val p = prefs(ctx)
        val rules = decode(p.getString(KEY, null)).toMutableMap()
        if (rules[h] == rule) return
        rules[h] = rule
        p.edit().putString(KEY, encode(rules)).apply()
    }

    fun forget(ctx: Context, host: String) {
        val p = prefs(ctx)
        val rules = decode(p.getString(KEY, null)).toMutableMap()
        if (rules.remove(host) != null) p.edit().putString(KEY, encode(rules)).apply()
    }

    fun forgetAll(ctx: Context) {
        prefs(ctx).edit().remove(KEY).apply()
    }

    fun describe(host: String, rule: Rule): String {
        val bits = mutableListOf<String>()
        if (rule.audioOnly) bits += "audio only" else bits += rule.quality
        if (rule.exportOn && !rule.audioOnly) bits += "export on"
        return "Using your saved choice for $host (${bits.joinToString(", ")})"
    }
}
