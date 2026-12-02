package cythen.hyperdrop.device

import android.content.Intent

/**
 * The earbuds are talked to in the bluetooth process ([cythen.hyperdrop.pods.DeviceSession]),
 * while the UI renders capabilities in the app process. Each process has its own
 * [DeviceRegistry], so what a connection reported travels with every
 * ACTION_PODS_CONNECTION_STATE_CHANGED broadcast and is replayed on ACTION_PODS_UI_INIT.
 */
object FeatureSnapshotExtras {
    /** Feature ids in reported order. */
    const val FEATURES = "supported_features"

    /** Version of the feature at the same index of [FEATURES]. */
    const val VERSIONS = "feature_versions"

    /** Ids whose REGISTER_NOTIFICATION was refused or never answered, although others were. */
    const val UNAVAILABLE = "unavailable_features"

    /** False when the earbud did not acknowledge any registration; the list alone gates. */
    const val REGISTRATION_SUPPORTED = "registration_supported"

    /** True for the complete result of the opening sequence; false for a single page seen
     *  outside of it, which can only open capabilities. */
    const val COMPLETE = "features_complete"
}

/** What a connection-state broadcast says about the features of the earbud. */
sealed interface FeatureBroadcast {
    /** The opening sequence finished; the snapshot describes the earbud as it answered now. */
    data class Complete(val snapshot: FeatureSnapshot) : FeatureBroadcast

    /** One feature page arrived outside the opening sequence; union it with what is known. */
    data class Observed(val features: Set<Int>) : FeatureBroadcast
}

/** Store [snapshot] as extras; [complete] false stores the bare id list of the legacy walker. */
fun Intent.putFeatureSnapshot(snapshot: FeatureSnapshot, complete: Boolean = true) {
    val ids = snapshot.features.keys.toIntArray()
    putExtra(FeatureSnapshotExtras.FEATURES, ids)
    putExtra(FeatureSnapshotExtras.COMPLETE, complete)
    if (!complete) return
    putExtra(FeatureSnapshotExtras.VERSIONS, snapshot.features.values.toIntArray())
    putExtra(
        FeatureSnapshotExtras.UNAVAILABLE,
        snapshot.registration.filterValues { it == FeatureRegistration.FAILED }.keys.toIntArray(),
    )
    putExtra(FeatureSnapshotExtras.REGISTRATION_SUPPORTED, snapshot.registrationSupported)
}

/** Store the ids of one feature page (legacy walker) so the reader can open capabilities. */
fun Intent.putObservedFeatures(features: Set<Int>) {
    putExtra(FeatureSnapshotExtras.FEATURES, features.toIntArray())
    putExtra(FeatureSnapshotExtras.COMPLETE, false)
}

/** Read what the sender stored, or null when the broadcast carried no feature list. */
fun Intent.featureBroadcast(): FeatureBroadcast? {
    val ids = getIntArrayExtra(FeatureSnapshotExtras.FEATURES) ?: return null
    if (!getBooleanExtra(FeatureSnapshotExtras.COMPLETE, false)) {
        return FeatureBroadcast.Observed(ids.toSet())
    }
    val versions = getIntArrayExtra(FeatureSnapshotExtras.VERSIONS)
    val unavailable = getIntArrayExtra(FeatureSnapshotExtras.UNAVAILABLE)?.toSet().orEmpty()
    val registrationSupported = getBooleanExtra(FeatureSnapshotExtras.REGISTRATION_SUPPORTED, true)
    return FeatureBroadcast.Complete(
        FeatureSnapshot(
            features = LinkedHashMap<Int, Int>().apply {
                ids.forEachIndexed { index, id -> put(id, versions?.getOrNull(index) ?: 0) }
            },
            registration = buildMap {
                ids.forEach { id ->
                    put(id, if (id in unavailable) FeatureRegistration.FAILED else FeatureRegistration.REGISTERED)
                }
            },
            registrationSupported = registrationSupported,
        ),
    )
}
