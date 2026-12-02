package cythen.hyperdrop.pods

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class GaiaPairingTest {

    @Before
    fun reset() {
        GaiaPairing.clear()
    }

    @Test
    fun responseCmdPlusOneWithSameSubAnnotates() {
        GaiaPairing.noteTx(0x40, 0x04, 1_000L)
        val note = GaiaPairing.noteRx(0x41, 0x04, 1_132L)
        assertNotNull(note)
        assertEquals("reply to 40 04, +132ms", note)
    }

    @Test
    fun batteryFamilyPairs() {
        GaiaPairing.noteTx(0x1A, 0x01, 5_000L)
        assertNotNull(GaiaPairing.noteRx(0x1B, 0x01, 5_040L))
    }

    @Test
    fun wrongSubDoesNotAnnotate() {
        GaiaPairing.noteTx(0x40, 0x04, 1_000L)
        assertNull(GaiaPairing.noteRx(0x41, 0x03, 1_050L))
        // The unsolicited 41 03 notification must not consume the pending 40 04.
        assertNotNull(GaiaPairing.noteRx(0x41, 0x04, 1_100L))
    }

    @Test
    fun nonResponseCmdKeepsPending() {
        GaiaPairing.noteTx(0x40, 0x04, 1_000L)
        assertNull(GaiaPairing.noteRx(0x1B, 0x01, 1_050L))
        assertNotNull(GaiaPairing.noteRx(0x41, 0x04, 1_100L))
    }

    @Test
    fun noPendingReturnsNull() {
        assertNull(GaiaPairing.noteRx(0x41, 0x04, 1_000L))
    }

    @Test
    fun expiredPendingDoesNotAnnotate() {
        GaiaPairing.noteTx(0x40, 0x04, 1_000L)
        assertNull(GaiaPairing.noteRx(0x41, 0x04, 1_000L + GaiaPairing.RESPONSE_TIMEOUT_MS + 1))
    }

    @Test
    fun pendingClearedAfterMatch() {
        GaiaPairing.noteTx(0x40, 0x04, 1_000L)
        assertNotNull(GaiaPairing.noteRx(0x41, 0x04, 1_100L))
        assertNull(GaiaPairing.noteRx(0x41, 0x04, 1_200L))
    }

    @Test
    fun laterTxReplacesEarlierPending() {
        GaiaPairing.noteTx(0x40, 0x04, 1_000L)
        GaiaPairing.noteTx(0x1A, 0x00, 1_050L)
        assertNull(GaiaPairing.noteRx(0x41, 0x04, 1_100L))
        assertNotNull(GaiaPairing.noteRx(0x1B, 0x00, 1_150L))
    }
}
