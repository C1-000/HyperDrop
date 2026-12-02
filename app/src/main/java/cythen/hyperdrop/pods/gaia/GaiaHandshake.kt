package cythen.hyperdrop.pods.gaia

import cythen.hyperdrop.device.FeatureRegistration
import cythen.hyperdrop.device.FeatureSnapshot
import cythen.hyperdrop.device.protocol.GaiaApiVersion
import cythen.hyperdrop.device.protocol.GaiaPacket
import cythen.hyperdrop.device.protocol.GaiaPacketType
import cythen.hyperdrop.device.protocol.GaiaResponses
import cythen.hyperdrop.device.protocol.QtilFeature

/**
 * Opening sequence of a GAIA connection, in the order the official app runs it:
 *
 *  1. NEGOTIATE — `00 0A 03 00` in a version-1 frame (V2ApiVersionFetcher). The answer
 *     carries the GAIA API version; only API major 3 makes the official client start the
 *     QTIL v3 vendor (V3Vendor.onStarted requires 3), anything else is refused here too.
 *  2. DISCOVER — GET_SUPPORTED_FEATURES, then GET_SUPPORTED_FEATURES_NEXT while the earbud
 *     says `hasMore` (FeaturesFetcher). The answer is a list of `featureId, version` pairs.
 *     Without the BASIC feature the official client publishes NOT_SUPPORTED and stops.
 *  3. ACTIVATE — REGISTER_NOTIFICATION for every reported feature that is driven here, all
 *     packets back-to-back (QTILV3Vendor.startPlugin, 20 ms apart), then the
 *     acknowledgements are collected until the last per-feature deadline (V3BasicPlugin
 *     uses 2000 ms per registration).
 *
 * The machine is pure: no threads, sockets or clocks. Time is injected through the `nowMs`
 * arguments, the caller transmits the returned [Output.Send] packets, and a timeout is
 * delivered through [onTimeout] once [waitMs] has reached zero.
 */
