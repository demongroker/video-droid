package com.xerxes.videodroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The disk rule. A full disk is permanent — retrying it only leaves half-written files —
 * so the guard must refuse early and say the numbers out loud.
 */
class StorageGuardTest {

    private val mb = 1024L * 1024L
    private val gb = 1024L * mb

    @Test
    fun plentyOfRoomIsAllowed() {
        assertNull(StorageGuard.refusal(20 * gb))
        assertNull(StorageGuard.refusal(20 * gb, 1 * gb))
    }

    @Test
    fun belowTheFloorIsAlwaysRefused() {
        val msg = StorageGuard.refusal(100 * mb)
        assertNotNull(msg)
        assertTrue(msg!!.contains("100 MB"))
        assertTrue(msg!!.contains("free up space"))
    }

    @Test
    fun knownSizeUsesHeadroom() {
        // 1 GB needs 1.25 GB; 1.1 GB free is refused even though it is above the floor.
        assertNotNull(StorageGuard.refusal(1100 * mb, 1000 * mb))
        assertNull(StorageGuard.refusal(1400 * mb, 1000 * mb))
    }

    @Test
    fun refusalQuotesBothNumbers() {
        val msg = StorageGuard.refusal(700 * mb, 1000 * mb)!!
        assertTrue(msg.contains("1.2 GB"))   // required, with headroom
        assertTrue(msg.contains("700 MB"))   // what is actually free
    }

    @Test
    fun unknownSizeOnlyChecksTheFloor() {
        assertNull(StorageGuard.refusal(900 * mb, 0L))
        assertNull(StorageGuard.refusal(900 * mb, -1L))
        assertNotNull(StorageGuard.refusal(400 * mb, 0L))
    }

    @Test
    fun humanIsCompact() {
        assertEquals("1.5 GB", StorageGuard.human((1.5 * gb).toLong()))
        assertEquals("512 MB", StorageGuard.human(512 * mb))
    }
}
