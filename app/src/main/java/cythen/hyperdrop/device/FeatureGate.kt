package cythen.hyperdrop.device

import cythen.hyperdrop.device.protocol.QtilFeature

/**
 * Applies one connection's [FeatureSnapshot] as a ceiling on the capability view.
 *
 * The official app only starts a plugin for a feature the earbud reported and whose
 * REGISTER_NOTIFICATION was acknowledged. [apply] mirrors that: a feature that is absent
 * from the list, or whose registration failed, closes exactly the capabilities it governs.
 * It never opens anything — opening is the job of the runtime observation rules — and the
 * user's per-feature overrides are applied after it, so a forced capability still wins.
 *
 * Head tracking and the ANC implementation are not gated here: the official app derives
 * the ANC implementation from the reported feature list (see
 * [DeviceRegistry.resolveAncFeatureId]), while head tracking is a UI-level choice with no
 * separate GAIA feature to gate.
 */
internal object FeatureGate {

    fun apply(caps: DeviceCapabilities, snapshot: FeatureSnapshot, ancFeatureId: Int): DeviceCapabilities {
        var result = caps
        if (!snapshot.isUsable(ancFeatureId)) {
            result = result.copy(adaptiveSupported = false, ancModes = emptyList())
        }
        if (!snapshot.isUsable(QtilFeature.SPATIAL_AUDIO)) {
            result = result.copy(spatialAudioSupported = false, spatialSoundSwitchSupported = false)
        }
        if (!snapshot.isUsable(QtilFeature.VOICE)) {
            result = result.copy(promptToneSupported = false, promptVolumeSupported = false)
        }
        if (!snapshot.isUsable(QtilFeature.DAC_GAIN)) result = result.copy(gainSupported = false)
        if (!snapshot.isUsable(QtilFeature.LED)) result = result.copy(ledSupported = false)
        if (!snapshot.isUsable(QtilFeature.ONEBRINGTWO)) result = result.copy(dualConnectionSupported = false)
        if (!snapshot.isUsable(QtilFeature.CODEC_TYPE)) {
            result = result.copy(lhdcSupported = false, lc3Supported = false, ldacSupported = false)
        }
        if (!snapshot.isUsable(QtilFeature.BATTERY)) result = result.copy(batteryForm = BatteryForm.NONE)
        return result
    }

    /**
     * Whether a status query of [feature] may be sent. Without a snapshot (the opening
     * sequence failed or was skipped) every query is allowed, exactly as before.
     */
    fun queryAllowed(snapshot: FeatureSnapshot?, feature: QtilFeature): Boolean =
        snapshot == null || snapshot.isUsable(feature)
}
