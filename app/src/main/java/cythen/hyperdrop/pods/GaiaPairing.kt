package cythen.hyperdrop.pods

/**
 * Pure TX/RX correlation for GAIA request/response pairs.
 *
 * GAIA responses use command byte = request command + 1 with the same sub
 * byte (e.g. TX `00 1D 40 04` -> RX `00 1D 41 04`); this holds for every
 * command family this project speaks (40/41 ANC, 1A/1B battery, 1E/1F gain,
 * 26/27 LED, 1C/1D voice, 20/21 codec, 28/29 dual, 24/25 spatial, 10/11 and
 * 04/05 curation, 00/01 features).
 *
 * Single-slot: commands are issued sequentially with delays, so tracking the
 * most recent TX is enough. Unsolicited notifications (same response cmd)
 * simply don't match the pending sub and leave the slot untouched.
 */
object GaiaPairing {
    const val RESPONSE_TIMEOUT_MS = 3_000L

    @Volatile
    private var pendingCmd = -1

    @Volatile
    private var pendingSub = -1

    @Volatile
    private var pendingAtMs = 0L

    fun noteTx(cmd: Int, sub: Int, atMs: Long) {
        pendingCmd = cmd
        pendingSub = sub
        pendingAtMs = atMs
    }

    /** Returns an annotation like `reply to 40 04, +132ms` when this RX matches the pending TX, else null. */
    fun noteRx(cmd: Int, sub: Int, atMs: Long): String? {
        val pCmd = pendingCmd
        if (pCmd < 0) return null
        if (atMs - pendingAtMs > RESPONSE_TIMEOUT_MS) {
            clear()
            return null
        }
        if (cmd != pCmd + 1 || sub != pendingSub) return null
        val latency = atMs - pendingAtMs
        val pSub = pendingSub
        clear()
        return "reply to ${fmt(pCmd)} ${fmt(pSub)}, +${latency}ms"
    }

    fun clear() {
        pendingCmd = -1
        pendingSub = -1
        pendingAtMs = 0L
    }

    private fun fmt(v: Int) = String.format("%02X", v)
}
