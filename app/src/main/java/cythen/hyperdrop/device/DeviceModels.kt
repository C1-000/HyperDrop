package cythen.hyperdrop.device

import cythen.hyperdrop.R
import cythen.hyperdrop.device.protocol.AncPathKind
import cythen.hyperdrop.pods.AncImplementation
import cythen.hyperdrop.pods.NoiseControlMode
import cythen.hyperdrop.pods.isNoiseCancellation

/** How a model talks to the earbuds. Only RFCOMM/GAIA v4 is implemented in this build. */
enum class PodTransport { BLE_GAIA, RFCOMM_GAIA, BLE_SRC_9ECA }

/**
 * Data-driven [DeviceProfile]: identity/matching/image metadata plus references to two
 * reusable archives — a [CapabilityProfile] and a [ControlProfile]. Models sharing a wire
 * mapping share one control profile; models sharing a capability declaration share one
 * capability profile. See MiuixMoondrop's "capability-first" design.
 */
data class DeviceProfileSpec(
    override val id: String,
    override val displayName: String,
    override val aliases: List<String>,
    override val verified: Boolean,
    override val imageKey: String,
    override val transports: List<PodTransport>,
    override val capabilityProfile: CapabilityProfile,
    override val controlProfile: ControlProfile,
) : DeviceProfile {
    override fun matches(name: String?): Boolean = DeviceModels.nameMatches(name, aliases)
}

/**
 * Central model registry ("机型档案" table): one declarative record per model,
 * alias-based matching, a verified/inferred flag, and a conservative probe fallback.
 *
 * Verified records are real-hardware models whose ANC/gain/LED/spatial mapping comes from
 * FxxkMoondrop (MoonEar) real-device logs — the seven MoonEar-verified models (PUDDING,
 * Golden Ages [1979] / [2], Space Travel 2 [Ultra], U.C.T.S, MOCA) plus MIRAGE (PUDDING's
 * linked variant). Every other record is protocol-inferred (best-effort GAIA constants,
 * silent degrade).
 */
object DeviceModels {

    // ---- Shared wire descriptors ---------------------------------------------------

    private fun labelFor(mode: NoiseControlMode): Int = when (mode) {
        NoiseControlMode.OFF -> R.string.off
        NoiseControlMode.NOISE_CANCELLATION -> R.string.noise_cancellation_title
        NoiseControlMode.TRANSPARENCY -> R.string.transparency_title
        NoiseControlMode.ADAPTIVE -> R.string.pudding_anc_adaptive
        NoiseControlMode.NOISE_CANCELLATION_SMART -> R.string.pudding_anc_wind
        else -> R.string.noise_cancellation_title
    }

    private fun uiStatus(mode: NoiseControlMode): Int = when (mode) {
        NoiseControlMode.OFF -> 1
        NoiseControlMode.NOISE_CANCELLATION -> 2
        NoiseControlMode.TRANSPARENCY -> 3
        NoiseControlMode.ADAPTIVE -> 4
        NoiseControlMode.NOISE_CANCELLATION_SMART -> 5
        NoiseControlMode.NOISE_CANCELLATION_LIGHT -> 6
        NoiseControlMode.NOISE_CANCELLATION_MEDIUM -> 7
        NoiseControlMode.NOISE_CANCELLATION_DEEP -> 8
    }

    /** setMap indexed by uiStatus 1..8; getMap indexed by reported value. */
    private fun ancMaps(
        pairs: List<Pair<NoiseControlMode, Int>>,
        getSequential: Boolean = false,
    ): Pair<IntArray, IntArray> {
        val setMap = IntArray(9) { -1 }
        val getMap = IntArray(16) { -1 }
        pairs.forEachIndexed { index, (mode, wire) ->
            val ui = uiStatus(mode)
            if (ui in 1..8) setMap[ui] = wire
            val getWire = if (getSequential) index else wire
            if (getWire in 0..15) getMap[getWire] = ui
        }
        return setMap to getMap
    }

    private fun ancOptions(
        modes: List<NoiseControlMode>,
        basicLabelRes: Int? = null,
    ) = modes.map { mode ->
        val label = if (mode == NoiseControlMode.NOISE_CANCELLATION && basicLabelRes != null) {
            basicLabelRes
        } else {
            labelFor(mode)
        }
        AncModeOption(mode, label)
    }

