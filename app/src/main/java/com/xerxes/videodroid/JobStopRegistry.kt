package com.xerxes.videodroid

/**
 * Tracks which queue ids are running and which ones were told to stop.
 *
 * Cancellation is per-id and is cleared when the job finishes. Pause all therefore only
 * stops jobs that are active at that moment — a later Resume/new job is not poisoned by
 * a sticky global flag.
 */
class JobStopRegistry {
    private val lock = Any()
    private val active = LinkedHashSet<String>()
    private val cancelled = HashSet<String>()

    fun start(id: String) {
        synchronized(lock) {
            active.add(id)
            cancelled.remove(id)
        }
    }

    /** Mark one id for stop. Returns true when it was active. */
    fun cancel(id: String): Boolean = synchronized(lock) {
        cancelled.add(id)
        active.contains(id)
    }

    /** Stop every active id and return them so the caller can cancel their encoders. */
    fun cancelAll(): List<String> = synchronized(lock) {
        val ids = active.toList()
        for (id in ids) cancelled.add(id)
        ids
    }

    fun isCancelled(id: String): Boolean = synchronized(lock) { cancelled.contains(id) }

    fun isActive(id: String): Boolean = synchronized(lock) { active.contains(id) }

    fun activeIds(): List<String> = synchronized(lock) { active.toList() }

    /** Clear only the cancel mark, keeping the job active. */
    fun clearCancel(id: String) {
        synchronized(lock) { cancelled.remove(id) }
    }

    /** Job ended (success, failure, pause or cancel): drop both active and stop state. */
    fun finish(id: String) {
        synchronized(lock) {
            active.remove(id)
            cancelled.remove(id)
        }
    }
}
