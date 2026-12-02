package cythen.hyperdrop.pods

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import cythen.hyperdrop.BuildConfig
import cythen.hyperdrop.utils.miuiStrongToast.data.OppoPodsAction
import kotlinx.parcelize.Parcelize
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Cross-process RFCOMM debug log.
 *
 * Entries are **always** buffered in a ring (see [LogRing]) so opening the
 * debug page after a connection still replays the handshake. `enabled` only
 * gates live broadcasting to the module app; broadcasts are batched (>=
 * [BATCH_SIZE] entries or [BATCH_FLUSH_MS] ms) instead of one per line.
 *
 * `source` tags the emitting process ("bluetooth", "app", "systemui", ...) and
 * is set by the session owner or [cythen.hyperdrop.hook.RfcommLogBridge].
 */
object RfcommLog {
    private const val MAX_RECENT_LOGS = 500
    private const val REPLAY_LIMIT = 300
    private const val BATCH_SIZE = 8
    private const val BATCH_FLUSH_MS = 250L

    @Parcelize
    data class Entry(
        val seq: Long,
        val level: String,
        val tag: String,
        val source: String,
        val message: String,
        val atMs: Long,
    ) : Parcelable

    private val ring = LogRing(MAX_RECENT_LOGS)
    private val pending = ArrayList<Entry>(BATCH_SIZE)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var enabled = false

    @Volatile
    private var source = "app"

    @Volatile
    private var broadcaster: Context? = null

    @Volatile
    private var flushScheduled = false

    fun setEnabled(value: Boolean, context: Context? = null) {
        enabled = value
        context?.let { broadcaster = it }
        if (value) {
            context?.let { replayRecent(it) }
        } else {
            // Push the tail so the page gets everything before it unregisters.
            flush()
        }
    }

    fun setSource(value: String) {
        source = value
    }

    fun clear() {
        ring.clear()
        synchronized(pending) { pending.clear() }
    }

    fun isEnabled(): Boolean = enabled

    fun d(context: Context?, tag: String, message: String) = log(context, "D", tag) { message }

    fun i(context: Context?, tag: String, message: String) = log(context, "I", tag) { message }

    fun w(context: Context?, tag: String, message: String) = log(context, "W", tag) { message }

    fun e(context: Context?, tag: String, message: String) = log(context, "E", tag) { message }

    fun d(context: Context?, tag: String, message: () -> String) = log(context, "D", tag, message)

    fun i(context: Context?, tag: String, message: () -> String) = log(context, "I", tag, message)

    fun w(context: Context?, tag: String, message: () -> String) = log(context, "W", tag, message)

    fun e(context: Context?, tag: String, message: () -> String) = log(context, "E", tag, message)

    /** Full buffer rendered as text, for copy-all / file export in the debug page. */
    fun exportAll(): String {
        val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return ring.exportText(timeFormat)
    }

    private fun log(context: Context?, level: String, tag: String, message: () -> String) {
        val entry = toEntry(ring.append(level, tag, source, message(), System.currentTimeMillis()))
        context?.let { broadcaster = it }
        if (enabled && context != null) enqueue(entry)
    }

    private fun toEntry(item: LogRing.Item) = Entry(
        seq = item.seq,
        level = item.level,
        tag = item.tag,
        source = item.source,
        message = item.message,
        atMs = item.atMs,
    )

    private fun enqueue(entry: Entry) {
        val full: Boolean = synchronized(pending) {
            pending.add(entry)
            pending.size >= BATCH_SIZE
        }
        if (full) {
            flush()
        } else {
            scheduleFlush()
        }
    }

    private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        mainHandler.postDelayed({
            flushScheduled = false
            flush()
        }, BATCH_FLUSH_MS)
    }

    private fun flush() {
        val batch: List<Entry> = synchronized(pending) {
            if (pending.isEmpty()) return
            val copy = ArrayList<Entry>(pending)
            pending.clear()
            copy
        }
        val ctx = broadcaster ?: return
        Intent(OppoPodsAction.ACTION_RFCOMM_LOG).apply {
            setPackage(BuildConfig.APPLICATION_ID)
            putParcelableArrayListExtra("entries", ArrayList(batch))
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            ctx.sendBroadcast(this)
        }
    }

    private fun replayRecent(context: Context) {
        broadcaster = context
        val batch = ring.snapshot().takeLast(REPLAY_LIMIT).map(::toEntry)
        if (batch.isEmpty()) return
        Intent(OppoPodsAction.ACTION_RFCOMM_LOG).apply {
            setPackage(BuildConfig.APPLICATION_ID)
            putParcelableArrayListExtra("entries", ArrayList(batch))
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            context.sendBroadcast(this)
        }
    }
}