    private val ac3Pairs = listOf(
        NoiseControlMode.OFF to 1,
        NoiseControlMode.NOISE_CANCELLATION to 2,
        NoiseControlMode.TRANSPARENCY to 4,
    )
    private val ac4Pairs = listOf(
        NoiseControlMode.OFF to 1,
        NoiseControlMode.NOISE_CANCELLATION to 2,
        NoiseControlMode.TRANSPARENCY to 4,
        NoiseControlMode.NOISE_CANCELLATION_SMART to 3,
    )

    private val gainIdentity = intArrayOf(0, 1, 2)
    private val gainReversed = intArrayOf(2, 1, 0)

    /**
     * MOONDROP EDGE 2 wire values (verified on the real unit 2026-12-03, upstream fork
     * p90rushb666/HyperDrop): SET and GET share one value space — 0=off, 1=basic NC,
     * 2=transparency, 3=wind reduction, 4=adaptive NC. Edge 2's GET_CURRENT_MODE returns
     * the SET wire value itself, never a 0-based index, so its getMap must NOT be sequential.
     */
    private val edgeAncPairs = listOf(
        NoiseControlMode.OFF to 0,
        NoiseControlMode.NOISE_CANCELLATION to 1,
        NoiseControlMode.TRANSPARENCY to 2,
        NoiseControlMode.ADAPTIVE to 4,
        NoiseControlMode.NOISE_CANCELLATION_SMART to 3,
    )
    // Gain labels are localised by the UI from string resources; do not bake English here.
    private val gainLabels = emptyList<String>()

    // ---- Shared archive caches (deduplicated by wire/flag signature) ---------------

    private val controlCache = LinkedHashMap<String, ControlProfile>()
    private val capCache = LinkedHashMap<String, CapabilityProfile>()

    private fun genericControl(
        path: AncPathKind,
        setMap: IntArray,
        getMap: IntArray,
        gainMap: IntArray,
    ): ControlProfile {
        val sig = "${path}|${setMap.joinToString(",")}|${getMap.joinToString(",")}|${gainMap.joinToString(",")}"
        return controlCache.getOrPut(sig) {
            ControlProfile.generic("generic_${controlCache.size}", path, setMap, getMap, gainMap)
        }
    }

    private fun inferredCapability(
        modes: List<AncModeOption>,
        spatial: Boolean,
        headTracking: Boolean,
        gain: Boolean,
        led: Boolean,
        promptTone: Boolean,
        lhdc: Boolean,
        dualConnection: Boolean,
        batteryForm: BatteryForm,
        ldac: Boolean = false,
        lc3: Boolean = false,
    ): CapabilityProfile {
        val sig = listOf(
            modes.joinToString(",") { "${it.mode.name}/${it.labelRes}" }, spatial, headTracking, gain, led,
            promptTone, lhdc, lc3, ldac, dualConnection, batteryForm.name,
        ).joinToString("|")
        return capCache.getOrPut(sig) {
            CapabilityProfile(
                key = "inferred_${capCache.size}",
                adaptiveSupported = false,
                spatialAudioSupported = spatial,
                spatialSoundSwitchSupported = spatial,
                ancImplementation = AncImplementation.STANDARD,
                ancModes = modes,
                gainSupported = gain,
                gainLabels = if (gain) gainLabels else emptyList(),
                ledSupported = led,
                headTrackingSupported = headTracking,
                promptToneSupported = promptTone,
                promptVolumeSupported = promptTone,
                lhdcSupported = lhdc,
                lc3Supported = lc3,
                ldacSupported = ldac,
                dualConnectionSupported = dualConnection,
                batteryForm = batteryForm,
            )
        }
    }

    // ---- Verified archives ---------------------------------------------------------

    /** PUDDING's declared capability ceiling (shared verbatim by MIRAGE). */
    val puddingCaps = CapabilityProfile(
        key = "pudding",
        adaptiveSupported = true,
        ancImplementation = AncImplementation.STANDARD,
        ancModes = listOf(
            AncModeOption(NoiseControlMode.NOISE_CANCELLATION, R.string.pudding_anc_basic),
            AncModeOption(NoiseControlMode.ADAPTIVE, R.string.pudding_anc_adaptive),
            AncModeOption(NoiseControlMode.NOISE_CANCELLATION_SMART, R.string.pudding_anc_wind),
        ),
        gainSupported = true,
        gainLabels = gainLabels,
        ledSupported = true,
        promptToneSupported = true,
        promptVolumeSupported = true,
        lhdcSupported = true,
        dualConnectionSupported = true,
        batteryForm = BatteryForm.TWS_THREE_WAY,
    )

