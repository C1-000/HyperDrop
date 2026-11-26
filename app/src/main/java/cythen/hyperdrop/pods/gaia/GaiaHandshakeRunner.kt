package cythen.hyperdrop.pods.gaia

import cythen.hyperdrop.device.protocol.GaiaPacket

/**
 * Drives one [GaiaHandshake] against a live connection.
 *
 * Everything that touches the outside is injected, so the sequence can be replayed in a
 * unit test with a scripted earbud:
 *
 * - [nowMs] feeds the machine's clock;
 * - [awaitPacket] suspends until a packet arrives or [timeoutMs] passes (then null);
 * - [send] transmits a command in a frame of the given protocol version;
 * - [spaceSendsMs] runs between the commands of one step, because the official client
 *   sleeps 20 ms between its plugin starts.
 */
class GaiaHandshakeRunner(
    private val nowMs: () -> Long,
    private val awaitPacket: suspend (timeoutMs: Long) -> GaiaPacket?,
    private val send: suspend (version: Int, payload: ByteArray, reason: String) -> Unit,
    private val spaceSendsMs: suspend () -> Unit = {},
    private val note: (String) -> Unit = {},
) {
    /** Runs the machine until it completes or fails, and returns that terminal output. */
    suspend fun run(machine: GaiaHandshake): GaiaHandshake.Output {
        var outputs = machine.start(nowMs())
        while (true) {
            var sentInThisStep = 0
            outputs.forEach { output ->
                when (output) {
                    is GaiaHandshake.Output.Send -> {
                        if (sentInThisStep++ > 0) spaceSendsMs()
                        send(output.version, output.payload, output.reason)
                    }

                    is GaiaHandshake.Output.Note -> note(output.message)

                    is GaiaHandshake.Output.Complete -> return output
                    is GaiaHandshake.Output.Fail -> return output
                }
            }
            val waitMs = machine.waitMs(nowMs()) ?: error("handshake stopped without a result")
            val packet = awaitPacket(waitMs)
            outputs = if (packet == null) machine.onTimeout(nowMs()) else machine.onPacket(packet, nowMs())
        }
    }
}
