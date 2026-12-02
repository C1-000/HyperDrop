package cythen.hyperdrop.pods

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusQueryDebounceTest {
    @Test
    fun `first query always starts`() {
        assertTrue(StatusQueryDebounce.shouldStart(1_000L, -1L, false))
    }

    @Test
    fun `query inside debounce window is coalesced`() {
        assertFalse(StatusQueryDebounce.shouldStart(1_100L, 1_000L, false))
        assertFalse(StatusQueryDebounce.shouldStart(1_149L, 1_000L, false))
    }

    @Test
    fun `query after debounce window starts`() {
        assertTrue(StatusQueryDebounce.shouldStart(1_150L, 1_000L, false))
        assertTrue(StatusQueryDebounce.shouldStart(2_000L, 1_000L, false))
    }

    @Test
    fun `in-flight query blocks even after the window`() {
        assertFalse(StatusQueryDebounce.shouldStart(5_000L, 1_000L, true))
    }

    @Test
    fun `negative monotonic time is treated as no previous query`() {
        assertTrue(StatusQueryDebounce.shouldStart(0L, -1L, false))
    }
}
