package cythen.hyperdrop.device.protocol

/**
 * A [GaiaCommandTable] decorator that uses the ANC command family reported by the current
 * connection instead of the one declared for the model.
 *
 * The official app keeps no per-model ANC path table: it builds a plugin for each reported
 * QTIL feature, and every later ANC query/set/response travels through that plugin's family.
 * HyperDrop used to gate ANC by the runtime feature list while still sending the model's
 * declared ANC_V2 bytes — two competing authorities. This wrapper makes the command path
 * follow the same [AncPathSelector] decision as the capability gate.
 *
 * Only the ANC byte vocabulary and the ANC portion of [parse] are redirected; battery, gain,
 * LED, codec, voice and framing stay with the model-verified table. Wire value translation
 * still uses the model's real-device-verified maps (the family only decides the command
 * prefix and subcommands, whose constants are the official GAIA ones).
 */
class RuntimeAncCommandTable(
    private val delegate: GaiaCommandTable,
    private val ancDelegate: GenericGaiaCommandTable,
    override val ancPath: AncPathKind,
) : GaiaCommandTable by delegate {

    override val queryNoiseMode: ByteArray get() = ancDelegate.queryNoiseMode

    override fun setNoiseMode(uiStatus: Int): ByteArray? = ancDelegate.setNoiseMode(uiStatus)

    override fun ancUiToWire(uiStatus: Int): Int? = ancDelegate.ancUiToWire(uiStatus)

    override fun parse(payload: ByteArray): GaiaReport {
        // One authority: an ANC-family response is accepted only when its feature is the
        // family selected from the reported feature list. The model table would otherwise
        // still parse the declared family's ANC bytes (e.g. 0x41 for ANC_V2) even though we
        // never sent that command — reject those so gate and command path cannot diverge.
        val packet = GaiaPacket.decode(payload)
        if (packet != null && packet.vendor == GaiaPacket.VENDOR_QTIL_V3 &&
            packet.feature in ANC_FEATURES
        ) {
            return if (packet.feature == ancPath.feature) ancDelegate.parse(payload) else GaiaReport.Unknown
        }
        // Battery, gain, LED, codec, voice, feature list, negotiation, ERROR, … stay with
        // the model's real-device-verified table.
        return delegate.parse(payload)
    }

    private companion object {
        val ANC_FEATURES = setOf(
            AncPathKind.ANC_V2.feature,
            AncPathKind.ANC_V1.feature,
            AncPathKind.AUDIO_CURATION.feature,
        )
    }
}
