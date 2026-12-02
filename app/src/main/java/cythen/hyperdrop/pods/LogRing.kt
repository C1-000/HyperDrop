package cythen.hyperdrop.pods

/**
 * Pure, dependency-free ring buffer for RFCOMM debug entries.
 *
 * Entries are buffered unconditionally (so a debug session opened *after* a
 * connection still sees the handshake) and each gets a monotonically
 * increasing per-process sequence number.
 */
class LogRing(private val capacity: Int) {

    data class Item(
        val seq: Long,
        val level: String,
        val tag: String,
        val source: String,
        val message: String,
        val atMs: Long,
    )

    private val items = ArrayDeque<Item>()
    private var nextSeq = 1L

    val size: Int
        get() = synchronized(items) { items.size }

    fun append(level: String, tag: String, source: String, message: String, atMs: Long): Item =
        synchronized(items) {
            val item = Item(nextSeq++, level, tag, source, message, atMs)
            items.addLast(item)
            while (items.size > capacity) items.removeFirst()
            item
        }

    fun snapshot(): List<Item> = synchronized(items) { items.toList() }

    fun clear() = synchronized(items) { items.clear() }

    /**
     * Renders all buffered entries as text lines:
     * `seq time level/tag source message`.
     */
    fun exportText(timeFormat: java.text.DateFormat): String = synchronized(items) {
        items.joinToString("\n") { item ->
            "${item.seq} ${timeFormat.format(java.util.Date(item.atMs))} " +
                "${item.level}/${item.tag} ${item.source} ${item.message}"
        }
    }
}
