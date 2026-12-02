package cythen.hyperdrop.pods

/**
 * Pure decision helper for coalescing bursts of status-refresh requests at the session
 * layer. Many UI/hook components broadcast ACTION_REFRESH_STATUS for the same event;
 * without a guard each one starts a parallel coroutine that walks the whole query
 * sequence, producing byte-identical RFCOMM frames a millisecond apart.
 *
 * Kept free of coroutine/Android dependencies so it can be unit-tested directly.
 */
internal object StatusQueryDebounce {
    /**
     * @param nowMs current monotonic time (SystemClock.elapsedRealtime()).
     * @param lastStartMs monotonic time of the last accepted query, or -1 if none.
     * @param inFlight whether a query coroutine is still running.
     * @param debounceMs minimum spacing between two accepted queries.
     * @return true when a new query sequence should start.
     */
    fun shouldStart(
        nowMs: Long,
        lastStartMs: Long,
        inFlight: Boolean,
        debounceMs: Long = 150L,
    ): Boolean {
        if (inFlight) return false
        if (lastStartMs < 0) return true
        return nowMs - lastStartMs >= debounceMs
    }
}
