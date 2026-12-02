package cythen.hyperdrop.pods

import cythen.hyperdrop.device.FeatureRegistration
import cythen.hyperdrop.device.protocol.GaiaApiVersion
import cythen.hyperdrop.device.protocol.GaiaPacket
import cythen.hyperdrop.device.protocol.QtilFeature
import cythen.hyperdrop.pods.gaia.GaiaHandshake
import cythen.hyperdrop.pods.gaia.GaiaHandshakeRunner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * The opening sequence against a scripted earbud. Wire bytes come from the official client's
 * command constants (V3BasicPlugin$COMMANDS, FeaturesFetcher$COMMANDS) and from the RX
 * capture in `_logs2`.
 */
class GaiaHandshakeTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun rx(vararg values: Int): GaiaPacket =
        GaiaPacket.decode(bytes(*values)) ?: error("fixture is not a GAIA packet")

    private fun hex(packet: ByteArray): String =
        packet.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    private fun sends(outputs: List<GaiaHandshake.Output>) =
        outputs.filterIsInstance<GaiaHandshake.Output.Send>()

    private fun sent(outputs: List<GaiaHandshake.Output>, index: Int) = sends(outputs)[index]

    private fun notes(outputs: List<GaiaHandshake.Output>) =
        outputs.filterIsInstance<GaiaHandshake.Output.Note>().map { it.message }

    private fun terminal(outputs: List<GaiaHandshake.Output>) = outputs.last()

    private fun fail(outputs: List<GaiaHandshake.Output>) = terminal(outputs) as GaiaHandshake.Output.Fail

    private fun complete(outputs: List<GaiaHandshake.Output>) =
        terminal(outputs) as GaiaHandshake.Output.Complete

    /** The acknowledgement Pudding really sent: status 0, protocol 4, API 3.1 (`_logs2`). */
    private val puddingApiVersion = rx(0x00, 0x0A, 0x83, 0x00, 0x00, 0x04, 0x03, 0x01)

    /** GET_SUPPORTED_FEATURES answer of feature BASIC: [hasMore] followed by (id, version) pairs. */
    private fun featurePage(command: Int, hasMore: Boolean, vararg idVersion: Int): GaiaPacket =
        rx(0x00, 0x1D, 0x01, command, if (hasMore) 1 else 0, *idVersion)

    /**
     * REGISTER_NOTIFICATION answer of feature BASIC. The type sits in bits 7-8 of the command word:
     * RESPONSE (2) is 0x0107, NOTIFICATION (1) would be 0x0087, ERROR (3) is 0x0187.
     */
    private fun registrationAnswer(featureId: Int) = rx(0x00, 0x1D, 0x01, 0x07, featureId)

    private fun registrationError(status: Int) = rx(0x00, 0x1D, 0x01, 0x87, status)

    /** Negotiate, then deliver one final feature page that reports BASIC and [features] (v1). */
    private fun activate(
        vararg features: Int,
        configure: (GaiaHandshake) -> GaiaHandshake = { it },
    ): Pair<GaiaHandshake, List<GaiaHandshake.Output>> {
        val machine = configure(GaiaHandshake())
        machine.start(0)
        machine.onPacket(puddingApiVersion, 0)
        val page = featurePage(0x01, false, 0x00, 0x01, *features.flatMap { listOf(it, 1) }.toIntArray())
        return machine to machine.onPacket(page, 0)
    }

    // ---- the whole sequence through the runner --------------------------------------------

    @Test
    fun `pudding opening sequence follows the official packet order`() = runBlocking {
        val answers = ArrayDeque<GaiaPacket>()
        answers += puddingApiVersion
        // page 1: hasMore, BASIC v1, BATTERY v2, LED v1, ANC_V2 v1
        answers += featurePage(0x01, true, 0x00, 0x01, 0x0D, 0x02, 0x13, 0x01, 0x20, 0x01)
        // page 2 (last): DAC_GAIN v1, CODEC_TYPE v1
        answers += featurePage(0x02, false, 0x0F, 0x01, 0x10, 0x01)
        // registration acknowledgements, naming the feature, out of order
        listOf(0x20, 0x0D, 0x10, 0x0F, 0x13).forEach { answers += registrationAnswer(it) }

        var now = 0L
        val tx = mutableListOf<String>()
        val versions = mutableListOf<Int>()
        var spacings = 0
        val runner = GaiaHandshakeRunner(
            nowMs = { now },
            awaitPacket = { timeoutMs -> answers.pollFirst() ?: run { now += timeoutMs; null } },
            send = { version, payload, _ ->
                versions += version
                tx += hex(payload)
            },
            spaceSendsMs = {
                spacings++
                now += GaiaHandshake.REGISTRATION_SPACING_MS
            },
        )

        val result = runner.run(GaiaHandshake()) as GaiaHandshake.Output.Complete

        assertEquals(
            listOf(
                "00 0A 03 00", // GET_API_VERSION in a version-1 frame
                "00 1D 00 01", // GET_SUPPORTED_FEATURES
                "00 1D 00 02", // GET_SUPPORTED_FEATURES_NEXT
                "00 1D 00 07 0D", // REGISTER_NOTIFICATION BATTERY, in reported order
                "00 1D 00 07 13", // LED
                "00 1D 00 07 20", // ANC_V2
                "00 1D 00 07 0F", // DAC_GAIN
                "00 1D 00 07 10", // CODEC_TYPE
            ),
            tx,
        )
        assertEquals(listOf(1, 4, 4, 4, 4, 4, 4, 4), versions)
        assertEquals(4, spacings) // between the five registrations only
        assertEquals(4 * 20L, now) // nothing timed out

        assertEquals(GaiaApiVersion(0, 4, 3, 1), result.apiVersion)
        assertEquals(4, result.frameVersion)
        val snapshot = result.snapshot
        assertEquals(listOf(0x00, 0x0D, 0x13, 0x20, 0x0F, 0x10), snapshot.features.keys.toList())
        assertEquals(2, snapshot.features[QtilFeature.BATTERY.id])
        assertTrue(snapshot.registrationSupported)
        assertFalse(snapshot.truncated)
        assertEquals(
            mapOf(
                QtilFeature.BATTERY.id to FeatureRegistration.REGISTERED,
                QtilFeature.LED.id to FeatureRegistration.REGISTERED,
                QtilFeature.ANC_V2.id to FeatureRegistration.REGISTERED,
                QtilFeature.DAC_GAIN.id to FeatureRegistration.REGISTERED,
                QtilFeature.CODEC_TYPE.id to FeatureRegistration.REGISTERED,
            ),
            snapshot.registration.toMap(),
        )
        assertTrue(snapshot.isUsable(QtilFeature.ANC_V2))
        assertFalse(snapshot.isUsable(QtilFeature.VOICE)) // not reported
    }

    @Test
    fun `a silent earbud fails in the negotiation step`() = runBlocking {
        var now = 0L
        val tx = mutableListOf<String>()
        val runner = GaiaHandshakeRunner(
            nowMs = { now },
            awaitPacket = { timeoutMs ->
                now += timeoutMs
                null
            },
            send = { _, payload, _ -> tx += hex(payload) },
        )

        val result = runner.run(GaiaHandshake()) as GaiaHandshake.Output.Fail

        assertTrue(result.failure is GaiaHandshake.Failure.NegotiationTimeout)
        assertEquals(listOf("00 0A 03 00"), tx)
        assertEquals(10_000L, now)
    }

    // ---- negotiation ----------------------------------------------------------------------

    @Test
    fun `negotiation asks for the gaia version in a version 1 frame`() {
        val machine = GaiaHandshake()
        val outputs = machine.start(5)

        assertEquals("00 0A 03 00", hex(sent(outputs, 0).payload))
        assertEquals(1, sent(outputs, 0).version)
        assertEquals(GaiaHandshake.State.NEGOTIATE, machine.state)
        assertEquals(10_000L, machine.waitMs(5))
    }

    @Test
    fun `a non-zero negotiation status fails the handshake`() {
        val machine = GaiaHandshake()
        machine.start(0)

        val failure = fail(machine.onPacket(rx(0x00, 0x0A, 0x83, 0x00, 0x03), 0)).failure

        assertEquals(GaiaHandshake.Failure.NegotiationStatus(3), failure)
        assertNull(machine.waitMs(0))
    }

    @Test
    fun `a gaia api other than major 3 is refused`() {
        val machine = GaiaHandshake()
        machine.start(0)

        val failure = fail(machine.onPacket(rx(0x00, 0x0A, 0x83, 0x00, 0x00, 0x04, 0x02, 0x05), 0)).failure

        assertEquals(GaiaHandshake.Failure.UnsupportedGaiaVersion(GaiaApiVersion(0, 4, 2, 5)), failure)
    }

    @Test
    fun `the frame version follows the negotiated protocol version up to 4`() {
        val protocol3 = GaiaHandshake()
        protocol3.start(0)
        protocol3.onPacket(rx(0x00, 0x0A, 0x83, 0x00, 0x00, 0x03, 0x03, 0x01), 0)
        val discovery = protocol3.onPacket(featurePage(0x01, false, 0x00, 0x01, 0x0D, 0x01), 0)
        assertEquals("00 1D 00 07 0D", hex(sent(discovery, 0).payload))
        assertEquals(3, sent(discovery, 0).version)

        val protocol9 = GaiaHandshake()
        protocol9.start(0)
        val unknown = protocol9.onPacket(rx(0x00, 0x0A, 0x83, 0x00, 0x00, 0x09, 0x03, 0x01), 0)
        assertEquals("00 1D 00 01", hex(sent(unknown, 0).payload))
        assertEquals(1, sent(unknown, 0).version)
    }

    @Test
    fun `unrelated packets do not end the negotiation`() {
        val machine = GaiaHandshake()
        machine.start(0)

        assertTrue(machine.onPacket(featurePage(0x01, false, 0x00, 0x01), 0).isEmpty())
        assertTrue(machine.onPacket(rx(0x00, 0x0A, 0x03, 0x00), 0).isEmpty()) // an echo of the request

        assertEquals(GaiaHandshake.State.NEGOTIATE, machine.state)
    }

    // ---- discovery ------------------------------------------------------------------------

    @Test
    fun `feature pages are requested while hasMore is set and merged in reported order`() {
        val machine = GaiaHandshake()
        machine.start(0)
        val discovery = machine.onPacket(puddingApiVersion, 0)
        assertEquals("00 1D 00 01", hex(sent(discovery, 0).payload))
        assertEquals(10_000L, machine.waitMs(0))

        val next = machine.onPacket(featurePage(0x01, true, 0x00, 0x01, 0x0D, 0x02, 0x20, 0x01), 10)
        assertEquals("00 1D 00 02", hex(sent(next, 0).payload))
        assertEquals(10_000L, machine.waitMs(10))

        // the last page repeats ANC_V2 with a newer version and adds DAC_GAIN
        val activation = machine.onPacket(featurePage(0x02, false, 0x20, 0x05, 0x0F, 0x01), 20)
        assertEquals(
            listOf("00 1D 00 07 0D", "00 1D 00 07 20", "00 1D 00 07 0F"),
            sends(activation).map { hex(it.payload) },
        )
        val reported = machine.reportedFeatures()
        assertEquals(listOf(0x00, 0x0D, 0x20, 0x0F), reported.keys.toList())
        assertEquals(5, reported[QtilFeature.ANC_V2.id])
        assertEquals(2, reported[QtilFeature.BATTERY.id])
    }

    @Test
    fun `a feature list without BASIC fails`() {
        val machine = GaiaHandshake()
        machine.start(0)
        machine.onPacket(puddingApiVersion, 0)

        val failure = fail(machine.onPacket(featurePage(0x01, false, 0x0D, 0x02), 0)).failure

        assertTrue(failure is GaiaHandshake.Failure.BasicMissing)
    }

    @Test
    fun `a discovery error and a discovery timeout fail the handshake`() {
        val machine = GaiaHandshake()
        machine.start(0)
        machine.onPacket(puddingApiVersion, 0)
        assertEquals(
            GaiaHandshake.Failure.DiscoveryError(2),
            fail(machine.onPacket(rx(0x00, 0x1D, 0x01, 0x81, 0x02), 0)).failure,
        )

        val silent = GaiaHandshake(discoverTimeoutMs = 500)
        silent.start(0)
        silent.onPacket(puddingApiVersion, 0)
        assertEquals(500L, silent.waitMs(0))
        assertTrue(fail(silent.onTimeout(500)).failure is GaiaHandshake.Failure.DiscoveryTimeout)
        assertNull(silent.waitMs(500))
    }

    @Test
    fun `the page cap stops paging and marks the snapshot truncated`() {
        val machine = GaiaHandshake(maxPages = 2)
        machine.start(0)
        machine.onPacket(puddingApiVersion, 0)
        assertEquals("00 1D 00 02", hex(sent(machine.onPacket(featurePage(0x01, true, 0x00, 0x01), 0), 0).payload))

        val capped = machine.onPacket(featurePage(0x02, true, 0x00, 0x01, 0x0D, 0x01), 0)
        assertEquals(listOf("00 1D 00 07 0D"), sends(capped).map { hex(it.payload) })
        val snapshot = complete(machine.onTimeout(2_020)).snapshot
        assertTrue(snapshot.truncated)
        assertEquals(setOf(0x00, 0x0D), snapshot.features.keys)
    }

    @Test
    fun `feature ids outside the official list are kept and noted`() {
        val (machine, outputs) = activate(0x1C, 0x0D)

        assertTrue(notes(outputs).any { it.contains("0x1C") })
        assertEquals(listOf("00 1D 00 07 0D"), sends(outputs).map { hex(it.payload) })
        val snapshot = complete(machine.onTimeout(2_000)).snapshot
        assertEquals(setOf(0x00, 0x1C, 0x0D), snapshot.features.keys)
        assertEquals(setOf(0x0D), snapshot.registration.keys)
    }

    // ---- activation -----------------------------------------------------------------------

    @Test
    fun `registrations go out back to back and are answered by feature id`() {
        val (machine, outputs) = activate(0x0D, 0x20, 0x0F)

        assertEquals(
            listOf("00 1D 00 07 0D", "00 1D 00 07 20", "00 1D 00 07 0F"),
            sends(outputs).map { hex(it.payload) },
        )
        assertEquals(GaiaHandshake.State.ACTIVATE, machine.state)
        assertEquals(2_040L, machine.waitMs(0)) // 20 ms spacing + 2000 ms per registration

        val answered = machine.onPacket(registrationAnswer(0x20), 100)
        assertTrue(answered.all { it is GaiaHandshake.Output.Note })
        assertEquals(1_940L, machine.waitMs(100)) // DAC_GAIN keeps its own deadline

        val last = machine.onPacket(registrationAnswer(0x0D), 150) + machine.onPacket(registrationAnswer(0x0F), 150)
        val snapshot = complete(last).snapshot
        assertEquals(GaiaHandshake.State.DONE, machine.state)
        assertNull(machine.waitMs(150))
        assertTrue(snapshot.isUsable(QtilFeature.BATTERY))
        assertTrue(snapshot.isUsable(QtilFeature.ANC_V2))
        assertTrue(snapshot.isUsable(QtilFeature.DAC_GAIN))
        assertEquals(4, complete(last).frameVersion)
    }

    @Test
    fun `a single pending registration may be acknowledged without the feature id`() {
        val (machine, outputs) = activate(0x0D)

        assertTrue(outputs.any { it is GaiaHandshake.Output.Send })
        val snapshot = complete(machine.onPacket(rx(0x00, 0x1D, 0x01, 0x07), 0)).snapshot
        assertEquals(FeatureRegistration.REGISTERED, snapshot.registration[QtilFeature.BATTERY.id])
    }

    @Test
    fun `a registration error fails the only pending feature`() {
        val (machine, outputs) = activate(0x0D)

        assertTrue(outputs.any { it is GaiaHandshake.Output.Send })
        val snapshot = complete(machine.onPacket(registrationError(0x01), 0)).snapshot
        assertEquals(FeatureRegistration.FAILED, snapshot.registration[QtilFeature.BATTERY.id])
        assertFalse(snapshot.isUsable(QtilFeature.BATTERY))
        assertTrue(snapshot.isReported(QtilFeature.BATTERY))
    }

    @Test
    fun `a registration error with several registrations pending is left to the deadlines`() {
        val (machine, outputs) = activate(0x0D, 0x20)

        val error = machine.onPacket(registrationError(0x01), 0)
        assertTrue(error.all { it is GaiaHandshake.Output.Note })
        assertEquals(GaiaHandshake.State.ACTIVATE, machine.state)

        machine.onPacket(registrationAnswer(0x20), 0)
        // ANC_V2 carried the later deadline (2 020 ms); once it is settled, only BATTERY's
        // 2 000 ms deadline is left, so the overall deadline shrinks to it.
        assertEquals(2_000L, machine.waitMs(0))
        val snapshot = complete(machine.onTimeout(2_000)).snapshot
        assertEquals(FeatureRegistration.REGISTERED, snapshot.registration[QtilFeature.ANC_V2.id])
        assertEquals(FeatureRegistration.FAILED, snapshot.registration[QtilFeature.BATTERY.id])
    }

    @Test
    fun `an earbud that never acknowledges registration is gated by its list only`() {
        val (machine, outputs) = activate(0x0D, 0x20)
        assertTrue(outputs.any { it is GaiaHandshake.Output.Send })

        val snapshot = complete(machine.onTimeout(2_020)).snapshot

        assertFalse(snapshot.registrationSupported)
        assertEquals(
            mapOf(
                QtilFeature.BATTERY.id to FeatureRegistration.UNKNOWN,
                QtilFeature.ANC_V2.id to FeatureRegistration.UNKNOWN,
            ),
            snapshot.registration.toMap(),
        )
        assertTrue(snapshot.isUsable(QtilFeature.BATTERY))
        assertTrue(snapshot.isUsable(QtilFeature.ANC_V2))
    }

    @Test
    fun `a registration that stays silent after others were acknowledged fails`() {
        val (machine, _) = activate(0x0D, 0x20)

        machine.onPacket(registrationAnswer(0x0D), 0)
        val snapshot = complete(machine.onTimeout(2_020)).snapshot

        assertTrue(snapshot.registrationSupported)
        assertEquals(FeatureRegistration.REGISTERED, snapshot.registration[QtilFeature.BATTERY.id])
        assertEquals(FeatureRegistration.FAILED, snapshot.registration[QtilFeature.ANC_V2.id])
        assertFalse(snapshot.isUsable(QtilFeature.ANC_V2))
    }

    @Test
    fun `the activation budget caps the wait`() {
        val (machine, outputs) = activate(0x0D, 0x20, configure = { GaiaHandshake(activationBudgetMs = 100) })
        assertTrue(outputs.any { it is GaiaHandshake.Output.Send })
        assertEquals(100L, machine.waitMs(0))

        machine.onPacket(registrationAnswer(0x0D), 50)
        assertEquals(50L, machine.waitMs(50))
        val snapshot = complete(machine.onTimeout(100)).snapshot
        assertEquals(FeatureRegistration.REGISTERED, snapshot.registration[QtilFeature.BATTERY.id])
        assertEquals(FeatureRegistration.FAILED, snapshot.registration[QtilFeature.ANC_V2.id])
    }

    @Test
    fun `nothing to register completes without entering activation`() {
        val (machine, outputs) = activate()

        val snapshot = complete(outputs).snapshot
        assertEquals(GaiaHandshake.State.DONE, machine.state)
        assertTrue(snapshot.registration.isEmpty())
        assertTrue(snapshot.registrationSupported)
        assertFalse(snapshot.isUsable(QtilFeature.BATTERY))
    }

    @Test
    fun `features that are not driven are reported but never registered`() {
        val (_, outputs) = activate(QtilFeature.MUSIC_PROCESSING.id)

        val snapshot = complete(outputs).snapshot
        assertTrue(snapshot.isReported(QtilFeature.MUSIC_PROCESSING))
        assertTrue(snapshot.registration.isEmpty())
    }
}
