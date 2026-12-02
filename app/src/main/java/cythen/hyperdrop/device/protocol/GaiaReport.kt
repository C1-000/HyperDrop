package cythen.hyperdrop.device.protocol

/**
 * Typed interpretation of one received GAIA payload.
 *
 * A [GaiaCommandTable] turns model-specific response bytes into one of these reports; the
 * session layer only ever sees semantics, never raw vendor bytes.
 */
sealed interface GaiaReport {
    /** Noise-control mode changed (or was reported). [uiStatus] is the HyperOS status index. */
    data class AncMode(val uiStatus: Int, val wire: Int) : GaiaReport

    /** Battery levels, each null when that component was not reported / out of range. */
    data class Battery(val left: Int?, val right: Int?, val case: Int?) : GaiaReport

    data class GainLevel(val uiValue: Int, val wire: Int) : GaiaReport

    data class LedEnabled(val enabled: Boolean) : GaiaReport

    /** Spatial audio on/off report (QTIL feature 0x12 SPATIAL_AUDIO). */
    data class SpatialAudio(val enabled: Boolean) : GaiaReport

    /** Head-tracking on/off report (QTIL feature 0x12 SPATIAL_AUDIO). */
    data class HeadTracking(val enabled: Boolean) : GaiaReport

    /** Voice-prompt configuration ([enabled], [volume] 0..100, [index]). */
    data class VoiceConfig(val enabled: Boolean, val volume: Int, val index: Int) : GaiaReport

    /** LHDC codec toggle report (feature 0x10). */
    data class Lhdc(val enabled: Boolean) : GaiaReport

    /** LC3 codec toggle report (feature 0x10). */
    data class Lc3(val enabled: Boolean) : GaiaReport

    /** LDAC codec toggle report (feature 0x10). */
    data class Ldac(val enabled: Boolean) : GaiaReport

    /** Dual-connection toggle report (feature 0x14). */
    data class DualConnection(val enabled: Boolean) : GaiaReport

    /**
     * One page of GET_SUPPORTED_FEATURES, decoded from (featureId, version) byte
     * pairs — NOT from a bitmask. [hasMore] mirrors the device's "more pages" flag;
     * when true the session issues GET_SUPPORTED_FEATURES_NEXT to accumulate the rest.
     * [versions] keeps the version byte of every reported id (official Feature(id, version)).
     */
    data class SupportedFeatures(
        val features: Set<Int>,
        val hasMore: Boolean = false,
        val versions: Map<Int, Int> = emptyMap(),
    ) : GaiaReport

    /**
     * Answer to GET_SUPPORTED_BATTERIES (`00 1D 1B 00 <id>...`): the battery ids the device can report.
     * The official client only asks for levels of these ids; HyperDrop tables hardcode them per model.
     */
    data class SupportedBatteries(val ids: List<Int>) : GaiaReport

    /**
     * ERROR-type packet (`type = 3`). [status] is the framework error code of
     * V3ErrorStatus (1 FEATURE_NOT_SUPPORTED, 2 COMMAND_NOT_SUPPORTED, …, 0xFF feature-specific) or -1 when
     * the device sent no status byte.
     */
    data class Error(val feature: Int, val command: Int, val status: Int) : GaiaReport

    /**
     * GAIA v1 API-version acknowledgement. [apiVersion] is decoded when the payload
     * carries the version bytes, null when only the header arrived.
     */
    data class GaiaNegotiation(val apiVersion: GaiaApiVersion? = null) : GaiaReport

    /** Payload that this command table does not recognise. */
    object Unknown : GaiaReport
}
