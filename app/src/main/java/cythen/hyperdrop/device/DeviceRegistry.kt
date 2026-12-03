package cythen.hyperdrop.device

import cythen.hyperdrop.config.ConfigManager
import cythen.hyperdrop.device.CapabilityProfile.Companion.OBSERVATION_RULES
import cythen.hyperdrop.device.protocol.AncPathKind
import cythen.hyperdrop.device.protocol.AncPathSelector
import cythen.hyperdrop.pods.AncImplementation

/**
 * Single source of truth for "which device is this, and what can it do".
 *
 * Matching is data-driven via [DeviceModels]: the longest alias that is a substring of the
 * Bluetooth name wins; a MOONDROP-branded name that matches no model falls back to a
 * conservative inferred profile that probes capabilities on connect (layer-2 fallback);
 * anything else falls back to [StandardBluetoothProfile], which claims no capabilities.
 *
 * Runtime observation (GET_SUPPORTED_FEATURES) may OPEN capabilities that the factory
 * declaration left closed, but never closes a declared one — see [resolveCapabilities].
 * Observations are cached per device name so the UI reflects them even before the next
 * query cycle. The declaration is a hint, not authority: the official app does not keep a
 * per-model command table, it builds plugins only for the features the earbud reports.
 *
 * The opening sequence of the latest connection (negotiate, feature list, notification
 * registration) yields a [FeatureSnapshot] that works as a ceiling: the official app only
 * drives a feature the earbud reported and whose registration succeeded, so a capability
 * whose feature is missing or refused is closed. See [FeatureGate]. Which ANC GAIA feature
 * is used for that gate is itself chosen at runtime from the snapshot (see
 * [resolveAncFeatureId]), not from the model's declared path. The user's per-feature
 * overrides are always applied last.
 *
 * Adding a MOONDROP model = one entry in [DeviceModels.models]. No change needed in
 * pods/, hook/ or ui/.
 */
object DeviceRegistry {

    /** Registered real models (verified + protocol-inferred). */
    val registeredProfiles: List<DeviceProfile> = DeviceModels.models

    /** Conservative fallback for a non-MOONDROP device. */
    val fallbackProfile: DeviceProfile = StandardBluetoothProfile

    /** Per-device feature ids observed from GET_SUPPORTED_FEATURES at runtime. */
    private val observedFeatures = HashMap<String, Set<Int>>()

    /**
     * Per-device codecs proven at runtime by an answer to their per-codec GET. The
     * GET_SUPPORTED_FEATURES list only says "codec control exists" (feature 16) and
     * cannot tell LC3/LDAC/LHDC apart. A per-codec GET *answer* (0x21 0x01/0x02/0x05)
     * proves the codec exists; the value carried in the answer is the current switch
     * state (ON/OFF), not support — a device reports state 0 for a codec it has but
     * has switched off. Only no answer / an ERROR means the codec is absent.
     *
     * Observation opens a capability on an inferred model, never closes a declared one.
     */
    enum class ObservedCodec { LC3, LDAC, LHDC }

    private val observedCodecs = HashMap<String, Set<ObservedCodec>>()

    /**
     * Per-device result of the opening sequence of the latest connection (reported feature
     * list + registration outcomes). Unlike [observedFeatures] it is replaced on every
     * connection, because it describes the earbud as it answered this time.
     */
    private val supportedFeatures = HashMap<String, FeatureSnapshot>()

    /** Normalised key so the writer (session) and reader (UI) always agree. */
    private fun featureKey(deviceName: String): String = DeviceModels.normalize(deviceName)

    fun profileFor(name: String?): DeviceProfile =
        DeviceModels.match(name) ?: fallbackProfile

    /** True when a concrete model (verified or inferred MOONDROP) owns this name. */
    fun isSupported(name: String?): Boolean =
        name != null && DeviceModels.match(name) != null

