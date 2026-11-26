package cythen.hyperdrop.device.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Feature list / battery id list / ERROR decoding of feature BASIC and BATTERY. These packets do not depend on
 * the model, so the verified PUDDING table and the generic table must give the same answer
 * (GetSupportedFeaturesData, V3BatteryPlugin, ErrorPacket in the official APK).
 */
class SupportedFeaturesParserTest {
    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun hex(bytes: ByteArray): String = bytes.joinToString(" ") { "%02X".format(it) }

    private val tables: List<GaiaCommandTable> = listOf(
        PuddingCommandTable,
        GenericGaiaCommandTable(),
        GenericGaiaCommandTable(ancPathKind = AncPathKind.AUDIO_CURATION),
    )

    @Test
    fun `every GAIA table queries the feature list like the official app`() {
        for (table in tables) {
            assertEquals("00 1D 00 01", hex(table.querySupportedFeatures!!))
            assertEquals("00 1D 00 02", hex(table.querySupportedFeaturesNext!!))
        }
    }

    @Test
    fun `the no-op table never asks for features`() {
        assertEquals(null, NoOpGaiaCommandTable.querySupportedFeatures)
        assertEquals(null, NoOpGaiaCommandTable.querySupportedFeaturesNext)
    }

    @Test
    fun `feature page decodes as id version pairs with the more flag`() {
        // hasMore=1; (BASIC=0,v1), (LED=19,v2), (ANC_V2=32,v1).
        val page = bytes(0x00, 0x1D, 0x01, 0x01, 0x01, 0x00, 0x01, 19, 0x02, 32, 0x01)
        for (table in tables) {
            val report = table.parse(page)
            assertTrue("$table -> $report", report is GaiaReport.SupportedFeatures)
            val features = report as GaiaReport.SupportedFeatures
            assertEquals(setOf(0, 19, 32), features.features)
            assertEquals(true, features.hasMore)
            assertEquals(mapOf(0 to 1, 19 to 2, 32 to 1), features.versions)
        }
    }

    @Test
    fun `last page clears the more flag and a lone trailing byte is ignored`() {
        // hasMore=0; (BATTERY=13,v1); then a stray byte without its version.
        val last = bytes(0x00, 0x1D, 0x01, 0x02, 0x00, 13, 0x01, 0x07)
        val report = PuddingCommandTable.parse(last) as GaiaReport.SupportedFeatures
        assertEquals(false, report.hasMore)
        assertEquals(setOf(13), report.features)
        assertEquals(mapOf(13 to 1), report.versions)
    }

    @Test
    fun `feature ids unknown to the enum are kept`() {
        val page = bytes(0x00, 0x1D, 0x01, 0x02, 0x00, 0x21, 0x01, 0x7F, 0x03)
        val report = PuddingCommandTable.parse(page) as GaiaReport.SupportedFeatures
        assertEquals(setOf(0x21, 0x7F), report.features)
        assertEquals(3, report.versions[0x7F])
    }

    @Test
    fun `a notification of feature BASIC is not a feature page`() {
        // type NOTIFICATION (1): 00 1D 00 81 …
        val report = PuddingCommandTable.parse(bytes(0x00, 0x1D, 0x00, 0x81, 0x00, 0x00, 0x01))
        assertTrue(report is GaiaReport.Unknown)
    }

    @Test
    fun `supported battery ids decode through every table`() {
        val frame = bytes(0x00, 0x1D, 0x1B, 0x00, 0x01, 0x02, 0x03)
        for (table in tables) {
            val report = table.parse(frame)
            assertTrue("$table -> $report", report is GaiaReport.SupportedBatteries)
            assertEquals(listOf(1, 2, 3), (report as GaiaReport.SupportedBatteries).ids)
        }
    }

    @Test
    fun `battery ids drive the level request`() {
        assertEquals("00 1D 1A 01 01 02 03", hex(PuddingCommandTable.queryBatteryLevels(intArrayOf(1, 2, 3))))
        assertEquals("00 1D 1A 01 00", hex(GenericGaiaCommandTable().queryBatteryLevels(intArrayOf(0))))
    }

    @Test
    fun `error packets are reported instead of dropped`() {
        // BASIC, ERROR, GET_SUPPORTED_FEATURES, status 0x02.
        val error = PuddingCommandTable.parse(bytes(0x00, 0x1D, 0x01, 0x81, 0x02))
        assertEquals(GaiaReport.Error(feature = 0, command = 1, status = 2), error)
        // BASIC, ERROR, REGISTER_NOTIFICATION (0x07), feature-specific status 0xFF.
        val register = GenericGaiaCommandTable().parse(bytes(0x00, 0x1D, 0x01, 0x87, 0xFF))
        assertEquals(GaiaReport.Error(feature = 0, command = 7, status = 0xFF), register)
        // No status byte on the wire.
        val silent = GenericGaiaCommandTable().parse(bytes(0x00, 0x1D, 0x01, 0x81))
        assertEquals(GaiaReport.Error(feature = 0, command = 1, status = -1), silent)
    }

    @Test
    fun `model specific decoding still runs after the shared packets`() {
        // Battery levels captured from Pudding: 100 / 100 / 85.
        val battery = PuddingCommandTable.parse(bytes(0x00, 0x1D, 0x1B, 0x01, 0x01, 0x64, 0x02, 0x64, 0x03, 0x55))
        assertEquals(GaiaReport.Battery(left = 100, right = 100, case = 85), battery)
        val anc = PuddingCommandTable.parse(bytes(0x00, 0x1D, 0x41, 0x03, 0x01))
        assertEquals(GaiaReport.AncMode(uiStatus = 2, wire = 1), anc)
    }

    @Test
    fun `notification registration carries the one byte feature id`() {
        assertEquals("00 1D 00 07 20", hex(PuddingCommandTable.registerNotification(QtilFeature.ANC_V2.id)))
        assertEquals("00 1D 00 07 0D", hex(GenericGaiaCommandTable().registerNotification(QtilFeature.BATTERY.id)))
    }
}
