package cythen.hyperdrop.device.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GET_API_VERSION answer, laid out as in V2ApiVersion.<init>([B):
 * payload = [status][protocolVersion][apiVersionMajor][apiVersionMinor] once the status byte is stripped
 * (V1V2Packet.getResponsePayload), and getGaiaVersion() returns apiVersionMajor.
 */
class GaiaApiVersionTest {
    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `Pudding answer protocol 4 and API 3_1 selects the v3 vendor`() {
        // 00 0A 83 00 | 00 04 03 01 — captured in _logs2\modules_2026-11-15T15_52_31.720557.log:13747.
        val version = GaiaApiVersion.parse(GaiaPacket.decode(bytes(0x00, 0x0A, 0x83, 0x00, 0x00, 0x04, 0x03, 0x01))!!)!!

        assertEquals(0x00, version.status)
        assertEquals(4, version.protocolVersion)
        assertEquals(3, version.apiVersionMajor)
        assertEquals(1, version.apiVersionMinor)
        assertEquals(3, version.gaiaVersion)
        assertTrue(version.selectsV3Vendor)
    }

    @Test
    fun `a non zero status carries no version`() {
        val version = GaiaApiVersion.parse(GaiaPacket.decode(bytes(0x00, 0x0A, 0x83, 0x00, 0x03))!!)!!

        assertEquals(0x03, version.status)
        assertEquals(0, version.protocolVersion)
        assertEquals(0, version.gaiaVersion)
        assertFalse(version.selectsV3Vendor)
    }

    @Test
    fun `a truncated acknowledgement yields no version`() {
        // Header only: there is not even a status byte.
        assertNull(GaiaApiVersion.parse(GaiaPacket.decode(bytes(0x00, 0x0A, 0x83, 0x00))!!))
    }

    @Test
    fun `only the acknowledged GET_API_VERSION of vendor 0x000A is a version answer`() {
        // The request itself (not acknowledged).
        assertNull(GaiaApiVersion.parse(GaiaPacket.decode(PuddingCommandTable.queryGaiaVersion)!!))
        // Acknowledgement of another v1/v2 command.
        assertNull(GaiaApiVersion.parse(GaiaPacket.decode(bytes(0x00, 0x0A, 0x83, 0x10, 0x00, 0x04, 0x03, 0x01))!!))
        // Same word from another vendor.
        assertNull(GaiaApiVersion.parse(GaiaPacket.decode(bytes(0x00, 0x1D, 0x83, 0x00, 0x00, 0x04, 0x03, 0x01))!!))
    }

    @Test
    fun `every command table reports the negotiation with the decoded version`() {
        val frame = bytes(0x00, 0x0A, 0x83, 0x00, 0x00, 0x04, 0x03, 0x01)
        val tables: List<GaiaCommandTable> = listOf(
            PuddingCommandTable,
            GenericGaiaCommandTable(),
            GenericGaiaCommandTable(ancPathKind = AncPathKind.AUDIO_CURATION),
        )
        for (table in tables) {
            val report = table.parse(frame)
            assertTrue("$table -> $report", report is GaiaReport.GaiaNegotiation)
            val version = (report as GaiaReport.GaiaNegotiation).apiVersion
            assertEquals(4, version?.protocolVersion)
            assertEquals(3, version?.gaiaVersion)
        }
    }

    @Test
    fun `other v1 packets of vendor 0x000A are ignored`() {
        // Not the GET_API_VERSION acknowledgement: the verified table still labels it as negotiation
        // traffic (without a version), the generic table does not claim it at all.
        val frame = bytes(0x00, 0x0A, 0x83, 0x10, 0x00)
        val pudding = PuddingCommandTable.parse(frame)
        assertTrue(pudding is GaiaReport.GaiaNegotiation)
        assertNull((pudding as GaiaReport.GaiaNegotiation).apiVersion)
        assertTrue(GenericGaiaCommandTable().parse(frame) is GaiaReport.Unknown)
    }
}
