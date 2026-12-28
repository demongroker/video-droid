package com.xerxes.videodroid

/** Pure time/state rules for the network-off watchdog (no Android dependencies). */
object NetworkWatchdogPolicy {
    const val PROBE_MS = 60_000L
    /** Five probes without a network = five minutes, then pause everything. */
    const val PAUSE_AFTER_MINUTES = 5

    fun shouldPause(elapsedOfflineMinutes: Int): Boolean =
        elapsedOfflineMinutes >= PAUSE_AFTER_MINUTES

    /** On network return: paused queue rows need resumeAll, not merely a pump kick. */
    fun restoredAction(pausedCount: Int, running: Boolean): String = when {
        pausedCount > 0 -> "resume_all"
        running -> "resume_workers"
        else -> "idle"
    }
}
