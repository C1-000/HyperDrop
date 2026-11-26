package cythen.hyperdrop.device.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Command-word layout of QTIL v3 packets, checked against constants read from the official APK
 * (V3Command.buildCommandValue, V3PacketType, the plugin COMMANDS classes) and against frames captured
 * from a real MOONDROP Pudding session.
 */
class GaiaPacketTest {
    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun hex(bytes: ByteArray): String = bytes.joinToString(" ") { "%02X".format(it) }

    @Test
    fun `command word is feature shifted 9 plus type shifted 7 plus command`() {
        // ANC_V2 (0x20) SET_CURRENT_MODE (0x04): 00 1D 40 04.
        assertEquals(0x4004, GaiaPacket.commandValue(0x20, GaiaPacketType.COMMAND, 0x04))
        // …and its RESPONSE (type 2): 00 1D 41 04.
        assertEquals(0x4104, GaiaPacket.commandValue(0x20, GaiaPacketType.RESPONSE, 0x04))
        // BATTERY (0x0D) GET_SUPPORTED_BATTERIES (0x00) and GET_BATTERY_LEVELS (0x01).
        assertEquals(0x1A00, GaiaPacket.commandValue(0x0D, GaiaPacketType.COMMAND, 0x00))
        assertEquals(0x1A01, GaiaPacket.commandValue(0x0D, GaiaPacketType.COMMAND, 0x01))
        assertEquals(0x1B01, GaiaPacket.commandValue(0x0D, GaiaPacketType.RESPONSE, 0x01))
        // NOTIFICATION sets bit 7 of the low byte, ERROR sets both type bits.
        assertEquals(0x0080, GaiaPacket.commandValue(0x00, GaiaPacketType.NOTIFICATION, 0x00))
        assertEquals(0x1B82, GaiaPacket.commandValue(0x0D, GaiaPacketType.ERROR, 0x02))
    }

    @Test
    fun `encode and decode round trip`() {
        val packet = GaiaPacket(
            vendor = GaiaPacket.VENDOR_QTIL_V3,
            feature = QtilFeature.BATTERY.id,
            type = GaiaPacketType.COMMAND,
            command = 0x01,
            data = bytes(0x01, 0x02),
        )
        val wire = GaiaPacket.encode(packet.vendor, packet.feature, packet.type, packet.command, packet.data)
        assertEquals("00 1D 1A 01 01 02", hex(wire))

        val decoded = GaiaPacket.decode(wire)!!
        assertEquals(GaiaPacket.VENDOR_QTIL_V3, decoded.vendor)
        assertEquals(QtilFeature.BATTERY.id, decoded.feature)
        assertEquals(GaiaPacketType.COMMAND, decoded.type)
        assertEquals(0x01, decoded.command)
        assertArrayEquals(bytes(0x01, 0x02), decoded.data)
        assertFalse(decoded.isV1V2Acknowledgement)
    }

    @Test
    fun `decode rejects a payload shorter than the header`() {
        assertNull(GaiaPacket.decode(bytes(0x00, 0x1D, 0x40)))
        assertNull(GaiaPacket.decode(ByteArray(0)))
    }

    @Test
    fun `decodes the negotiation response captured from Pudding`() {
        // _logs2\modules_2026-11-15T15_52_31.720557.log:13747 — 00 0A 83 00 00 04 03 01.
        val packet = GaiaPacket.decode(bytes(0x00, 0x0A, 0x83, 0x00, 0x00, 0x04, 0x03, 0x01))!!
        assertEquals(GaiaPacket.VENDOR_GAIA, packet.vendor)
        assertEquals(0x8300, packet.rawCommandValue)
        assertTrue(packet.isV1V2Acknowledgement)
        assertEquals(0x0300, packet.v1v2Command)
        assertArrayEquals(bytes(0x00, 0x04, 0x03, 0x01), packet.data)
    }

    @Test
    fun `decodes the ANC_V2 and battery responses captured from Pudding`() {
        // modules log:13813 — GET_CURRENT_MODE answer.
        val anc = GaiaPacket.decode(bytes(0x00, 0x1D, 0x41, 0x03, 0x01))!!
        assertEquals(QtilFeature.ANC_V2.id, anc.feature)
        assertEquals(GaiaPacketType.RESPONSE, anc.type)
        assertEquals(0x03, anc.command)
        assertArrayEquals(bytes(0x01), anc.data)

        // modules log:13811 — SET_CURRENT_MODE acknowledgement.
        val setAck = GaiaPacket.decode(bytes(0x00, 0x1D, 0x41, 0x04, 0x01))!!
        assertEquals(GaiaPacketType.RESPONSE, setAck.type)
        assertEquals(0x04, setAck.command)

        // modules log:13757 — battery levels 100 / 100 / 85.
        val battery = GaiaPacket.decode(bytes(0x00, 0x1D, 0x1B, 0x01, 0x01, 0x64, 0x02, 0x64, 0x03, 0x55))!!
        assertEquals(QtilFeature.BATTERY.id, battery.feature)
        assertEquals(GaiaPacketType.RESPONSE, battery.type)
        assertEquals(0x01, battery.command)
        // (id, level) pairs: left 100, right 100, case 85.
        assertArrayEquals(bytes(0x01, 0x64, 0x02, 0x64, 0x03, 0x55), battery.data)
    }

    @Test
    fun `a command packet is not a response`() {
        val tx = GaiaPacket.decode(PuddingCommandTable.setNoiseMode(2)!!)!!
        assertEquals(GaiaPacketType.COMMAND, tx.type)
        assertEquals(0x04, tx.command)
        assertEquals(QtilFeature.ANC_V2.id, tx.feature)
    }

    @Test
    fun `decodes an ERROR type packet`() {
        // BATTERY (0x0D), ERROR (3), GET_BATTERY_LEVELS (1), status 0x02 COMMAND_NOT_SUPPORTED.
        val packet = GaiaPacket.decode(bytes(0x00, 0x1D, 0x1B, 0x81, 0x02))!!
        assertEquals(GaiaPacketType.ERROR, packet.type)
        assertEquals(QtilFeature.BATTERY.id, packet.feature)
        assertEquals(0x01, packet.command)
    }

    @Test
    fun `QTIL feature ids match the official enum`() {
        assertEquals(0x00, QtilFeature.BASIC.id)
        assertEquals(0x02, QtilFeature.ANC.id)
        assertEquals(0x08, QtilFeature.AUDIO_CURATION.id)
        assertEquals(0x0D, QtilFeature.BATTERY.id)
        assertEquals(0x0E, QtilFeature.VOICE.id)
        assertEquals(0x0F, QtilFeature.DAC_GAIN.id)
        assertEquals(0x10, QtilFeature.CODEC_TYPE.id)
        assertEquals(0x12, QtilFeature.SPATIAL_AUDIO.id)
        assertEquals(0x13, QtilFeature.LED.id)
        assertEquals(0x14, QtilFeature.ONEBRINGTWO.id)
        assertEquals(0x18, QtilFeature.POWER_CONTROL.id)
        assertEquals(0x20, QtilFeature.ANC_V2.id)
        // QTILFeature declares 32 constants; value 0x1C is not used.
        assertEquals(32, QtilFeature.entries.size)
        assertNull(QtilFeature.fromId(0x1C))
        assertEquals(QtilFeature.ANC_V2, QtilFeature.fromId(32))
    }
}