    /** Lookup by stable id, for IPC payloads that carry a device id. */
    fun profileById(id: String): DeviceProfile =
        registeredProfiles.firstOrNull { it.id == id } ?: fallbackProfile

    /**
     * Record features reported by the device and keep only the union — observation can
     * accumulate but never retract a feature within a session.
     */
    fun recordObservedFeatures(deviceName: String, features: Set<Int>) {
        val key = featureKey(deviceName)
        val current = observedFeatures[key].orEmpty()
        observedFeatures[key] = current + features
    }

    /**
     * Store what the opening sequence of a connection reported. Replaces the previous
     * snapshot of the same device; while one exists it is the gate for the capabilities it
     * governs (see [FeatureGate]).
     */
    fun recordSupportedFeatures(deviceName: String, snapshot: FeatureSnapshot) {
        supportedFeatures[featureKey(deviceName)] = snapshot
    }

    fun supportedFeaturesFor(deviceName: String): FeatureSnapshot? = supportedFeatures[featureKey(deviceName)]

    /** Feature ids accumulated by GET_SUPPORTED_FEATURES outside the opening sequence. */
    fun observedFeaturesFor(deviceName: String): Set<Int> = observedFeatures[featureKey(deviceName)].orEmpty()

    /** Forget the opening-sequence result, e.g. when a later connection could not obtain one. */
    fun clearSupportedFeatures(deviceName: String) {
        supportedFeatures.remove(featureKey(deviceName))
    }

    fun clearObservedFeatures(deviceName: String) {
        val key = featureKey(deviceName)
        observedFeatures.remove(key)
        observedCodecs.remove(key)
        supportedFeatures.remove(key)
    }

    /**
     * Record that the device answered a per-codec GET for [deviceName]. [answered] means
     * the GET produced a real answer — the value's ON/OFF is only the current switch
     * state, NOT whether the codec exists: any answer — including state 0/OFF — proves
     * support, so a codec that is present but currently switched off still gets its
     * switch. No answer / ERROR means absent.
     *
     * A verified profile's codec set was confirmed on a real unit and is final; it must
     * declare codecs explicitly in its archive and ignores observation. This keeps the
     * LHDC-only PUDDING from showing LC3/LDAC just because its firmware answers those
     * GETs. Inferred and unknown models learn codecs from these answers.
     *
     * Observations accumulate for the session; they never close a declared codec.
     */
    fun recordObservedCodec(deviceName: String, codec: ObservedCodec, answered: Boolean) {
        if (!answered) return
        if (profileFor(deviceName).verified) return
        val key = featureKey(deviceName)
        observedCodecs[key] = observedCodecs[key].orEmpty() + codec
    }

    /** Whether this device's control profile asks for GET_SUPPORTED_FEATURES on connect. */
    fun shouldProbeOnConnect(name: String?): Boolean = profileFor(name).controlProfile.probeOnConnect

    /**
     * Apply observed features to a declared capability view. Two-state semantics:
     * a declared capability stays authoritative; each observed feature opens the
     * capability it governs. Never closes anything.
     *
     * A verified model is exempt: its archive was confirmed on real hardware and is
     * final, so a reported feature must not open a capability the archive deliberately
     * left off (e.g. Ultrasonic reports ONEBRINGTWO 0x14 but its official app exposes no
     * dual-device UI). Observation teaches inferred/unknown models only. Codecs already
     * follow the same rule in [recordObservedCodec].
     */
    internal fun resolveCapabilities(
        declared: DeviceCapabilities,
        features: Set<Int>,
        verified: Boolean = false,
    ): DeviceCapabilities {
        if (features.isEmpty() || verified) return declared
        var result = declared
        OBSERVATION_RULES.forEach { rule ->
            if (features.contains(rule.featureId)) result = rule.open(result)
        }
        return result
    }

