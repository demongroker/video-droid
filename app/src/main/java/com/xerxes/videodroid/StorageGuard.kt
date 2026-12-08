package com.xerxes.videodroid

import java.util.Locale

/**
 * Refuse a download *before* it starts when the phone cannot hold it.
 *
 * The engine's own retry loop waits forever for connectivity; a full disk is a different
 * failure that must never be retried, because retrying it only fills the last bytes and
 * leaves a half-written file the user has to find and delete by hand.
 *
 * Pure on purpose: the Activity and the service share the same rule and it is unit-testable
 * without a disk.
 */
object StorageGuard {

    /** Below this nothing is safe to start, whatever the video's size turns out to be. */
    const val MIN_FREE_BYTES: Long = 512L * 1024 * 1024

    /** Merge, subtitle embed and container rewrite all need room beyond the media itself. */
    private const val HEADROOM = 1.25

    fun human(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1) String.format(Locale.US, "%.1f GB", gb)
        else String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0))
    }

    /**
     * Null means go. [needBytes] may be 0 or negative when the size is not known yet — then
     * only the hard floor applies; the engine re-checks once it has the real size.
     */
    fun refusal(freeBytes: Long, needBytes: Long = 0L): String? {
        val okFloor = freeBytes >= MIN_FREE_BYTES
        if (needBytes <= 0L) {
            return if (okFloor) null
            else "Only ${human(freeBytes)} free — free up space before downloading."
        }
        val required = (needBytes * HEADROOM).toLong()
        if (okFloor && freeBytes >= required) return null
        return "Needs about ${human(required)} but only ${human(freeBytes)} is free."
    }

    fun cannotStart(freeBytes: Long): String? = refusal(freeBytes)
}
