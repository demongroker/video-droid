package com.xerxes.videodroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-site memory: the host is what identifies a rule, and a corrupt line must never be
 * guessed at (a wrong rule silently changes what gets downloaded).
 */
class SiteRulesTest {

    private val rule = SiteRules.Rule("1080p", audioOnly = false, exportOn = true)

    @Test
    fun hostStripsSchemeWwwPortAndCredentials() {
        assertEquals("youtube.com", SiteRules.host("https://www.youtube.com/watch?v=abc"))
        assertEquals("youtube.com", SiteRules.host("http://youtube.com:8080/x"))
        assertEquals("x.com", SiteRules.host("https://user:pw@x.com/i/web/status/1"))
        assertEquals("cdn.example.co.uk", SiteRules.host("https://cdn.example.co.uk/a/b?c=d#e"))
    }

    @Test
    fun bareTextIsNotAHost() {
        assertEquals("", SiteRules.host("not a link"))
        assertEquals("", SiteRules.host(""))
        assertEquals("", SiteRules.host("localhost"))
    }

    @Test
    fun roundTripsThroughOneLinePerHost() {
        val map = mapOf(
            "youtube.com" to rule,
            "x.com" to SiteRules.Rule("720p", audioOnly = true, exportOn = false),
        )
        assertEquals(map, SiteRules.decode(SiteRules.encode(map)))
    }

    @Test
    fun corruptLinesAreDroppedNotGuessed() {
        val raw = "youtube.com|1080p|0|1\nbroken\n|x|0|1\nvimeo.com||0|0"
        val decoded = SiteRules.decode(raw)
        assertEquals(setOf("youtube.com"), decoded.keys)
        assertEquals(rule, decoded["youtube.com"])
    }

    @Test
    fun blankInputIsEmpty() {
        assertTrue(SiteRules.decode(null).isEmpty())
        assertTrue(SiteRules.decode("").isEmpty())
        assertTrue(SiteRules.decode("   ").isEmpty())
    }

    @Test
    fun describeSaysWhatWillHappen() {
        assertEquals(
            "Using your saved choice for youtube.com (1080p, export on)",
            SiteRules.describe("youtube.com", rule),
        )
        assertEquals(
            "Using your saved choice for x.com (audio only)",
            SiteRules.describe("x.com", SiteRules.Rule("1080p", true, true)),
        )
    }

    @Test
    fun ipHostStillWorks() {
        assertEquals("192.168.1.5", SiteRules.host("http://192.168.1.5:8000/v.mp4"))
    }
}