    val pudding = DeviceProfileSpec(
        id = "pudding",
        displayName = "MOONDROP PUDDING",
        aliases = listOf("pudding", "布丁"),
        verified = true,
        imageKey = "moondrop_pudding",
        transports = listOf(PodTransport.RFCOMM_GAIA),
        capabilityProfile = puddingCaps,
        controlProfile = ControlProfile.PUDDING,
    )

    /** Mirage (海市蜃楼) — the PUDDING-linked variant; reuses both archives verbatim. */
    val mirage = DeviceProfileSpec(
        id = "mirage",
        displayName = "MOONDROP MIRAGE",
        aliases = listOf("mirage", "海市蜃楼"),
        verified = true,
        imageKey = "moondrop_mirage",
        transports = listOf(PodTransport.RFCOMM_GAIA),
        capabilityProfile = puddingCaps,
        controlProfile = ControlProfile.PUDDING,
    )

    /** MOONDROP Xiangxiang (想想) — shares PUDDING's verified archives verbatim. */
    val xiangxiang = DeviceProfileSpec(
        id = "moondrop_xiangxiang",
        displayName = "MOONDROP XIANGXIANG",
        aliases = listOf("xiangxiang", "想想", "moondropxiangxiang"),
        verified = true,
        imageKey = "moondrop_xiangxiang",
        transports = listOf(PodTransport.RFCOMM_GAIA),
        capabilityProfile = puddingCaps,
        controlProfile = ControlProfile.PUDDING,
    )

    /** Endless Summer (无尽夏日) — shares PUDDING's verified archives verbatim. */
    val endlessSummer = DeviceProfileSpec(
        id = "endless_summer",
        displayName = "ENDLESS SUMMER",
        aliases = listOf("endlesssummer", "endless summer", "无尽夏日"),
        verified = true,
        imageKey = "endless_summer",
        transports = listOf(PodTransport.RFCOMM_GAIA),
        capabilityProfile = puddingCaps,
        controlProfile = ControlProfile.PUDDING,
    )

    // ---- Inferred model factory ----------------------------------------------------

    private fun inferred(
        id: String,
        displayName: String,
        aliases: List<String>,
        imageKey: String = id,
        // ANC levels come ONLY from the archive: GET_SUPPORTED_FEATURES cannot enumerate
        // them (it only says an ANC plugin exists). Default to the conservative three-state
        // set; models with real-device evidence for a wind-noise level pass ac4Pairs explicitly.
        pairs: List<Pair<NoiseControlMode, Int>> = ac3Pairs,
        path: AncPathKind = AncPathKind.AUDIO_CURATION,
        gain: IntArray? = null,
        led: Boolean = false,
        spatial: Boolean = false,
        headTracking: Boolean = false,
        promptTone: Boolean = false,
        lhdc: Boolean = false,
        dualConnection: Boolean = false,
        batteryForm: BatteryForm = BatteryForm.TWS_THREE_WAY,
        ldac: Boolean = false,
        lc3: Boolean = false,
        verified: Boolean = false,
        /**
         * True when GET_CURRENT_MODE reports a 0-based list index instead of the SET wire
         * value. Defaults to the existing behaviour for every model; EDGE 2 passes false
         * because its GET returns the wire value itself (0..4), so a sequential map would
         * swap 自适应/抗风噪 on the receive path.
         */
        getSequential: Boolean = path == AncPathKind.AUDIO_CURATION,
        /** Dedicated label for the basic-NC strength tab; null keeps the shared generic label. */
        basicLabelRes: Int? = null,
    ): DeviceProfileSpec {
        val (setMap, getMap) = ancMaps(pairs, getSequential = getSequential)
        val control = genericControl(path, setMap, getMap, gain ?: gainIdentity)
        // ancModes drives the geometry-only "ANC strength" tab. It must list ONLY the
        // noise-cancellation flavours (like PUDDING's basic/adaptive/wind), never OFF or
        // TRANSPARENCY — those two are controlled by the top three buttons. The full
        // `pairs` (including OFF/TRANSPARENCY) still feed the wire setMap/getMap above.
        val ancFlavours = pairs.map { it.first }.filter { it.isNoiseCancellation() }
        val caps = inferredCapability(
            modes = ancOptions(ancFlavours, basicLabelRes = basicLabelRes),
            spatial = spatial,
            headTracking = headTracking,
            gain = gain != null,
            led = led,
            promptTone = promptTone,
            lhdc = lhdc,
            dualConnection = dualConnection,
            batteryForm = batteryForm,
            ldac = ldac,
            lc3 = lc3,
        )
        return DeviceProfileSpec(
            id = id,
            displayName = displayName,
            aliases = aliases,
            verified = verified,
            imageKey = imageKey,
            transports = listOf(PodTransport.RFCOMM_GAIA),
            capabilityProfile = caps,
            controlProfile = control,
        )
    }

