package cythen.hyperdrop.device

import cythen.hyperdrop.config.ConfigManager
import cythen.hyperdrop.config.DeviceImageCatalog
import cythen.hyperdrop.device.DeviceCapabilities
import cythen.hyperdrop.device.DeviceRegistry
import cythen.hyperdrop.device.PuddingProfile
import cythen.hyperdrop.device.StandardBluetoothProfile
import cythen.hyperdrop.device.protocol.AncPathKind
import cythen.hyperdrop.device.protocol.GaiaCommandTable
import cythen.hyperdrop.device.protocol.GaiaReport
import cythen.hyperdrop.pods.NoiseControlMode
import cythen.hyperdrop.pods.isNoiseCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCapabilitiesTest {
    @Test
    fun `pudding profile owns its model names`() {
        assertTrue(PuddingProfile.matches("MOONDROP PUDDING"))
        assertTrue(PuddingProfile.matches("布丁"))
        assertTrue(PuddingProfile.matches("pudding"))
        assertFalse(PuddingProfile.matches("MD-TWS-056"))
        assertFalse(PuddingProfile.matches("Some random headphones"))
    }

    @Test
    fun `registry reports support only for known models`() {
        assertTrue(DeviceRegistry.isSupported("MOONDROP PUDDING"))
        assertFalse(DeviceRegistry.isSupported(""))
        assertFalse(DeviceRegistry.isSupported("   "))
        assertFalse(DeviceRegistry.isSupported("---"))
        assertFalse(DeviceRegistry.isSupported("Some random headphones"))
    }

    @Test
    fun `pudding capabilities come from its profile`() {
        val caps = DeviceRegistry.detectDeviceCapabilities("MOONDROP PUDDING")
        assertTrue(caps.adaptiveSupported)
        assertFalse(caps.spatialAudioSupported)
        assertFalse(caps.spatialSoundSwitchSupported)
    }

    @Test
    fun `unknown device falls back to no capabilities`() {
        val caps = DeviceRegistry.detectDeviceCapabilities("Unknown TWS")
        assertEquals(DeviceCapabilities.NONE, caps)
        assertFalse(caps.adaptiveSupported)
    }

    @Test
    fun `anc strength tabs come from the profile`() {
        val caps = DeviceRegistry.detectDeviceCapabilities("MOONDROP PUDDING")
        assertEquals(3, caps.ancModes.size)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, caps.ancModes[0].mode)
        assertEquals(NoiseControlMode.ADAPTIVE, caps.ancModes[1].mode)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION_SMART, caps.ancModes[2].mode)
        assertTrue(DeviceCapabilities.NONE.ancModes.isEmpty())
    }

    @Test
    fun `user overrides are applied on top of the profile`() {
        val forcedOn = DeviceRegistry.detectDeviceCapabilities(
            "Unknown TWS",
            adaptiveOverride = ConfigManager.CAPABILITY_OVERRIDE_FORCE_ENABLED,
        )
        assertTrue(forcedOn.adaptiveSupported)

        val forcedOff = DeviceRegistry.detectDeviceCapabilities(
            "MOONDROP PUDDING",
            adaptiveOverride = ConfigManager.CAPABILITY_OVERRIDE_FORCE_DISABLED,
        )
        assertFalse(forcedOff.adaptiveSupported)
    }

    @Test
    fun `profile lookup by id`() {
        // PuddingProfile is now a delegating alias for DeviceModels.pudding, so compare ids.
        assertEquals("pudding", DeviceRegistry.profileById("pudding").id)
        assertEquals(StandardBluetoothProfile, DeviceRegistry.profileById("does-not-exist"))
    }

    @Test
    fun `model matching is data driven with verified and inferred states`() {
        assertEquals("pudding", DeviceModels.match("MOONDROP PUDDING")?.id)
        assertEquals("mirage", DeviceModels.match("海市蜃楼")?.id)
        assertTrue(DeviceModels.match("MOONDROP PUDDING")!!.verified)
        assertTrue(DeviceModels.match("MOONDROP MIRAGE")!!.verified)
        assertEquals("moondrop_xiangxiang", DeviceModels.match("MOONDROP XIANGXIANG")?.id)
        assertTrue(DeviceModels.match("MOONDROP XIANGXIANG")!!.verified)
        assertEquals("endless_summer", DeviceModels.match("ENDLESS SUMMER")?.id)
        assertTrue(DeviceModels.match("ENDLESS SUMMER")!!.verified)
        assertEquals("singer_headphone", DeviceModels.match("SINGER HEADPHONE")?.id)
        assertFalse(DeviceModels.match("SINGER HEADPHONE")!!.verified)
        assertFalse(DeviceModels.match("MOONDROP EDGE")!!.verified)
        // Unmatched MOONDROP name falls back to the conservative inferred profile.
        assertEquals("fallback", DeviceModels.match("MOONDROP something new")?.id)
        // Non-MOONDROP name is not a supported device.
        assertNull(DeviceModels.match("Some random headphones"))
        // 20 verified = 6 MoonEar + MIRAGE + 7 Pill family + ZZZ-ANGELS-OWS + Robin
        // + Ultrasonic + Space Travel 2 Ultra + Xiangxiang + Endless Summer (PUDDING archives).
        assertEquals(20, DeviceModels.models.count { it.verified })
        listOf("golden_ages", "golden_ages_2", "space_travel_2", "space_travel_2_ultra",
            "moondrop_u_c_t_s", "me_163_komet_moca", "pudding", "mirage",
            "moondrop_xiangxiang", "endless_summer",
            "pills", "laplace_oba", "pandaer_open_air_pill",
            "pill_gotoh_hitori", "pill_ijichi_nijika", "pill_kita_ikuyo",
            "pill_yamada_ryo", "zzz_angels_ows", "robins", "moondrop_ultrasonic").forEach { id ->
            assertTrue("$id must be verified", DeviceRegistry.profileById(id).verified)
        }
    }

    @Test
    fun `verified profiles carry MoonEar real-device capabilities`() {
        // GA2 / Golden Ages: AudioCuration 4-gang, reversed gain, no LED. Both expose
        // LC3 + LDAC codecs; GA2 (梦回2) also has spatial audio per real-device feedback.
        val ga2 = DeviceRegistry.detectDeviceCapabilities("MOONDROP Golden Ages 2")
        assertTrue(ga2.spatialAudioSupported)
        assertTrue(ga2.lc3Supported)
        assertTrue(ga2.ldacSupported)
        val ga1979 = DeviceRegistry.detectDeviceCapabilities("MOONDROP Golden Ages")
        assertTrue(ga1979.lc3Supported)
        assertTrue(ga1979.ldacSupported)
        assertTrue(ga2.gainSupported)
        assertFalse(ga2.ledSupported)
        // ancModes lists only ANC flavours (NC + wind); OFF/TRANSPARENCY stay in the
        // wire setMap and are driven by the top three buttons, not the strength tab.
        assertEquals(2, ga2.ancModes.size)
        assertTrue(ga2.ancModes.all { it.mode.isNoiseCancellation() })
        // Space Travel 2: reversed gain, no spatial, no LED; prompt tone + dual-device
        // connection are real-hardware verified. User-corrected 2026-12-03 (log 220630):
        // User-corrected 2026-12-03: Space Travel 2 has NO codec support (the 20 02 GET
        // in the log belongs to the Ultra, not this model). Gain/prompt/dual are real.
        val st2Profile = DeviceRegistry.profileFor("Space Travel 2")
        assertEquals("Space Travel 2", st2Profile.displayName)
        val st2 = DeviceRegistry.detectDeviceCapabilities("MOONDROP Space Travel 2")
        assertTrue(st2.gainSupported)
        assertFalse(st2.spatialAudioSupported)
        assertFalse(st2.ledSupported)
        assertTrue(st2.promptToneSupported)
        assertTrue(st2.dualConnectionSupported)
        assertFalse(st2.lhdcSupported)
        assertFalse(st2.lc3Supported)
        assertFalse(st2.ldacSupported)
        // Space Travel 2 Ultra: real name "Space Travel 2 Ultra", real-device verified.
        // 2026-12-03 log 220630 confirms the same control set as Space Travel 2
        // (AUDIO_CURATION ANC, reversed gain, prompt tone, dual device, two battery cells
        // [1,2] -> TWS_TWO_WAY) plus LDAC. Verified so its codec set comes from the archive.
        val ultraProfile = DeviceRegistry.profileFor("MOONDROP Space Travel 2 Ultra")
        assertTrue(ultraProfile.verified)
        val ultra = DeviceRegistry.detectDeviceCapabilities("MOONDROP Space Travel 2 Ultra")
        assertTrue(ultra.gainSupported)
        assertTrue(ultra.promptToneSupported)
        assertTrue(ultra.dualConnectionSupported)
        assertTrue(ultra.ldacSupported)
        assertFalse(ultra.lhdcSupported)
        assertFalse(ultra.lc3Supported)
        assertEquals(BatteryForm.TWS_TWO_WAY, ultra.batteryForm)
        // Space Travel 2 / Ultrasonic: user-corrected — no wind-noise level. They use the
        // conservative three-state default (OFF/ANC/TRANSPARENCY), so the strength picker
        // shows only basic ANC with no 抗风噪 level.
        assertEquals(1, st2.ancModes.size)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, st2.ancModes[0].mode)
        // Ultrasonic: real-device verified 2026-12-03 (v1.2.2fix1). Two battery cells
        // [1,2] only (no case), AUDIO_CURATION ANC, LDAC + LC3 (user-confirmed), LHDC absent.
        val ultrasonicProfile = DeviceRegistry.profileFor("MOONDROP Ultrasonic")
        assertTrue(ultrasonicProfile.verified)
        val ultrasonic = DeviceRegistry.detectDeviceCapabilities("MOONDROP Ultrasonic")
        assertEquals(1, ultrasonic.ancModes.size)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, ultrasonic.ancModes[0].mode)
        assertEquals(BatteryForm.TWS_TWO_WAY, ultrasonic.batteryForm)
        assertTrue(ultrasonic.gainSupported)
        assertTrue(ultrasonic.lc3Supported)
        assertTrue(ultrasonic.ldacSupported)
        assertFalse(ultrasonic.lhdcSupported)
        // ONEBRINGTWO(0x14) is reported, but the official app has no dual-device UI for
        // this model. A verified archive is final: a reported feature cannot open a
        // capability the archive deliberately left off.
        assertFalse(ultrasonic.dualConnectionSupported)
        assertFalse(ultrasonic.spatialAudioSupported)
        assertFalse(ultrasonic.ledSupported)
        // U.C.T.S: open-fit, hardware has NO ANC.
        val ucts = DeviceRegistry.detectDeviceCapabilities("Moondrop U.C.T.S.")
        assertTrue(ucts.ancModes.isEmpty())
        // MOCA: equal gain + LED, no spatial.
        val moca = DeviceRegistry.detectDeviceCapabilities("Me 163 Komet MOCA")
        assertTrue(moca.gainSupported)
        assertTrue(moca.ledSupported)
        assertFalse(moca.spatialAudioSupported)
    }

    @Test
    fun `pudding exposes all MiuixMoondrop-documented capabilities`() {
        val caps = DeviceRegistry.detectDeviceCapabilities("MOONDROP PUDDING")
        assertTrue(caps.gainSupported)
        assertTrue(caps.ledSupported)
        assertTrue(caps.promptToneSupported)
        assertTrue(caps.promptVolumeSupported)
        assertTrue(caps.lhdcSupported)
        assertTrue(caps.dualConnectionSupported)
        // Head tracking / spatial audio are not real-hardware verified for PUDDING.
        assertFalse(caps.headTrackingSupported)
        assertFalse(caps.spatialAudioSupported)
    }

    @Test
    fun `pudding command table handles extended VOICE LHDC and dual commands`() {
        val table = DeviceModels.pudding.commandTable
        assertEquals("00 1D 1C 01", table.queryVoiceConfig!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 20 05", table.queryLhdc!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 28 01", table.queryDualConnection!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 1C 02 01 32 00", table.setPromptTone(true, 50, 0)!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 20 06 01", table.setLhdc(true)!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 28 02 01", table.setDualConnection(true)!!.joinToString(" ") { "%02X".format(it) })
        assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x1D, 0x01, 1, 50, 0)) is cythen.hyperdrop.device.protocol.GaiaReport.VoiceConfig)
        assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x21, 0x05, 1)) is cythen.hyperdrop.device.protocol.GaiaReport.Lhdc)
        assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x29, 0x01, 1)) is cythen.hyperdrop.device.protocol.GaiaReport.DualConnection)
    }

    @Test
    fun `inferred model caps carry ANC path and gain mapping`() {
        val edge = DeviceRegistry.profileById("edge")
        assertTrue(edge.capabilities.gainSupported)
        // edge uses ac3Pairs (OFF/NC/TRANSPARENCY); only the NC flavour belongs in ancModes.
        assertEquals(1, edge.capabilities.ancModes.size)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, edge.capabilities.ancModes[0].mode)
        // Wire maps now live in the control profile, not capabilities.
        val puddingControl = DeviceModels.pudding.controlProfile
        assertEquals(0, puddingControl.ancSetMap[1])  // UI status 1 = OFF -> wire 0
        assertEquals(4, puddingControl.ancSetMap[4])  // ADAPTIVE -> wire 4
        assertEquals(3, puddingControl.ancSetMap[5])  // WIND_REDUCTION -> wire 3
    }

    @Test
    fun `edge2 anc wire values match the real unit probe`() {
        // Upstream fork p90rushb666/HyperDrop, real unit 2026-12-03: SET/GET share one
        // value space — 0=off, 1=basic NC, 2=transparency, 3=wind, 4=adaptive. SET is
        // answered silently, so the follow-up GET is the only confirmation.
        val table: GaiaCommandTable = DeviceModels.edge2.commandTable
        assertEquals("00 1D 10 04 00", table.setNoiseMode(1)!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 10 04 01", table.setNoiseMode(2)!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 10 04 02", table.setNoiseMode(3)!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 10 04 04", table.setNoiseMode(4)!!.joinToString(" ") { "%02X".format(it) }) // 自适应 = wire 4
        assertEquals("00 1D 10 04 03", table.setNoiseMode(5)!!.joinToString(" ") { "%02X".format(it) }) // 抗风噪 = wire 3
        // GET returns the SET wire value itself (0..4), NOT a sequential index — a
        // sequential map would swap 自适应/抗风噪 on the receive path.
        assertEquals(1, ancUi(table, byteArrayOf(0, 0x1D, 0x11, 0x03, 0x00)))
        assertEquals(2, ancUi(table, byteArrayOf(0, 0x1D, 0x11, 0x03, 0x01)))
        assertEquals(3, ancUi(table, byteArrayOf(0, 0x1D, 0x11, 0x03, 0x02)))
        assertEquals(5, ancUi(table, byteArrayOf(0, 0x1D, 0x11, 0x03, 0x03))) // wire 3 = 抗风噪 (ui 5)
        assertEquals(4, ancUi(table, byteArrayOf(0, 0x1D, 0x11, 0x03, 0x04))) // wire 4 = 自适应 (ui 4)
        // Value 5 and beyond are outside the verified space: drop, never mis-show.
        assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x11, 0x03, 0x05)) is GaiaReport.Unknown)
    }

    @Test
    fun `edge2 gain map is reversed on the real unit`() {
        // Upstream fork: UI 低/中/高 maps to wire 2/1/0 (identity swapped 低 and 高).
        val control = DeviceModels.edge2.controlProfile
        assertEquals(listOf(2, 1, 0), control.gainMap.toList())
        val table: GaiaCommandTable = DeviceModels.edge2.commandTable
        assertEquals("00 1D 1E 02 02", table.setGainLevel(0)!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 1E 02 01", table.setGainLevel(1)!!.joinToString(" ") { "%02X".format(it) })
        assertEquals("00 1D 1E 02 00", table.setGainLevel(2)!!.joinToString(" ") { "%02X".format(it) })
    }

    @Test
    fun `edge2 strength tab lists the three official NC flavours`() {
        val caps = DeviceRegistry.detectDeviceCapabilities("MOONDROP EDGE 2")
        assertEquals(3, caps.ancModes.size)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, caps.ancModes[0].mode)
        assertEquals(NoiseControlMode.ADAPTIVE, caps.ancModes[1].mode)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION_SMART, caps.ancModes[2].mode)
        // EDGE 2's basic-NC tab uses the dedicated "Basic" label (upstream de640b5e),
        // not the generic "NC" label shared by other inferred models.
        assertEquals(cythen.hyperdrop.R.string.pudding_anc_basic, caps.ancModes[0].labelRes)
        assertTrue(caps.ancModes.all { it.mode.isNoiseCancellation() })
        assertTrue(caps.gainSupported)
        assertEquals(BatteryForm.SINGLE_DEVICE, caps.batteryForm)
    }

    private fun ancUi(table: GaiaCommandTable, payload: ByteArray): Int =
        (table.parse(payload) as GaiaReport.AncMode).uiStatus

    @Test
    fun `model catalogue has 48 unique image keys with twenty verified`() {
        assertEquals(48, DeviceModels.models.size)
        assertEquals(20, DeviceModels.models.count { it.verified })
        val keys = DeviceModels.models.map { it.imageKey }
        assertEquals("imageKey must be unique", keys.size, keys.toSet().size)
        // Every imageKey except the deliberate fallback resolves to a bundled set.
        DeviceModels.models.forEach { model ->
            val set = DeviceImageCatalog.resolve(model.imageKey)
            assertTrue("Unresolved art for ${model.imageKey}", set.box != 0)
            assertTrue("Unresolved art for ${model.imageKey}", set.left != 0)
            assertTrue("Unresolved art for ${model.imageKey}", set.right != 0)
        }
    }

    @Test
    fun `one-piece models fall back to box art for left and right`() {
        val onePiece = listOf(
            "bianca_stigmata", "moondrop_edge", "moondrop_edge_2",
            "moondrop_littlewhite", "moondrop_voyager", "nicole_reeyn",
        )
        onePiece.forEach { key ->
            val set = DeviceImageCatalog.resolve(key)
            assertEquals(key, set.box, set.left)
            assertEquals(key, set.box, set.right)
        }
    }

    @Test
    fun `unknown image key falls back to default art`() {
        assertEquals(
            DeviceImageCatalog.DEFAULT,
            DeviceImageCatalog.resolve("definitely_not_a_model"),
        )
    }

    @Test
    fun `control and capability archives are shared across models`() {
        // MIRAGE reuses both PUDDING archives verbatim — no duplicated capability block.
        assertTrue(DeviceModels.mirage.controlProfile === DeviceModels.pudding.controlProfile)
        assertTrue(DeviceModels.mirage.capabilityProfile === DeviceModels.pudding.capabilityProfile)
        // Wire maps live only in the control archive, never in capabilities.
        assertEquals(0, DeviceModels.pudding.controlProfile.ancSetMap[1])
    }

    @Test
    fun `one-piece models declare single device battery form`() {
        assertEquals(BatteryForm.SINGLE_DEVICE, DeviceRegistry.profileById("edge").capabilities.batteryForm)
        assertEquals(BatteryForm.SINGLE_DEVICE, DeviceRegistry.profileById("bianca_stigmata").capabilities.batteryForm)
        assertEquals(BatteryForm.TWS_THREE_WAY, DeviceModels.pudding.capabilities.batteryForm)
    }

    @Test
    fun `observation only opens capabilities and declaration wins on conflict`() {
        val declared = DeviceCapabilities.NONE.copy(adaptiveSupported = true, lhdcSupported = true)
        val observed = DeviceRegistry.resolveCapabilities(
            declared,
            setOf(CapabilityProfile.F_LED, CapabilityProfile.F_VOICE, CapabilityProfile.F_CODEC_TYPE),
        )
        // Declared true stays; declared false + observed bit opens.
        assertTrue(observed.adaptiveSupported)
        assertTrue(observed.lhdcSupported)
        assertTrue(observed.ledSupported)
        assertTrue(observed.promptToneSupported)
        assertTrue(observed.promptVolumeSupported)
        // No observed bit for spatial → stays closed.
        assertFalse(observed.spatialAudioSupported)
    }

    @Test
    fun `a verified model ignores reported features that would open a capability`() {
        // Ultrasonic reports ONEBRINGTWO(0x14) but has no dual-device UI in the official
        // app. Its verified archive says dualConnection=false and must stay that way even
        // with the feature present — same finality rule as codec observation.
        val ultrasonic = DeviceRegistry.detectDeviceCapabilities("MOONDROP Ultrasonic")
        assertFalse(ultrasonic.dualConnectionSupported)

        // The observation layer is suppressed for a verified profile, but still opens
        // capabilities for an inferred profile with the very same reported feature.
        val verified = DeviceRegistry.resolveCapabilities(
            DeviceCapabilities.NONE,
            setOf(CapabilityProfile.F_ONEBRINGTWO),
            verified = true,
        )
        assertFalse(verified.dualConnectionSupported)
        val inferred = DeviceRegistry.resolveCapabilities(
            DeviceCapabilities.NONE,
            setOf(CapabilityProfile.F_ONEBRINGTWO),
            verified = false,
        )
        assertTrue(inferred.dualConnectionSupported)
    }

    @Test
    fun `layer two fallback probes and is used only for moondrop names`() {
        assertTrue(DeviceRegistry.shouldProbeOnConnect("MOONDROP something unknown"))
        assertFalse(DeviceRegistry.shouldProbeOnConnect("Sony XM5"))
        assertEquals("fallback", DeviceRegistry.profileFor("MOONDROP something unknown").id)
    }

    // ---- Protocol audit fixes (v1.1.2beta2) -------------------------------------

    @Test
    fun `supported features decode as featureId-version pairs not a bitmask`() {
        val table = cythen.hyperdrop.device.protocol.GenericGaiaCommandTable()
        // hasMore=1 at payload[4]; pairs: (F_BASIC=0,v1), (LED=19,v2), (ANC_V2=32,v1).
        // A bitmask decoder would have produced garbage bit indices instead of these ids.
        val report = table.parse(
            byteArrayOf(0, 0x1D, 0x01, 0x01, 0x01, 0x00, 0x01, 19, 0x02, 32, 0x01)
        )
        assertTrue(report is cythen.hyperdrop.device.protocol.GaiaReport.SupportedFeatures)
        val f = report as cythen.hyperdrop.device.protocol.GaiaReport.SupportedFeatures
        assertTrue(f.hasMore)
        assertEquals(setOf(0, 19, 32), f.features)
        assertNotNullPagedNext(table)
    }

    private fun assertNotNullPagedNext(table: cythen.hyperdrop.device.protocol.GaiaCommandTable) {
        assertEquals(
            "00 1D 00 02",
            table.querySupportedFeaturesNext!!.joinToString(" ") { "%02X".format(it) },
        )
    }

    @Test
    fun `spatial audio feature id is 18 not 24`() {
        assertEquals(18, CapabilityProfile.F_SPATIAL_AUDIO)
        // Observation driven by a reported feature id 18 must open spatial capability.
        val observed = DeviceRegistry.resolveCapabilities(
            DeviceCapabilities.NONE,
            setOf(CapabilityProfile.F_SPATIAL_AUDIO),
        )
        assertTrue(observed.spatialAudioSupported)
        assertTrue(observed.spatialSoundSwitchSupported)
    }

    @Test
    fun `ANC_V1 uses GET mode 0x04 SET mode 0x05 and matching response subs`() {
        val table = cythen.hyperdrop.device.protocol.GenericGaiaCommandTable(
            ancPathKind = cythen.hyperdrop.device.protocol.AncPathKind.ANC_V1,
            ancSetMap = intArrayOf(-1, 0, 1, 2, 3),
            ancGetMap = intArrayOf(1, 2, 3, 4),
        )
        assertEquals("00 1D 04 04", table.queryNoiseMode.joinToString(" ") { "%02X".format(it) })
        // ui 2 -> ancSetMap[2] = 1 wire
        assertEquals(
            "00 1D 04 05 01",
            table.setNoiseMode(2)!!.joinToString(" ") { "%02X".format(it) },
        )
        // Response cmd 0x05 with sub 0x04/0x05 is accepted; old 0x03 was never hit.
        val r = table.parse(byteArrayOf(0, 0x1D, 0x05, 0x04, 0x01))
        assertTrue(r is cythen.hyperdrop.device.protocol.GaiaReport.AncMode)
    }

    @Test
    fun `AUDIO_CURATION SET echo uses wire map while GET uses index map`() {
        // AudioCuration devices (Ultrasonic / Space Travel 2) SET a wire enum [1,2,4,3]
        // but GET reports a 0-based index [0,1,2,3]. The SET echo (sub 0x04) must be
        // decoded with the wire->UI map, otherwise a tap bounces the UI to a wrong mode.
        val table = cythen.hyperdrop.device.protocol.GenericGaiaCommandTable(
            ancPathKind = cythen.hyperdrop.device.protocol.AncPathKind.AUDIO_CURATION,
            ancSetMap = intArrayOf(-1, 1, 2, 4, 3), // ui OFF=1->1, NC=2->2, TRANS=3->4, SMART=4->3
            ancGetMap = intArrayOf(1, 2, 3, 4),     // index 0->OFF,1->NC,2->TRANS,3->SMART
        )
        // SET echo (sub=0x04) carries the wire value 2 for NOISE_CANCELLATION (ui=2).
        val echo = table.parse(byteArrayOf(0, 0x1D, 0x11, 0x04, 0x02))
        assertTrue(echo is cythen.hyperdrop.device.protocol.GaiaReport.AncMode)
        assertEquals(2, (echo as cythen.hyperdrop.device.protocol.GaiaReport.AncMode).uiStatus)
        // GET response (sub=0x03) carries index 1 for NOISE_CANCELLATION (ui=2).
        val get = table.parse(byteArrayOf(0, 0x1D, 0x11, 0x03, 0x01))
        assertTrue(get is cythen.hyperdrop.device.protocol.GaiaReport.AncMode)
        assertEquals(2, (get as cythen.hyperdrop.device.protocol.GaiaReport.AncMode).uiStatus)
    }

    @Test
    fun `codec capability opens only from a real codec report not the coarse feature bit`() {
        // GAIA feature 16 only signals "codec control present" and cannot distinguish
        // LC3 / LDAC / LHDC. It must NOT open any codec by itself — doing so would show
        // codec switches on devices that do not implement them.
        val coarseOnly = DeviceRegistry.resolveCapabilities(
            DeviceCapabilities.NONE,
            setOf(CapabilityProfile.F_CODEC_TYPE),
        )
        assertFalse(coarseOnly.lhdcSupported)
        assertFalse(coarseOnly.lc3Supported)
        assertFalse(coarseOnly.ldacSupported)

        // A per-codec GET answer opens exactly that codec, on the matching key.
        val name = "MOONDROP codec probe test"
        DeviceRegistry.clearObservedFeatures(name)
        assertFalse(DeviceRegistry.detectDeviceCapabilities(name).lc3Supported)
        DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LC3, answered = true)
        val observed = DeviceRegistry.detectDeviceCapabilities(name)
        assertTrue(observed.lc3Supported)
        assertFalse(observed.ldacSupported)
        assertFalse(observed.lhdcSupported)
        DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LDAC, answered = true)
        DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LHDC, answered = true)
        val all = DeviceRegistry.detectDeviceCapabilities(name)
        assertTrue(all.lc3Supported)
        assertTrue(all.ldacSupported)
        assertTrue(all.lhdcSupported)
        // Clearing observations also clears codec attribution (e.g. device switch).
        DeviceRegistry.clearObservedFeatures(name)
        assertFalse(DeviceRegistry.detectDeviceCapabilities(name).lc3Supported)
    }

    @Test
    fun `a codec GET answer proves support regardless of the ON OFF state`() {
        // The ON/OFF value in a codec GET answer is the current switch state, NOT support.
        // A codec the device has but has switched off answers state 0 and must still show
        // its switch on an inferred model. Only no answer / ERROR means absent.
        val name = "MOONDROP codec off probe"
        DeviceRegistry.clearObservedFeatures(name)
        try {
            DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LC3, answered = false)
            val noAnswer = DeviceRegistry.detectDeviceCapabilities(name)
            assertFalse(noAnswer.lc3Supported)
            assertFalse(noAnswer.ldacSupported)
            assertFalse(noAnswer.lhdcSupported)

            // A state-0 (OFF) answer is still an answer: the codec exists.
            DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LDAC, answered = true)
            val offButSupported = DeviceRegistry.detectDeviceCapabilities(name)
            assertTrue(offButSupported.ldacSupported)
            assertFalse(offButSupported.lc3Supported)
            assertFalse(offButSupported.lhdcSupported)
        } finally {
            DeviceRegistry.clearObservedFeatures(name)
        }
    }

    @Test
    fun `a verified profile keeps its declared codecs whatever the firmware reports`() {
        // PUDDING is verified and declares LHDC only. Even ON reports for LC3 / LDAC stay
        // closed: a verified codec set was confirmed on a real unit and is final, so the
        // way to add a codec to it is the archive itself.
        val name = "MOONDROP PUDDING"
        DeviceRegistry.clearObservedFeatures(name)
        try {
            assertTrue(DeviceRegistry.profileFor(name).verified)
            DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LC3, answered = true)
            DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LDAC, answered = true)
            val caps = DeviceRegistry.detectDeviceCapabilities(name)
            assertFalse(caps.lc3Supported)
            assertFalse(caps.ldacSupported)
            assertTrue(caps.lhdcSupported)
        } finally {
            DeviceRegistry.clearObservedFeatures(name)
        }
    }

    @Test
    fun `an inferred catalogue model gains a codec only from a GET answer`() {
        val name = "MOONDROP EDGE"
        DeviceRegistry.clearObservedFeatures(name)
        try {
            assertTrue(DeviceRegistry.isSupported(name))
            assertFalse(DeviceRegistry.profileFor(name).verified)
            DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LDAC, answered = false)
            assertFalse(DeviceRegistry.detectDeviceCapabilities(name).ldacSupported)
            DeviceRegistry.recordObservedCodec(name, DeviceRegistry.ObservedCodec.LDAC, answered = true)
            assertTrue(DeviceRegistry.detectDeviceCapabilities(name).ldacSupported)
        } finally {
            DeviceRegistry.clearObservedFeatures(name)
        }
    }

    @Test
    fun `LC3 codec command bytes and parse are wired on both tables`() {
        val generic = cythen.hyperdrop.device.protocol.GenericGaiaCommandTable()
        val pudding = DeviceModels.pudding.commandTable
        listOf(generic, pudding).forEach { table ->
            assertEquals("00 1D 20 01", table.queryLc3!!.joinToString(" ") { "%02X".format(it) })
            assertEquals("00 1D 20 03 01", table.setLc3(true)!!.joinToString(" ") { "%02X".format(it) })
            assertEquals("00 1D 20 03 00", table.setLc3(false)!!.joinToString(" ") { "%02X".format(it) })
            assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x21, 0x01, 1)) is cythen.hyperdrop.device.protocol.GaiaReport.Lc3)
            assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x21, 0x03, 0)) is cythen.hyperdrop.device.protocol.GaiaReport.Lc3)
            // LHDC subs still decode as LHDC, not LC3.
            assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x21, 0x05, 1)) is cythen.hyperdrop.device.protocol.GaiaReport.Lhdc)
        }
    }

    @Test
    fun `LDAC codec command bytes and parse are wired on both tables`() {
        val generic = cythen.hyperdrop.device.protocol.GenericGaiaCommandTable()
        val pudding = DeviceModels.pudding.commandTable
        listOf(generic, pudding).forEach { table ->
            assertEquals("00 1D 20 02", table.queryLdac!!.joinToString(" ") { "%02X".format(it) })
            assertEquals("00 1D 20 04 01", table.setLdac(true)!!.joinToString(" ") { "%02X".format(it) })
            assertEquals("00 1D 20 04 00", table.setLdac(false)!!.joinToString(" ") { "%02X".format(it) })
            assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x21, 0x02, 1)) is cythen.hyperdrop.device.protocol.GaiaReport.Ldac)
            assertTrue(table.parse(byteArrayOf(0, 0x1D, 0x21, 0x04, 0)) is cythen.hyperdrop.device.protocol.GaiaReport.Ldac)
        }
    }

    @Test
    fun `robin models match by the Robin's Earphones name`() {
        val robin = DeviceModels.match("ROBIN'S EARPHONES")
        assertEquals("robins", robin?.id)
        assertEquals("Robin's Earphones", robin?.displayName)
        assertEquals("robins", DeviceModels.match("MOONDROP robins")?.id)
        assertEquals("robins", DeviceModels.match("robin")?.id)
    }

    @Test
    fun `battery level masks the high charging bit`() {
        val table = cythen.hyperdrop.device.protocol.GenericGaiaCommandTable()
        // Left=0x80|85 => level 85 with a stray charging bit must still be reported.
        val r = table.parse(byteArrayOf(0, 0x1D, 0x1B, 0x01, 0x01, (0x80 or 85).toByte()))
        assertTrue(r is cythen.hyperdrop.device.protocol.GaiaReport.Battery)
        assertEquals(85, (r as cythen.hyperdrop.device.protocol.GaiaReport.Battery).left)
    }

    @Test
    fun `pill family models share dedicated single-ear archives`() {
        val pillIds = listOf(
            "pills", "laplace_oba", "pandaer_open_air_pill",
            "pill_gotoh_hitori", "pill_ijichi_nijika", "pill_kita_ikuyo", "pill_yamada_ryo",
            "zzz_angels_ows",
        )
        pillIds.forEach { id ->
            val model = DeviceModels.models.first { it.id == id }
            assertTrue("${model.id} must use Pill capability archive", model.capabilityProfile === DeviceModels.pillCaps)
            assertTrue("${model.id} must use Pill control archive", model.controlProfile === ControlProfile.PILL)
            assertTrue("${model.id} must be verified", model.verified)
            val caps = model.capabilities
            // Open-fit OWS: no ANC / codec / spatial / LED.
            assertTrue(caps.ancModes.isEmpty())
            assertFalse(caps.lhdcSupported)
            assertFalse(caps.lc3Supported)
            assertFalse(caps.ldacSupported)
            assertFalse(caps.spatialAudioSupported)
            assertFalse(caps.ledSupported)
            // Supported: gain, prompt tone + volume, dual-device, left+right battery (no case).
            assertTrue(caps.gainSupported)
            assertTrue(caps.promptToneSupported)
            assertTrue(caps.promptVolumeSupported)
            assertTrue(caps.dualConnectionSupported)
            assertEquals(BatteryForm.TWS_TWO_WAY, caps.batteryForm)
        }
    }

    @Test
    fun `pill matches broadcaster names from the Pill product table`() {
        assertEquals("pills", DeviceModels.match("MOONDROP Pill")?.id)
        assertEquals("pills", DeviceModels.match("PILL")?.id)
        assertEquals("laplace_oba", DeviceModels.match("LAPLACE-OBA-Ⅱ")?.id)
        assertEquals("pandaer_open_air_pill", DeviceModels.match("PANDAER Open Air Pill")?.id)
        assertEquals("pill_kita_ikuyo", DeviceModels.match("Pill Kita Ikuyo")?.id)
        assertEquals("pill_gotoh_hitori", DeviceModels.match("Pill Gotoh Hitori")?.id)
        assertEquals("pill_ijichi_nijika", DeviceModels.match("Pill Ijichi Nijika")?.id)
        assertEquals("pill_yamada_ryo", DeviceModels.match("Pill Yamada Ryo")?.id)
        assertEquals("zzz_angels_ows", DeviceModels.match("ZZZ-ANGELS-OWS")?.id)
    }

    @Test
    fun `pill battery queries left and right with no case`() {
        val table = ControlProfile.PILL.table
        // Real-device capture: support response `1D 1B 00 01 02` = left + right only,
        // so the query asks for cells [1,2] — there is NO charging case.
        assertEquals(
            "00 1D 1A 01 01 02",
            table.queryBatteryLevels.joinToString(" ") { "%02X".format(it) },
        )
        // Two-cell response [id=1,left][id=2,right] -> left=100, right=80, no case.
        val r = table.parse(byteArrayOf(0, 0x1D, 0x1B, 0x01, 0x01, 100, 0x02, 80))
        assertTrue(r is cythen.hyperdrop.device.protocol.GaiaReport.Battery)
        val battery = r as cythen.hyperdrop.device.protocol.GaiaReport.Battery
        assertEquals(100, battery.left)
        assertEquals(80, battery.right)
        assertNull(battery.case)
        // Identity gain map sends the UI index verbatim (Pill DAC_GAIN SET).
        assertEquals(
            "00 1D 1E 02 02",
            table.setGainLevel(2)!!.joinToString(" ") { "%02X".format(it) },
        )
    }

    @Test
    fun `space travel 2 reports left and right battery with no case`() {
        val caps = DeviceRegistry.detectDeviceCapabilities("Space Travel 2")
        assertEquals(BatteryForm.TWS_TWO_WAY, caps.batteryForm)
        assertTrue(caps.gainSupported)
        assertTrue(caps.promptToneSupported)
        assertTrue(caps.dualConnectionSupported)
        assertFalse(caps.lhdcSupported)
        assertFalse(caps.lc3Supported)
        // User-corrected 2026-12-03: Space Travel 2 has no codec support at all.
        assertFalse(caps.ldacSupported)
    }

    @Test
    fun `robin uses the real-device three-state ANC profile`() {
        val model = DeviceModels.models.first { it.id == "robins" }
        assertTrue(model.verified)
        assertTrue(model.capabilityProfile === DeviceModels.robinCaps)
        assertTrue(model.controlProfile === ControlProfile.ROBIN)
        val caps = model.capabilities
        assertEquals(BatteryForm.TWS_TWO_WAY, caps.batteryForm)
        // Three ANC states come from the top buttons + ROBIN's set/get wire maps below;
        // ancModes lists only NC flavours for the strength picker (a single one here).
        assertEquals(1, caps.ancModes.size)
        // Cross-checked against the official app: gain, LDAC, LC3 and dual connection are
        // real Robin capabilities and must be declared, not left to runtime observation.
        assertTrue(caps.gainSupported)
        assertTrue(caps.ldacSupported)
        assertTrue(caps.lc3Supported)
        assertTrue(caps.dualConnectionSupported)
        assertFalse(caps.lhdcSupported)
        assertFalse(caps.spatialAudioSupported)
        // Alias rules from HyperEars: full name, moondrop+robin, and 水月雨+知更鸟.
        assertEquals("robins", DeviceModels.match("ROBIN'S EARPHONES")?.id)
        assertEquals("robins", DeviceModels.match("MOONDROP Robin")?.id)
        assertEquals("robins", DeviceModels.match("水月雨知更鸟")?.id)
        // SET values off=01 / ANC=02 / transparency=04; GET index 00/01/02 -> UI 1/2/3.
        val table = ControlProfile.ROBIN.table
        assertEquals("00 1D 10 04 01", table.setNoiseMode(1)!!.joinToString(" ") { "%02X".format(it) }) // off
        assertEquals("00 1D 10 04 02", table.setNoiseMode(2)!!.joinToString(" ") { "%02X".format(it) }) // ANC
        assertEquals("00 1D 10 04 04", table.setNoiseMode(3)!!.joinToString(" ") { "%02X".format(it) }) // transparency
        // GET responses 00/01/02 -> ui 1(OFF)/2(NC)/3(TRANSPARENCY).
        assertEquals(1, (table.parse(byteArrayOf(0, 0x1D, 0x11, 0x03, 0x00)) as cythen.hyperdrop.device.protocol.GaiaReport.AncMode).uiStatus)
        assertEquals(2, (table.parse(byteArrayOf(0, 0x1D, 0x11, 0x03, 0x01)) as cythen.hyperdrop.device.protocol.GaiaReport.AncMode).uiStatus)
        assertEquals(3, (table.parse(byteArrayOf(0, 0x1D, 0x11, 0x03, 0x02)) as cythen.hyperdrop.device.protocol.GaiaReport.AncMode).uiStatus)
    }

    @Test
    fun `battery cell id zero still parses as left for family compatibility`() {
        // The generic command table retains id=0 -> left for other family members even
        // though Pill now queries [1,2].
        val table = cythen.hyperdrop.device.protocol.GenericGaiaCommandTable()
        val r = table.parse(byteArrayOf(0, 0x1D, 0x1B, 0x01, 0x00, 72))
        assertTrue(r is cythen.hyperdrop.device.protocol.GaiaReport.Battery)
        assertEquals(72, (r as cythen.hyperdrop.device.protocol.GaiaReport.Battery).left)
    }

    // ---- Opening-sequence snapshot (official replica chain) ---------------------------

    /** [reported] ids (version 1 each); registrations are REGISTERED unless in [failed]. */
    private fun snapshotOf(
        reported: List<Int>,
        failed: Set<Int> = emptySet(),
        registrationSupported: Boolean = true,
    ): FeatureSnapshot {
        val registration = reported.filter { it != CapabilityProfile.F_BASIC }.associateWith { id ->
            when {
                !registrationSupported -> FeatureRegistration.UNKNOWN
                id in failed -> FeatureRegistration.FAILED
                else -> FeatureRegistration.REGISTERED
            }
        }
        return FeatureSnapshot(
            features = linkedMapOf(*reported.map { it to 1 }.toTypedArray()),
            registration = registration,
            registrationSupported = registrationSupported,
        )
    }

    @Test
    fun `a snapshot closes the capabilities of unreported or refused features only`() {
        val snapshot = snapshotOf(
            reported = listOf(
                CapabilityProfile.F_BASIC,
                CapabilityProfile.F_ANC_V2,
                CapabilityProfile.F_DAC_GAIN,
                CapabilityProfile.F_CODEC_TYPE,
            ),
        )

        val gated = FeatureGate.apply(
            DeviceModels.puddingCaps.toCapabilities(),
            snapshot,
            ancFeatureId = CapabilityProfile.F_ANC_V2,
        )

        // Reported and registered: the declaration stands.
        assertTrue(gated.adaptiveSupported)
        assertEquals(3, gated.ancModes.size)
        assertTrue(gated.gainSupported)
        assertTrue(gated.lhdcSupported)
        // CODEC_TYPE is reported, but the gate never opens an undeclared codec.
        assertFalse(gated.lc3Supported)
        // Not reported: closed, exactly like a plugin the official app never starts.
        assertFalse(gated.ledSupported)
        assertFalse(gated.promptToneSupported)
        assertFalse(gated.promptVolumeSupported)
        assertFalse(gated.dualConnectionSupported)
        assertEquals(BatteryForm.NONE, gated.batteryForm)
        assertFalse(gated.spatialAudioSupported)
    }

    @Test
    fun `a refused registration closes its feature like an unreported one`() {
        val refused = snapshotOf(
            reported = listOf(CapabilityProfile.F_BASIC, CapabilityProfile.F_ANC_V2, CapabilityProfile.F_LED),
            failed = setOf(CapabilityProfile.F_ANC_V2),
        )

        val gated = FeatureGate.apply(DeviceModels.puddingCaps.toCapabilities(), refused, CapabilityProfile.F_ANC_V2)

        assertFalse(gated.adaptiveSupported)
        assertTrue(gated.ancModes.isEmpty())
        assertTrue(gated.ledSupported)
        // The same rule decides whether a status query may be sent.
        assertFalse(FeatureGate.queryAllowed(refused, cythen.hyperdrop.device.protocol.QtilFeature.ANC_V2))
        assertTrue(FeatureGate.queryAllowed(refused, cythen.hyperdrop.device.protocol.QtilFeature.LED))
    }

    @Test
    fun `without any registration answer the reported list alone decides`() {
        val listOnly = snapshotOf(
            reported = listOf(CapabilityProfile.F_BASIC, CapabilityProfile.F_ANC_V2, CapabilityProfile.F_BATTERY),
            registrationSupported = false,
        )
        assertEquals(FeatureRegistration.UNKNOWN, listOnly.registration[CapabilityProfile.F_ANC_V2])

        val gated = FeatureGate.apply(DeviceModels.puddingCaps.toCapabilities(), listOnly, CapabilityProfile.F_ANC_V2)

        assertTrue(gated.adaptiveSupported)
        assertEquals(BatteryForm.TWS_THREE_WAY, gated.batteryForm)
        assertFalse(gated.gainSupported)
        assertTrue(FeatureGate.queryAllowed(listOnly, cythen.hyperdrop.device.protocol.QtilFeature.BATTERY))
        // No snapshot at all (the opening sequence failed): every query is allowed, as before.
        assertTrue(
            FeatureGate.queryAllowed(
                null,
                cythen.hyperdrop.device.protocol.QtilFeature.ONEBRINGTWO,
            ),
        )
    }

    @Test
    fun `the snapshot replaces earlier observations and the user override still wins`() {
        val name = "MOONDROP snapshot gate test"
        try {
            // The legacy page walker once saw DAC_GAIN and LED.
            DeviceRegistry.recordObservedFeatures(
                name,
                setOf(CapabilityProfile.F_DAC_GAIN, CapabilityProfile.F_LED),
            )
            val observed = DeviceRegistry.detectDeviceCapabilities(name)
            assertTrue(observed.gainSupported)
            assertTrue(observed.ledSupported)

            // The opening sequence of the next connection reports LED only.
            DeviceRegistry.recordSupportedFeatures(
                name,
                snapshotOf(listOf(CapabilityProfile.F_BASIC, CapabilityProfile.F_LED)),
            )
            val snapshotView = DeviceRegistry.detectDeviceCapabilities(name)
            assertFalse(snapshotView.gainSupported)
            assertTrue(snapshotView.ledSupported)

            // Every connection replaces the snapshot of the previous one.
            DeviceRegistry.recordSupportedFeatures(name, snapshotOf(listOf(CapabilityProfile.F_BASIC)))
            assertFalse(DeviceRegistry.detectDeviceCapabilities(name).ledSupported)

            // The per-feature user overrides are applied after the gate.
            val forced = DeviceRegistry.detectDeviceCapabilities(
                name,
                adaptiveOverride = ConfigManager.CAPABILITY_OVERRIDE_FORCE_ENABLED,
            )
            assertTrue(forced.adaptiveSupported)

            // Without a snapshot the union of earlier observations is used again.
            DeviceRegistry.clearSupportedFeatures(name)
            assertTrue(DeviceRegistry.detectDeviceCapabilities(name).gainSupported)
            assertNull(DeviceRegistry.supportedFeaturesFor(name))
        } finally {
            DeviceRegistry.clearObservedFeatures(name)
        }
    }

    @Test
    fun `the reported feature list chooses the ANC gate, not the declared model path`() {
        val declared = AncPathKind.ANC_V2

        // A model declared ANC_V2 but reporting only AUDIO_CURATION is gated by 0x08.
        assertEquals(
            AncPathKind.AUDIO_CURATION.feature,
            DeviceRegistry.resolveAncFeatureId(snapshotOf(listOf(CapabilityProfile.F_BASIC, 0x08)), declared),
        )
        assertEquals(
            AncPathKind.ANC_V1.feature,
            DeviceRegistry.resolveAncFeatureId(snapshotOf(listOf(CapabilityProfile.F_BASIC, 0x02)), declared),
        )
        assertEquals(
            AncPathKind.ANC_V2.feature,
            DeviceRegistry.resolveAncFeatureId(
                snapshotOf(listOf(CapabilityProfile.F_BASIC, 0x02, 0x20)),
                AncPathKind.AUDIO_CURATION,
            ),
        )
        // No ANC feature reported: the resolver falls back to the declared path, which is
        // itself unreported and therefore gated off — no reported plugin means no ANC.
        assertEquals(
            declared.feature,
            DeviceRegistry.resolveAncFeatureId(snapshotOf(listOf(CapabilityProfile.F_BASIC)), declared),
        )
    }

    @Test
    fun `the runtime ANC feature is what gates adaptive support in the capability view`() {
        val name = "MOONDROP PUDDING runtime anc gate test"
        try {
            // PUDDING declares ANC_V2; the device reports only AUDIO_CURATION (0x08) and no 0x20.
            DeviceRegistry.recordSupportedFeatures(
                name,
                snapshotOf(listOf(CapabilityProfile.F_BASIC, 0x08)),
            )
            val caps = DeviceRegistry.detectDeviceCapabilities(name)
            // Only AUDIO_CURATION (0x08) is reported: the runtime gate uses 0x08 instead of
            // the declared 0x20, so ANC stays open. The ANC command path follows the same
            // reported feature (see AncPathSelectorTest), so gate and bytes use one authority.
            assertTrue(caps.adaptiveSupported)
            assertTrue(caps.ancModes.isNotEmpty())

            // Report neither ANC feature: no plugin means no ANC capability.
            DeviceRegistry.recordSupportedFeatures(
                name,
                snapshotOf(listOf(CapabilityProfile.F_BASIC)),
            )
            val noAnc = DeviceRegistry.detectDeviceCapabilities(name)
            assertFalse(noAnc.adaptiveSupported)
            assertTrue(noAnc.ancModes.isEmpty())
        } finally {
            DeviceRegistry.clearObservedFeatures(name)
        }
    }
}
