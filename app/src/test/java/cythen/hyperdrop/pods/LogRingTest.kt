package cythen.hyperdrop.pods

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private fun utcTimeFormat(): SimpleDateFormat =
    SimpleDateFormat("HH:mm:ss.SSS", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

class LogRingTest {

    @Test
    fun capacityTrimsOldest() {
        val ring = LogRing(3)
        repeat(5) { ring.append("D", "RFCOMM/RX", "bluetooth", "m$it", it * 100L) }
        val items = ring.snapshot()
        assertEquals(3, items.size)
        assertEquals(listOf("m2", "m3", "m4"), items.map { it.message })
    }

    @Test
    fun seqMonotonicAcrossTrim() {
        val ring = LogRing(2)
        repeat(4) { ring.append("D", "TAG", "bluetooth", "m$it", 0L) }
        assertEquals(listOf(3L, 4L), ring.snapshot().map { it.seq })
    }

    @Test
    fun clearEmptiesBuffer() {
        val ring = LogRing(4)
        ring.append("D", "TAG", "bluetooth", "m", 0L)
        ring.clear()
        assertEquals(0, ring.size)
        assertTrue(ring.snapshot().isEmpty())
    }

    @Test
    fun exportTextLineFormat() {
        val ring = LogRing(4)
        ring.append("D", "RFCOMM/TX", "bluetooth", "001D400401", 3_600_000L + 1_234L)
        val text = ring.exportText(utcTimeFormat())
        assertTrue(text.contains("D/RFCOMM/TX"))
        assertTrue(text.contains("bluetooth 001D400401"))
        assertTrue(text.startsWith("1 01:00:01.234"))
    }

    @Test
    fun exportTextMultiLineOrder() {
        val ring = LogRing(4)
        ring.append("D", "RFCOMM/TX", "bluetooth", "first", 0L)
        ring.append("I", "TAG", "app", "second", 1_000L)
        val lines = ring.exportText(utcTimeFormat()).lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("first"))
        assertTrue(lines[1].contains("second"))
    }
}
