package cythen.hyperdrop.device.protocol

import cythen.hyperdrop.device.FeatureSnapshot

/**
 * Pure selection of the ANC GAIA feature that a connection actually exposes.
 *
 * The official app keeps no per-model ANC path table: it builds a plugin for each reported
 * QTIL feature, so the feature list of this connection is the authority for which ANC
 * command family is live — both for the capability gate and for the bytes we send.
 *
 * When more than one ANC feature is reported, the priority follows the project's
 * real-device-verified convention in docs/HEADSET_CONNECTION_REFERENCE.md (ancPathFrom):
 * AUDIO_CURATION (0x08) > ANC_V2 (0x20) > ANC_V1 (0x02). AudioCuration is the newer,
 * superseding family, so it wins when a device exposes both. Real devices normally report
 * a single family (PUDDING reports only 0x20), so this tie-break does not change verified
 * bytes. With no snapshot the model's declared path is used.
 *
 * If no ANC feature is reported the declared path is returned; because it is then absent
 * from the snapshot the gate closes ANC and no ANC command is sent — matching the official
 * app, where no reported ANC plugin means no ANC capability.
 */
object AncPathSelector {
    fun select(snapshot: FeatureSnapshot?, declared: AncPathKind): AncPathKind {
        if (snapshot == null) return declared
        val reported = snapshot.features.keys
        return when {
            reported.contains(AncPathKind.AUDIO_CURATION.feature) -> AncPathKind.AUDIO_CURATION
            reported.contains(AncPathKind.ANC_V2.feature) -> AncPathKind.ANC_V2
            reported.contains(AncPathKind.ANC_V1.feature) -> AncPathKind.ANC_V1
            else -> declared
        }
    }
}