class GaiaHandshake(
    private val negotiateRequest: ByteArray = NEGOTIATE_REQUEST,
    private val negotiateTimeoutMs: Long = NEGOTIATE_TIMEOUT_MS,
    private val discoverTimeoutMs: Long = DISCOVER_TIMEOUT_MS,
    private val registerTimeoutMs: Long = REGISTER_TIMEOUT_MS,
    private val activationBudgetMs: Long = ACTIVATION_BUDGET_MS,
    private val maxPages: Int = MAX_PAGES,
    private val featuresToRegister: Collection<Int> = FEATURES_TO_REGISTER,
) {
    enum class State { IDLE, NEGOTIATE, DISCOVER, ACTIVATE, DONE }

    sealed interface Output {
        /** A command to transmit in a frame of the given protocol version. */
        data class Send(val payload: ByteArray, val version: Int, val reason: String) : Output

        /** Diagnostic text; the caller logs it. */
        data class Note(val message: String) : Output

        /** The earbud answered every step; [snapshot] is what this connection reported. */
        data class Complete(
            val apiVersion: GaiaApiVersion,
            val frameVersion: Int,
            val snapshot: FeatureSnapshot,
        ) : Output

        data class Fail(val failure: Failure) : Output
    }

    sealed class Failure {
        /** No GAIA version acknowledgement at all. */
        data object NegotiationTimeout : Failure()

        /** The acknowledgement carried a non-zero status. */
        data class NegotiationStatus(val status: Int) : Failure()

        /** The earbud does not speak GAIA API 3 (V3Vendor is never started by the official app). */
        data class UnsupportedGaiaVersion(val apiVersion: GaiaApiVersion) : Failure()

        data object DiscoveryTimeout : Failure()

        data class DiscoveryError(val status: Int) : Failure()

        /** The feature list arrived without the mandatory BASIC feature. */
        data object BasicMissing : Failure()
    }

    var state: State = State.IDLE
        private set

    private var deadlineMs: Long = Long.MAX_VALUE
    private val reported = LinkedHashMap<Int, Int>()
    private var pagesReceived = 0
    private var truncated = false
    private var apiVersion: GaiaApiVersion? = null
    private var frameVersion: Int = FRAME_VERSION_UNNEGOTIATED

    private val pending = LinkedHashMap<Int, Long>()
    private val registration = LinkedHashMap<Int, FeatureRegistration>()
    private var budgetEndMs: Long = Long.MAX_VALUE
    private var registrationAttempted = false
    private var anyRegistrationAnswered = false

    /** Begin with the version request; every later step is driven by [onPacket] / [onTimeout]. */
    fun start(nowMs: Long): List<Output> {
        check(state == State.IDLE) { "handshake already started" }
        state = State.NEGOTIATE
        deadlineMs = nowMs + negotiateTimeoutMs
        return listOf(Output.Send(negotiateRequest, FRAME_VERSION_UNNEGOTIATED, "gaia version query"))
    }

    /** Milliseconds left until the current step expires, or null once the machine is done. */
    fun waitMs(nowMs: Long): Long? =
        if (state == State.DONE) null else (deadlineMs - nowMs).coerceAtLeast(0L)

    /** Features reported so far, in reported order. For logging only. */
    fun reportedFeatures(): Map<Int, Int> = LinkedHashMap(reported)

    fun onPacket(packet: GaiaPacket, nowMs: Long): List<Output> = when (state) {
        State.NEGOTIATE -> onNegotiation(packet, nowMs)
        State.DISCOVER -> onDiscovery(packet, nowMs)
        State.ACTIVATE -> onRegistration(packet, nowMs)
        else -> emptyList()
    }

    /** [waitMs] reached zero: fail the waiting request, or settle pending registrations. */
    fun onTimeout(nowMs: Long): List<Output> = when (state) {
        State.NEGOTIATE -> failed(Failure.NegotiationTimeout)
        State.DISCOVER -> failed(Failure.DiscoveryTimeout)
        State.ACTIVATE -> onActivationTimeout(nowMs)
        else -> emptyList()
    }

    private fun onNegotiation(packet: GaiaPacket, nowMs: Long): List<Output> {
        val version = GaiaApiVersion.parse(packet) ?: return emptyList()
        apiVersion = version
        if (version.status != GaiaApiVersion.STATUS_SUCCESS) {
            return failed(Failure.NegotiationStatus(version.status))
        }
        if (!version.selectsV3Vendor) return failed(Failure.UnsupportedGaiaVersion(version))
        // The official sender frames later packets with the negotiated protocol version,
        // but only knows versions up to 4 (GaiaSenderWrapper).
        frameVersion = if (version.protocolVersion in FRAME_VERSION_UNNEGOTIATED..FRAME_VERSION_MAX) {
            version.protocolVersion
        } else {
            FRAME_VERSION_UNNEGOTIATED
        }
        state = State.DISCOVER
        deadlineMs = nowMs + discoverTimeoutMs
        return listOf(
            Output.Send(
                basicCommand(CMD_GET_SUPPORTED_FEATURES),
                frameVersion,
                "supported features query",
            ),
        )
    }

    private fun onDiscovery(packet: GaiaPacket, nowMs: Long): List<Output> {
        val page = GaiaResponses.supportedFeatures(packet)
        if (page != null) {
            pagesReceived++
            // A later page overrides an id seen earlier; first-seen order is kept.
            page.versions.forEach { (id, value) -> reported[id] = value }
            page.features.forEach { if (!reported.containsKey(it)) reported[it] = 0 }
            truncated = page.hasMore
            if (page.hasMore && pagesReceived < maxPages) {
                deadlineMs = nowMs + discoverTimeoutMs
                return listOf(
                    Output.Send(
                        basicCommand(CMD_GET_SUPPORTED_FEATURES_NEXT),
                        frameVersion,
                        "supported features page ${pagesReceived + 1}",
                    ),
                )
            }
            if (!reported.containsKey(QtilFeature.BASIC.id)) return failed(Failure.BasicMissing)
            return beginActivation(nowMs)
        }
        val error = GaiaResponses.error(packet)
        if (error != null && error.feature == QtilFeature.BASIC.id &&
            (error.command == CMD_GET_SUPPORTED_FEATURES || error.command == CMD_GET_SUPPORTED_FEATURES_NEXT)
        ) {
            return failed(Failure.DiscoveryError(error.status))
        }
        return emptyList()
    }

    private fun beginActivation(nowMs: Long): List<Output> {
        val targets = reported.keys.filter { it in featuresToRegister }
        if (targets.isEmpty()) return completed()
        state = State.ACTIVATE
        registrationAttempted = true
        budgetEndMs = nowMs + activationBudgetMs
        targets.forEachIndexed { index, id ->
            registration[id] = FeatureRegistration.UNKNOWN
            // The runner transmits the packets 20 ms apart, like the official plugin starts.
            pending[id] = nowMs + index * REGISTRATION_SPACING_MS + registerTimeoutMs
        }
        refreshActivationDeadline()
        val unknownIds = reported.keys.filter { QtilFeature.fromId(it) == null }
        val outputs = ArrayList<Output>(targets.size + 1)
        if (unknownIds.isNotEmpty()) {
            outputs += Output.Note("feature ids outside the official QTILFeature list: ${hex(unknownIds)}")
        }
        targets.forEach { id ->
            outputs += Output.Send(
                GaiaPacket.encode(
                    GaiaPacket.VENDOR_QTIL_V3,
                    QtilFeature.BASIC.id,
                    GaiaPacketType.COMMAND,
                    CMD_REGISTER_NOTIFICATION,
                    byteArrayOf(id.toByte()),
                ),
                frameVersion,
                "register notification ${hex(id)}",
            )
        }
        return outputs
    }

    private fun onRegistration(packet: GaiaPacket, nowMs: Long): List<Output> {
        if (packet.vendor != GaiaPacket.VENDOR_QTIL_V3 || packet.feature != QtilFeature.BASIC.id) {
            return emptyList()
        }
        val outputs = mutableListOf<Output>()
        when {
            packet.type == GaiaPacketType.RESPONSE && packet.command == CMD_REGISTER_NOTIFICATION -> {
                // With BASIC version >= 2 the answer names the feature (V3BasicPlugin
                // .getFeatureFromNotificationPackets); older firmware answers without it.
                val echoed = packet.data.firstOrNull()?.toInt()?.and(0xFF)
                val target = when {
                    echoed != null && pending.containsKey(echoed) -> echoed
                    packet.data.isEmpty() && pending.size == 1 -> pending.keys.first()
                    else -> null
                }
                if (target == null) {
                    val detail = if (echoed != null) "feature ${hex(echoed)}" else "an empty payload"
                    outputs += Output.Note("registration acknowledged with $detail, which is not pending")
                } else {
                    settle(target, FeatureRegistration.REGISTERED, outputs)
                }
            }

            packet.type == GaiaPacketType.ERROR && packet.command == CMD_REGISTER_NOTIFICATION -> {
                val status = packet.data.firstOrNull()?.toInt()?.and(0xFF) ?: -1
                if (pending.size == 1) {
                    val id = pending.keys.first()
                    settle(id, FeatureRegistration.FAILED, outputs, ", error status 0x%02X".format(status))
                } else {
                    // An ERROR does not echo the request. With several registrations in
                    // flight the deadlines settle which one it belonged to.
                    outputs += Output.Note(
                        "registration error status 0x%02X while ${pending.size} registrations are pending".format(status),
                    )
                }
            }
        }
        if (state == State.ACTIVATE && pending.isEmpty()) outputs += completed()
        return outputs
    }

    private fun onActivationTimeout(nowMs: Long): List<Output> {
        val outputs = mutableListOf<Output>()
        if (!anyRegistrationAnswered) {
            // Not one acknowledgement: the earbud does not implement command 0x07. The
            // reported list alone decides what is usable (no feature is closed).
            pending.keys.forEach { registration[it] = FeatureRegistration.UNKNOWN }
            pending.clear()
            outputs += Output.Note("no registration acknowledged; gating by the reported list only")
            return outputs + completed()
        }
        val overdue = pending.filterValues { it <= nowMs || nowMs >= budgetEndMs }.keys.toList()
        overdue.forEach { id ->
            pending.remove(id)
            registration[id] = FeatureRegistration.FAILED
            outputs += Output.Note("register notification ${hex(id)} -> FAILED, no answer before its deadline")
        }
        if (pending.isEmpty()) return outputs + completed()
        refreshActivationDeadline()
        return outputs
    }

    private fun settle(id: Int, outcome: FeatureRegistration, outputs: MutableList<Output>, detail: String = "") {
        pending.remove(id)
        registration[id] = outcome
        anyRegistrationAnswered = true
        outputs += Output.Note("register notification ${hex(id)} -> $outcome$detail")
        refreshActivationDeadline()
    }

    private fun refreshActivationDeadline() {
        deadlineMs = if (pending.isEmpty()) Long.MAX_VALUE else minOf(pending.values.max(), budgetEndMs)
    }

    private fun completed(): List<Output> {
        state = State.DONE
        return listOf(
            Output.Complete(
                apiVersion = checkNotNull(apiVersion) { "activation before negotiation" },
                frameVersion = frameVersion,
                snapshot = FeatureSnapshot(
                    features = LinkedHashMap(reported),
                    registration = LinkedHashMap(registration),
                    registrationSupported = !registrationAttempted || anyRegistrationAnswered,
                    truncated = truncated,
                ),
            ),
        )
    }

    private fun failed(failure: Failure): List<Output> {
        state = State.DONE
        return listOf(Output.Fail(failure))
    }

    private fun basicCommand(command: Int): ByteArray =
        GaiaPacket.encode(GaiaPacket.VENDOR_QTIL_V3, QtilFeature.BASIC.id, GaiaPacketType.COMMAND, command)

    private fun hex(ids: Collection<Int>): String = ids.joinToString(" ") { hex(it) }

    private fun hex(id: Int): String = "0x%02X".format(id)

    companion object {
        /** V3Plugin.getDefaultTimeout(): every default send waits 10 s. */
        const val NEGOTIATE_TIMEOUT_MS = 10_000L
        const val DISCOVER_TIMEOUT_MS = 10_000L

        /** V3BasicPlugin.registerNotification passes an explicit 2000 ms timeout. */
        const val REGISTER_TIMEOUT_MS = 2_000L

        /** Upper bound for the whole activation step; an engineering value. */
        const val ACTIVATION_BUDGET_MS = 4_000L

        /** QTILV3Vendor.startPlugin sleeps 20 ms between plugins. */
        const val REGISTRATION_SPACING_MS = 20L

        /** Guards against firmware that keeps answering `hasMore`. */
        const val MAX_PAGES = 8

        /** GET_API_VERSION of the v1/v2 plugin family: vendor 0x000A, command 0x300. */
        val NEGOTIATE_REQUEST: ByteArray = byteArrayOf(0x00, 0x0A, 0x03, 0x00)

        /**
         * The reported features HyperDrop registers, i.e. the ones it drives afterwards:
         * ANC (0x02), AUDIO_CURATION (0x08), BATTERY (0x0D), VOICE (0x0E), DAC_GAIN (0x0F),
         * CODEC_TYPE (0x10), SPATIAL_AUDIO (0x12), LED (0x13), ONEBRINGTWO (0x14), ANC_V2 (0x20).
         * BASIC is never registered; the official client registers exactly the features it
         * has a plugin for.
         */
        val FEATURES_TO_REGISTER: Set<Int> = setOf(
            QtilFeature.ANC.id,
            QtilFeature.AUDIO_CURATION.id,
            QtilFeature.BATTERY.id,
            QtilFeature.VOICE.id,
            QtilFeature.DAC_GAIN.id,
            QtilFeature.CODEC_TYPE.id,
            QtilFeature.SPATIAL_AUDIO.id,
            QtilFeature.LED.id,
            QtilFeature.ONEBRINGTWO.id,
            QtilFeature.ANC_V2.id,
        )

        /** V3BasicPlugin$COMMANDS.V1_GET_SUPPORTED_FEATURES */
        const val CMD_GET_SUPPORTED_FEATURES = 0x01

        /** V3BasicPlugin$COMMANDS.V1_GET_SUPPORTED_FEATURES_NEXT */
        const val CMD_GET_SUPPORTED_FEATURES_NEXT = 0x02

        /** V3BasicPlugin$COMMANDS.V1_REGISTER_NOTIFICATION */
        const val CMD_REGISTER_NOTIFICATION = 0x07

        private const val FRAME_VERSION_UNNEGOTIATED = 1
        private const val FRAME_VERSION_MAX = 4
    }
}