    /** Conservative declaration for a model with no real-hardware evidence. */
    private val conservativeCaps: CapabilityProfile
        get() = inferredCapability(
            modes = ancOptions(ac3Pairs.map { it.first }.filter { it.isNoiseCancellation() }),
            spatial = false, headTracking = false, gain = false, led = false,
            promptTone = false, lhdc = false, dualConnection = false,
            batteryForm = BatteryForm.TWS_THREE_WAY,
        )

    /**
     * MOONDROP Pill family — open-fit (OWS) earpieces, NOT classic TWS earbuds.
     * Protocol facts from HyperEars real-device capture (firmware 1.6.0) and HyperPILL:
     * no ANC, no spatial/LED, identity gain map, prompt tone + volume, dual-device
     * connection, and left + right battery cells with NO charging case. ZZZ-ANGELS-OWS is
     * the same hardware family (Pill is its base model) and shares both archives verbatim.
     */
    val pillCaps = CapabilityProfile(
        key = "pill",
        ancModes = emptyList(),
        gainSupported = true,
        gainLabels = gainLabels,
        promptToneSupported = true,
        promptVolumeSupported = true,
        dualConnectionSupported = true,
        batteryForm = BatteryForm.TWS_TWO_WAY,
    )

    /** Pill-family profile: shares [pillCaps] capability + [ControlProfile.PILL] control. */
    private fun pillProfile(
        id: String,
        displayName: String,
        aliases: List<String>,
        imageKey: String,
    ) = DeviceProfileSpec(
        id = id,
        displayName = displayName,
        aliases = aliases,
        verified = true,
        imageKey = imageKey,
        transports = listOf(PodTransport.RFCOMM_GAIA),
        capabilityProfile = pillCaps,
        controlProfile = ControlProfile.PILL,
    )

    /**
     * MOONDROP Robin (知更鸟) — real-device protocol from HyperEars, cross-checked against the
     * official app. Three ANC states (off / noise-cancellation / transparency) over the
     * AudioCuration path, left + right battery only (no case), plus gain, LDAC/LC3 codecs and
     * dual connection. A single noise-cancellation strength is exposed so the ANC card renders
     * its three mode buttons without a strength picker.
     */
    val robinCaps = CapabilityProfile(
        key = "robin",
        // Three states (off/ANC/transparency) but no adaptive tier: keep adaptiveSupported
        // false so the MiLink cycle is [ANC, transparency, off] with no mode 4.
        adaptiveSupported = false,
        ancModes = listOf(AncModeOption(NoiseControlMode.NOISE_CANCELLATION, R.string.noise_cancellation_title)),
        gainSupported = true,
        lc3Supported = true,
        ldacSupported = true,
        dualConnectionSupported = true,
        batteryForm = BatteryForm.TWS_TWO_WAY,
    )

    /** Robin profile: shares [robinCaps] capability + [ControlProfile.ROBIN] control. */
    private val robin = DeviceProfileSpec(
        id = "robins",
        displayName = "Robin's Earphones",
        aliases = listOf("robins", "robin", "robin's earphones", "知更鸟"),
        verified = true,
        imageKey = "robin_s_earphones",
        transports = listOf(PodTransport.RFCOMM_GAIA),
        capabilityProfile = robinCaps,
        controlProfile = ControlProfile.ROBIN,
    )

    // ---- Model catalogue ------------------------------------------------------------

