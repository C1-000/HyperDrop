package cythen.hyperdrop.device.protocol

import cythen.hyperdrop.device.FeatureRegistration
import cythen.hyperdrop.device.FeatureSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AncPathSelectorTest {
    private fun snapshot(vararg ids: Int) = FeatureSnapshot(
        features = linkedMapOf(*ids.map { it to 1 }.toTypedArray()),
        registration = ids.associateWith { FeatureRegistration.REGISTERED },
    )

    @Test
    fun `the reported feature list selects the ANC command family`() {
        assertEquals(AncPathKind.ANC_V2, AncPathSelector.select(snapshot(0x00, 0x20), AncPathKind.ANC_V1))
        assertEquals(AncPathKind.ANC_V1, AncPathSelector.select(snapshot(0x00, 0x02), AncPathKind.ANC_V2))
        assertEquals(AncPathKind.AUDIO_CURATION, AncPathSelector.select(snapshot(0x00, 0x08), AncPathKind.ANC_V2))
        // AudioCuration wins when several ANC plugins are reported — the project's
        // real-device-verified ancPathFrom priority (HEADSET_CONNECTION_REFERENCE.md:89):
        // AUDIO_CURATION (0x08) > ANC_V2 (0x20) > ANC_V1 (0x02).
        assertEquals(AncPathKind.AUDIO_CURATION, AncPathSelector.select(snapshot(0x00, 0x02, 0x08, 0x20), AncPathKind.ANC_V2))
        // Without 0x08, ANC_V2 outranks the legacy ANC_V1 plugin.
        assertEquals(AncPathKind.ANC_V2, AncPathSelector.select(snapshot(0x00, 0x02, 0x20), AncPathKind.AUDIO_CURATION))
        // No reported ANC feature → declared path (which the gate then closes).
        assertEquals(AncPathKind.ANC_V2, AncPathSelector.select(snapshot(0x00), AncPathKind.ANC_V2))
        // No snapshot at all → legacy behaviour.
        assertEquals(AncPathKind.AUDIO_CURATION, AncPathSelector.select(null, AncPathKind.AUDIO_CURATION))
    }

    @Test
    fun `the runtime wrapper sends the selected family's ANC bytes`() {
        val modelTable = GenericGaiaCommandTable(
            ancPathKind = AncPathKind.ANC_V2,
            ancSetMap = intArrayOf(-1, 0, 1, 2, 4, 3, -1, -1, -1),
            ancGetMap = intArrayOf(1, 2, 3, 5, 4, -1),
            gainMap = intArrayOf(2, 1, 0),
        )
        val audioCuration = GenericGaiaCommandTable(
            ancPathKind = AncPathKind.AUDIO_CURATION,
            ancSetMap = intArrayOf(-1, 0, 1, 2, 4, 3, -1, -1, -1),
            ancGetMap = intArrayOf(1, 2, 3, 5, 4, -1),
            gainMap = intArrayOf(2, 1, 0),
        )
        val runtime = RuntimeAncCommandTable(modelTable, audioCuration, AncPathKind.AUDIO_CURATION)

        assertEquals(AncPathKind.AUDIO_CURATION, runtime.ancPath)
        assertArrayEquals(byteArrayOf(0x00, 0x1D, 0x10, 0x03), runtime.queryNoiseMode)
        assertArrayEquals(byteArrayOf(0x00, 0x1D, 0x10, 0x04, 0x02), runtime.setNoiseMode(3))
        assertEquals(2, runtime.ancUiToWire(3))

        // Non-ANC commands keep the model's verified table.
        assertArrayEquals(modelTable.queryGainLevel, runtime.queryGainLevel)
        assertArrayEquals(modelTable.queryBatteryLevels, runtime.queryBatteryLevels)
    }

    @Test
    fun `the runtime wrapper accepts ANC responses of the selected family`() {
        val modelTable = GenericGaiaCommandTable(
            ancPathKind = AncPathKind.ANC_V2,
            ancSetMap = intArrayOf(-1, 0, 1, 2, 4, 3, -1, -1, -1),
            ancGetMap = intArrayOf(1, 2, 3, 5, 4, -1),
        )
        val audioCuration = GenericGaiaCommandTable(
            ancPathKind = AncPathKind.AUDIO_CURATION,
            ancSetMap = intArrayOf(-1, 0, 1, 2, 4, 3, -1, -1, -1),
            ancGetMap = intArrayOf(1, 2, 3, 5, 4, -1),
        )
        val runtime = RuntimeAncCommandTable(modelTable, audioCuration, AncPathKind.AUDIO_CURATION)

        // AUDIO_CURATION GET response (cmd 0x11) maps to UI mode 2 by the GET map.
        val report = runtime.parse(byteArrayOf(0x00, 0x1D, 0x11, 0x03, 0x01))
        assertEquals(GaiaReport.AncMode(2, 1), report)
        // The declared family's ANC bytes (0x41 = ANC_V2) are ignored while AUDIO_CURATION
        // is the selected family — the model table must not parse them.
        assertEquals(GaiaReport.Unknown, runtime.parse(byteArrayOf(0x00, 0x1D, 0x41, 0x03, 0x01)))
    }
}
