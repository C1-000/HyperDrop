package cythen.hyperdrop.device.protocol

/**
 * Received packets whose shape does not depend on the model: the GAIA version acknowledgement, ERROR-type
 * packets, the feature list of feature BASIC and the battery id list of feature BATTERY.
 *
 * Every command table runs these before its model-specific decoding, so the official handshake can be
 * reproduced with any table, including [PuddingCommandTable].
 */
internal object GaiaResponses {
    /** GET_API_VERSION acknowledgement of vendor 0x000A, with the version bytes decoded when present. */
    fun negotiation(packet: GaiaPacket): GaiaReport.GaiaNegotiation? {
        if (packet.vendor != GaiaPacket.VENDOR_GAIA) return null
        if (packet.v1v2Command != GaiaApiVersion.COMMAND_GET_API_VERSION) return null
        if (!packet.isV1V2Acknowledgement) return null
        return GaiaReport.GaiaNegotiation(GaiaApiVersion.parse(packet))
    }

    /** Any ERROR-type packet of the QTIL v3 vendor; the status byte is optional on the wire. */
    fun error(packet: GaiaPacket): GaiaReport.Error? {
        if (packet.vendor != GaiaPacket.VENDOR_QTIL_V3) return null
        if (packet.type != GaiaPacketType.ERROR) return null
        return GaiaReport.Error(
            feature = packet.feature,
            command = packet.command,
            status = packet.data.getOrNull(0)?.toInt()?.and(0xFF) ?: -1,
        )
    }

    /**
     * GET_SUPPORTED_FEATURES / _NEXT answer: `[hasMore][featureId, version]...`
     * (GetSupportedFeaturesData: MORE_DATA_OFFSET 0, FEATURE_ID_PAIR_OFFSET 0, FEATURE_VERSION_PAIR_OFFSET 1).
     */
    fun supportedFeatures(packet: GaiaPacket): GaiaReport.SupportedFeatures? {
        if (!isQtilV3Response(packet, QtilFeature.BASIC.id, 0x01, 0x02)) return null
        if (packet.data.isEmpty()) return null
        val hasMore = packet.data[0].toInt() and 0xFF == 1
        val versions = LinkedHashMap<Int, Int>()
        var i = 1
        while (i + 1 < packet.data.size) {
            versions[packet.data[i].toInt() and 0xFF] = packet.data[i + 1].toInt() and 0xFF
            i += 2
        }
        return GaiaReport.SupportedFeatures(features = versions.keys.toSet(), hasMore = hasMore, versions = versions)
    }

    /** GET_SUPPORTED_BATTERIES answer: one battery id per byte. */
    fun supportedBatteries(packet: GaiaPacket): GaiaReport.SupportedBatteries? {
        if (!isQtilV3Response(packet, QtilFeature.BATTERY.id, 0x00)) return null
        return GaiaReport.SupportedBatteries(packet.data.map { it.toInt() and 0xFF })
    }

    private fun isQtilV3Response(packet: GaiaPacket, feature: Int, vararg commands: Int): Boolean =
        packet.vendor == GaiaPacket.VENDOR_QTIL_V3 &&
            packet.feature == feature &&
            packet.type == GaiaPacketType.RESPONSE &&
            commands.contains(packet.command)
}