    /**
     * MOONDROP EDGE 2 — real-unit verified wire map (2026-12-03, upstream fork
     * p90rushb666/HyperDrop): five-state ANC, reversed gain, GET_CURRENT_MODE returns the
     * SET wire value itself. Everything else stays closed until a runtime report opens it.
     */
    val edge2: DeviceProfileSpec = inferred(
        "edge2", "MOONDROP EDGE 2", listOf("edge2", "edgeii"), "moondrop_edge_2",
        pairs = edgeAncPairs, gain = gainReversed, batteryForm = BatteryForm.SINGLE_DEVICE,
        getSequential = false, basicLabelRes = R.string.pudding_anc_basic,
    )

    val models: List<DeviceProfile> = listOf(
        pudding,
        mirage,
        xiangxiang,
        endlessSummer,
        // One-piece / headband / neckband models: only main art is bundled → single battery.
        inferred("bianca_stigmata", "BIANCA:STIGMATA", listOf("biancastigmata", "bianca", "stigmata"), "bianca_stigmata", batteryForm = BatteryForm.SINGLE_DEVICE),
        inferred("h_i_d_e_404_klukai", "H.I.D.E.404_Klukai", listOf("404klukai", "klukai"), "h_i_d_e_404_klukai"),
        // MOONDROP Pill family (HyperPILL): open-fit single-ear OWS sharing the Pill archives.
        pillProfile("laplace_oba", "LAPLACE-OBA-Ⅱ", listOf("laplaceoba", "laplace"), "laplace_oba"),
        // MoonEar real-device verified (DC_PROFILES): equal gain [0,1,2] + LED, no spatial.
        inferred("me_163_komet_moca", "Me 163 Komet MOCA", listOf("me163kometmoca", "komet"), "me_163_komet_moca", gain = gainIdentity, led = true, verified = true),
        inferred("alice", "MOONDROP Alice", listOf("alice"), "moondrop_alice"),
        inferred("moondrop_dots", "MOONDROP Dots", listOf("MOONDROP Dots"), "moondrop_dots"),
        inferred("edge", "MOONDROP EDGE", listOf("edge"), "moondrop_edge", pairs = ac3Pairs, gain = gainIdentity, batteryForm = BatteryForm.SINGLE_DEVICE),
        edge2,
        inferred("moondrop_evo_2", "Moondrop EVO 2", listOf("Moondrop EVO 2"), "moondrop_evo_2"),
        // MoonEar real-device verified: AudioCuration 4-gang [1,2,4,3]/[0,1,2,3] including
        // a wind-noise level (ac4Pairs), reversed gain, no LED. Both 梦回 (Golden Ages)
        // and 梦回2 (GA2) expose LC3 + LDAC codecs. 梦回2 additionally has spatial audio
        // (per real-device feedback; the earlier removal was based on a misread).
        inferred("golden_ages", "MOONDROP Golden Ages", listOf("goldenages"), "moondrop_golden_ages", pairs = ac4Pairs, gain = gainReversed, lc3 = true, ldac = true, verified = true),
        inferred("golden_ages_2", "MOONDROP Golden Ages 2", listOf("goldenages2", "ga2", "goldenagesii"), "moondrop_golden_ages_2", pairs = ac4Pairs, gain = gainReversed, promptTone = true, lc3 = true, ldac = true, spatial = true, verified = true),
        inferred("moondrop_littlewhite", "MOONDROP littlewhite", listOf("littlewhite"), "moondrop_littlewhite", batteryForm = BatteryForm.SINGLE_DEVICE),
        inferred("moondrop_mm3a", "MOONDROP MM3A", listOf("MOONDROP MM3A"), "moondrop_mm3a"),
        inferred("maca", "MOONDROP MACA", listOf("maca"), "moondrop_moca", lhdc = true, spatial = true),
        inferred("moondrop_moon_travel", "MOONDROP MOON TRAVEL", listOf("moontravel", "travel"), "moondrop_moon_travel"),
        inferred("nekocake", "MOONDROP NEKOCAKE", listOf("nekocake", "neko"), "moondrop_nekocake", lhdc = true),
        inferred("moondrop_nekocake_acht_acht_limited", "Moondrop Nekocake Acht Acht Limited", listOf("nekocakeachtacht", "nekocake"), "moondrop_nekocake_acht_acht_limited"),
        inferred("moondrop_nekocake_qbz_191", "Moondrop Nekocake QBZ-191", listOf("nekocakeqbz191", "nekocake"), "moondrop_nekocake_qbz_191"),
        pillProfile("pills", "MOONDROP PILLS", listOf("pills", "pill", "moondroppill"), "moondrop_pill"),
        inferred("moondrop_punishing_gray_raven", "Moondrop PUNISHING;GRAY RAVEN IOS", listOf("punishinggrayraven", "punishing", "raven"), "moondrop_punishing_gray_raven"),
        inferred("space_travel", "MOONDROP Space Travel", listOf("spacetravel"), "moondrop_space_travel"),
        inferred("sparks", "MOONDROP SPARKS", listOf("sparks"), "moondrop_sparks"),
        inferred("moondrop_sparxie", "MOONDROP Sparxie", listOf("sparxie"), "moondrop_sparxie"),
        inferred("moondrop_susanoo_tws", "Moondrop SUSANOO TWS IOS", listOf("susanoo"), "moondrop_susanoo_tws"),
        inferred("moondrop_the_garden", "MOONDROP The Garden", listOf("garden"), "moondrop_the_garden"),
        // MoonEar real-device verified: open-fit, hardware has NO ANC (use pairs with no modes).
        inferred("moondrop_u_c_t_s", "Moondrop U.C.T.S.", listOf("Moondrop U.C.T.S."), "moondrop_u_c_t_s", pairs = emptyList(), verified = true),
        // Real-device verified (2026-12-03 log, v1.2.2fix1): reported AUDIO_CURATION(0x08),
        // DAC_GAIN(0x0F), CODEC_TYPE(0x10), BATTERY(0x0D), ONEBRINGTWO(0x14). Battery answers
        // only two cells [1,2] (no case). LDAC and LC3 are both supported — user-confirmed on the
        // real unit; the log's LDAC OFF is just its state at capture time, not absence of the codec.
        // Both are declared explicitly because verified models ignore runtime codec observation.
        // ONEBRINGTWO(0x14) is reported and answered but the official app exposes NO dual-device
        // feature for this model, so dualConnection stays off (a reported feature alone is not
        // proof the user-facing capability exists — see the codec rule). Keep ANC at the
        // conservative three-state set, no case column, no LHDC (never answered).
        inferred(
            "moondrop_ultrasonic", "MOONDROP Ultrasonic", listOf("ultrasonic"), "moondrop_ultrasonic",
            gain = gainIdentity, lc3 = true, ldac = true,
            batteryForm = BatteryForm.TWS_TWO_WAY, verified = true,
        ),
        inferred("voyager", "MOONDROP VOYAGER", listOf("voyager"), "moondrop_voyager", batteryForm = BatteryForm.SINGLE_DEVICE),
        inferred("moondrop_x_yasuno_kiyono", "MOONDROP x YASUNO KIYONO", listOf("yasunokiyono", "yasuno", "kiyono"), "moondrop_x_yasuno_kiyono"),
        inferred("nicole_reeyn", "Nicole Reeyn", listOf("nicolereeyn", "nicole", "reeyn"), "nicole_reeyn", batteryForm = BatteryForm.SINGLE_DEVICE),
        pillProfile("pandaer_open_air_pill", "PANDAER Open Air Pill", listOf("pandaeropenairpill", "openairpill"), "pandaer_open_air_pill"),
        inferred("pandaer_space_travel_2", "PANDAER Space Travel 2", listOf("spacetravel", "space", "travel"), "pandaer_space_travel_2"),
        pillProfile("pill_gotoh_hitori", "Pill Gotoh Hitori", listOf("pillgotohhitori", "gotoh", "hitori"), "pill_gotoh_hitori"),
        pillProfile("pill_ijichi_nijika", "Pill Ijichi Nijika", listOf("pillijichinijika", "ijichi", "nijika"), "pill_ijichi_nijika"),
        pillProfile("pill_kita_ikuyo", "Pill Kita Ikuyo", listOf("pillkitaikuyo", "kitaikuyo", "ikuyo"), "pill_kita_ikuyo"),
        pillProfile("pill_yamada_ryo", "Pill Yamada Ryo", listOf("pillyamadaryo", "yamada", "ryo"), "pill_yamada_ryo"),
        inferred("punishing_gray_raven", "PUNISHING:GRAY RAVEN", listOf("punishinggrayraven", "punishing", "raven"), "punishing_gray_raven"),
        robin,
        // Singer Headphone: only box art bundled; protocol-inferred generic GAIA profile.
        inferred("singer_headphone", "SINGER HEADPHONE", listOf("singerheadphone", "singer"), "singer_headphone", batteryForm = BatteryForm.SINGLE_DEVICE),
        inferred("space_force", "Space Force", listOf("spaceforce", "space", "force"), "space_force"),
        // MoonEar real-device verified: AudioCuration 4-gang [1,2,4,3]/[0,1,2,3] (default),
        // reversed gain, no spatial/LED (2026-09-01 two-way measured data in MoonEar).
        // User-corrected 2026-11-22: display name "Space Travel 2"; real hardware supports
        // prompt tone + dual-device connection, and has NO codec (LHDC/LC3/LDAC) settings.
        inferred(
            "space_travel_2", "Space Travel 2", listOf("spacetravel2", "st2"), "space_travel_2",
            gain = gainReversed, promptTone = true, dualConnection = true,
            verified = true, batteryForm = BatteryForm.TWS_TWO_WAY,
        ),
        // Space Travel 2 Ultra: real name "Space Travel 2 Ultra", real-device verified.
        // 2026-12-03 log 220630 confirms AUDIO_CURATION ANC, reversed gain, prompt tone,
        // dual device, two battery cells [1,2] -> TWS_TWO_WAY, and LDAC: GET 20 02 answers
        // 21 02 00 (LDAC present, state OFF at capture), while LHDC 20 05 and LC3 20 01
        // are never answered. As a verified model its codec set is declared explicitly in
        // the archive; a runtime OFF state is not itself evidence of a codec.
        inferred(
            "space_travel_2_ultra", "Space Travel 2 Ultra",
            listOf("spacetravel2ultra"), "space_travel_2_ultra",
            gain = gainReversed, promptTone = true, dualConnection = true, ldac = true,
            verified = true, batteryForm = BatteryForm.TWS_TWO_WAY,
        ),
        inferred("susanoo_tws", "SUSANOO TWS", listOf("susanoo"), "susanoo_tws"),
        // ZZZ-ANGELS-OWS (A-Z 联名耳夹) is the same hardware family as Pill (its base model);
        // HyperEars confirms both share one GAIA subset. Reuses the Pill archives verbatim.
        pillProfile("zzz_angels_ows", "ZZZ-ANGELS-OWS", listOf("zzzangelsows", "angels"), "zzz_angels_ows"),
    )