    /**
     * Which ANC feature the reported feature list actually exposes.
     *
     * The official app never reads a per-model ANC path table: it builds a plugin for each
     * reported QTIL feature, so the feature list of this connection is the authority. The
     * tie-break when several ANC features are reported follows the real-device-verified
     * ancPathFrom priority in docs/HEADSET_CONNECTION_REFERENCE.md: AUDIO_CURATION (0x08)
     * > ANC_V2 (0x20) > ANC_V1 (0x02); if none is reported, fall back to the declared path
     * — which, being unreported, is gated off, matching the official app (no reported ANC
     * plugin means no ANC capability).
     */
    internal fun resolveAncFeatureId(snapshot: FeatureSnapshot, declaredPath: AncPathKind): Int =
        AncPathSelector.select(snapshot, declaredPath).feature

    /**
     * Capabilities for [deviceName]: factory declaration + runtime observation, limited
     * by the latest opening-sequence snapshot when there is one, + the per-feature user
     * overrides applied on top (they always win).
     */
    fun detectDeviceCapabilities(
        deviceName: String,
        adaptiveOverride: Int = ConfigManager.CAPABILITY_OVERRIDE_AUTO,
        spatialAudioOverride: Int = ConfigManager.CAPABILITY_OVERRIDE_AUTO,
        spatialSoundSwitchOverride: Int = ConfigManager.CAPABILITY_OVERRIDE_AUTO,
        ancImplementationOverride: Int = ConfigManager.CAPABILITY_OVERRIDE_AUTO,
    ): DeviceCapabilities {
        val profile = profileFor(deviceName)
        val declared = profile.capabilities
        val key = featureKey(deviceName)
        // With an opening-sequence snapshot the feature list of that connection is the
        // observation; without one the accumulated union of earlier GET answers is used.
        val snapshot = supportedFeatures[key]
        val observed = snapshot?.features?.keys ?: observedFeatures[key].orEmpty()
        val base = resolveCapabilities(declared, observed, profile.verified)
        val codecs = observedCodecs[key].orEmpty()
        // Any answered codec GET opens exactly that codec; never closes a declared one.
        // [recordObservedCodec] already dropped non-answers and ignored verified models.
        val withCodecs = base.copy(
            lc3Supported = base.lc3Supported || codecs.contains(ObservedCodec.LC3),
            ldacSupported = base.ldacSupported || codecs.contains(ObservedCodec.LDAC),
            lhdcSupported = base.lhdcSupported || codecs.contains(ObservedCodec.LHDC),
        )
        // The official app only starts a plugin for a reported, successfully registered
        // feature; mirror that as a ceiling before the user's overrides are applied.
        val gated = if (snapshot != null) {
            val ancFeatureId = resolveAncFeatureId(snapshot, profile.controlProfile.ancPath)
            FeatureGate.apply(withCodecs, snapshot, ancFeatureId)
        } else {
            withCodecs
        }
        return gated.copy(
            adaptiveSupported = resolveCapability(adaptiveOverride, gated.adaptiveSupported),
            spatialAudioSupported = resolveCapability(spatialAudioOverride, gated.spatialAudioSupported),
            spatialSoundSwitchSupported = resolveCapability(spatialSoundSwitchOverride, gated.spatialSoundSwitchSupported),
            ancImplementation = resolveAncImplementation(ancImplementationOverride, gated.ancImplementation),
        )
    }

    private fun resolveCapability(override: Int, autoDetected: Boolean): Boolean = when (override) {
        ConfigManager.CAPABILITY_OVERRIDE_FORCE_ENABLED -> true
        ConfigManager.CAPABILITY_OVERRIDE_FORCE_DISABLED -> false
        else -> autoDetected
    }

    private fun resolveAncImplementation(
        override: Int,
        autoDetected: AncImplementation,
    ): AncImplementation = when (override) {
        ConfigManager.CAPABILITY_OVERRIDE_FORCE_ENABLED -> AncImplementation.COMPATIBLE
        ConfigManager.CAPABILITY_OVERRIDE_FORCE_DISABLED -> AncImplementation.STANDARD
        else -> autoDetected
    }
}
