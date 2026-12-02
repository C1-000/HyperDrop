package cythen.hyperdrop.device

import cythen.hyperdrop.device.protocol.QtilFeature

/**
 * Outcome of the activation step the official app runs for every feature it has a plugin
 * for: `00 1D 00 07 <featureId>` (REGISTER_NOTIFICATION), one packet per feature.
 */
enum class FeatureRegistration {
    /** The earbud answered the registration with a RESPONSE. */
    REGISTERED,

    /** The earbud answered with an ERROR, or stayed silent after answering other registrations. */
    FAILED,

    /** Never registered: not a feature HyperDrop drives, or the earbud ignored the step entirely. */
    UNKNOWN,
}

/**
 * What one connection reported about the earbud's QTIL feature list and its registrations.
 *
 * The official app never keeps a per-model command table: after the GAIA version
 * negotiation it asks the earbud which QTIL features it implements
 * (GET_SUPPORTED_FEATURES, answered as `featureId, version` pairs) and only then builds
 * the plugins for the features that were reported. A feature that was not reported is
 * not available, whatever the model is supposed to have.
 *
 * A snapshot always belongs to the latest connection and replaces the previous one.
 */
data class FeatureSnapshot(
    /** QTIL feature id -> reported version, in the order the earbud listed them. */
    val features: Map<Int, Int>,
    /** Registration outcome of every feature HyperDrop tried to activate. */
    val registration: Map<Int, FeatureRegistration> = emptyMap(),
    /**
     * False when the earbud did not answer a single registration, i.e. it does not
     * implement command 0x07. The reported list alone then decides what is usable.
     */
    val registrationSupported: Boolean = true,
    /** True when the page cap stopped discovery while the earbud still had more to report. */
    val truncated: Boolean = false,
) {
    fun isReported(feature: QtilFeature): Boolean = features.containsKey(feature.id)

    /**
     * Gate shared by the capability view and the status queries: a feature is usable when
     * it was reported and its registration did not fail.
     */
    fun isUsable(feature: QtilFeature): Boolean = isUsable(feature.id)

    fun isUsable(featureId: Int): Boolean =
        features.containsKey(featureId) && registration[featureId] != FeatureRegistration.FAILED
}