    val byAlias: List<Pair<String, DeviceProfile>> = models
        .flatMap { model -> model.aliases.map { normalize(it) to model } }
        .sortedByDescending { it.first.length }

    /**
     * Layer-2 fallback: a MOONDROP-branded name with no matching model archive.
     * Uses [ControlProfile.PROBE_FALLBACK] (probe on connect, then conservative commands).
     */
    val fallback = DeviceProfileSpec(
        id = "fallback",
        displayName = "MOONDROP (inferred)",
        aliases = emptyList(),
        verified = false,
        imageKey = "default",
        transports = listOf(PodTransport.RFCOMM_GAIA),
        capabilityProfile = conservativeCaps,
        controlProfile = ControlProfile.PROBE_FALLBACK,
    )

    fun normalize(name: String?): String = name.orEmpty().lowercase()
        .replace("-", "").replace("_", "").replace(" ", "")

    internal fun nameMatches(name: String?, aliases: List<String>): Boolean {
        val n = normalize(name)
        if (n.isEmpty()) return false
        return aliases.any { alias -> n.contains(normalize(alias)) }
    }

    /** Alias-first, then layer-2 fallback for MOONDROP-branded names. */
    fun match(name: String?): DeviceProfile? {
        val n = normalize(name)
        if (n.isEmpty()) return null
        byAlias.firstOrNull { (alias, _) -> n.contains(alias) }?.let { return it.second }
        if (n.contains("moondrop") || n.contains("水月雨")) return fallback
        return null
    }

    fun isMoondropName(name: String?): Boolean {
        val n = normalize(name)
        return n.contains("moondrop") || n.contains("水月雨")
    }
}
