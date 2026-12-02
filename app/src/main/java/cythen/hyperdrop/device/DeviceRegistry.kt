package cythen.hyperdrop.device

import cythen.hyperdrop.config.ConfigManager
import cythen.hyperdrop.device.CapabilityProfile.Companion.OBSERVATION_RULES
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
 * declaration left closed, but never closes a declared one — the declaration is
 * authoritative on conflict. See [resolveCapabilities]. Observations are cached per
 * device name so the UI reflects them even before the next query cycle.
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
     * Per-device codecs proven at runtime by a codec-state report that said ON. The
     * GET_SUPPORTED_FEATURES list only says "codec control exists" (feature 16) and
     * cannot tell LC3/LDAC/LHDC apart, and a per-codec GET answers 0 both for a codec
     * the device has switched off and for a codec it does not have at all — so only an
     * ON state is evidence (see [recordObservedCodec]). Observation opens a capability
     * on an inferred model, never closes a declared one.
     */
    enum class ObservedCodec { LC3, LDAC, LHDC }

    private val observedCodecs = HashMap<String, Set<ObservedCodec>>()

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

    fun clearObservedFeatures(deviceName: String) {
        val key = featureKey(deviceName)
        observedFeatures.remove(key)
        observedCodecs.remove(key)
    }

    /**
     * Record a codec-state report for [deviceName]. Two rules keep a codec switch from
     * appearing on hardware that does not have the codec:
     *
     * 1. Only an ON state ([enabled]) is evidence. A state of 0 is ambiguous, and taking
     *    it as support showed LC3 / LDAC switches on the LHDC-only PUDDING, whose firmware
     *    answers those GETs as well.
     * 2. A verified profile's codec set was confirmed on a real unit and is final. Only
     *    inferred and unknown models learn codecs from observation, because firmware may
     *    also answer ON for a codec the hardware lacks.
     *
     * Observations accumulate for the session; they never close a declared codec.
     */
    fun recordObservedCodec(deviceName: String, codec: ObservedCodec, enabled: Boolean) {
        if (!enabled) return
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
     */
    internal fun resolveCapabilities(
        declared: DeviceCapabilities,
        features: Set<Int>,
    ): DeviceCapabilities {
        if (features.isEmpty()) return declared
        var result = declared
        OBSERVATION_RULES.forEach { rule ->
            if (features.contains(rule.featureId)) result = rule.open(result)
        }
        return result
    }

    /**
     * Capabilities for [deviceName]: factory declaration + runtime observation + the
     * per-feature user overrides applied on top.
     */
    fun detectDeviceCapabilities(
        deviceName: String,
        adaptiveOverride: Int = ConfigManager.CAPABILITY_OVERRIDE_AUTO,
        spatialAudioOverride: Int = ConfigManager.CAPABILITY_OVERRIDE_AUTO,
        spatialSoundSwitchOverride: Int = ConfigManager.CAPABILITY_OVERRIDE_AUTO,
        ancImplementationOverride: Int = ConfigManager.CAPABILITY_OVERRIDE_AUTO,
    ): DeviceCapabilities {
        val declared = profileFor(deviceName).capabilities
        val key = featureKey(deviceName)
        val observed = observedFeatures[key].orEmpty()
        val base = resolveCapabilities(declared, observed)
        val codecs = observedCodecs[key].orEmpty()
        // A confirmed ON codec report opens exactly that codec; never closes a declared one.
        // [recordObservedCodec] already dropped OFF reports and verified models.
        val withCodecs = base.copy(
            lc3Supported = base.lc3Supported || codecs.contains(ObservedCodec.LC3),
            ldacSupported = base.ldacSupported || codecs.contains(ObservedCodec.LDAC),
            lhdcSupported = base.lhdcSupported || codecs.contains(ObservedCodec.LHDC),
        )
        return withCodecs.copy(
            adaptiveSupported = resolveCapability(adaptiveOverride, base.adaptiveSupported),
            spatialAudioSupported = resolveCapability(spatialAudioOverride, base.spatialAudioSupported),
            spatialSoundSwitchSupported = resolveCapability(spatialSoundSwitchOverride, base.spatialSoundSwitchSupported),
            ancImplementation = resolveAncImplementation(ancImplementationOverride, base.ancImplementation),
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
