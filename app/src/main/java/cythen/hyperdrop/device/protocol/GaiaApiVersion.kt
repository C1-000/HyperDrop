package cythen.hyperdrop.device.protocol

/**
 * Decoded answer to GET_API_VERSION (`00 0A 03 00`, vendor 0x000A command 0x300).
 *
 * The acknowledgement carries `[status][protocolVersion][apiVersionMajor][apiVersionMinor]`
 * (V1V2Packet.getStatus reads byte 0, V2ApiVersion.<init> reads 0/1/2 of the status-stripped payload).
 * The official client selects the vendor to start from [gaiaVersion], which is the *major* API version and
 * not the wire protocol version: Pudding answers `00 0A 83 00 | 00 04 03 01` → protocol 4, API 3.1, vendor v3.
 */
data class GaiaApiVersion(
    val status: Int,
    val protocolVersion: Int,
    val apiVersionMajor: Int,
    val apiVersionMinor: Int,
) {
    /** Version handed to VendorHandler.start(int): 3 selects the QTIL v3 vendor, anything else selects v1/v2. */
    val gaiaVersion: Int
        get() = apiVersionMajor

    /** True when the official client would start the QTIL v3 vendor (V3Vendor.onStarted(int) requires version 3). */
    val selectsV3Vendor: Boolean
        get() = status == STATUS_SUCCESS && gaiaVersion == GAIA_VERSION_V3

    override fun toString(): String =
        if (status != STATUS_SUCCESS) {
            "GaiaApiVersion(status=$status)"
        } else {
            "GaiaApiVersion(protocol=$protocolVersion, api=$apiVersionMajor.$apiVersionMinor)"
        }

    companion object {
        const val STATUS_SUCCESS = 0

        /** GET_API_VERSION command of the v1/v2 plugin family (V2ApiVersionFetcher$COMMANDS.GET_API_VERSION). */
        const val COMMAND_GET_API_VERSION = 0x300

        const val GAIA_VERSION_V3 = 3

        /**
         * Null when [packet] is not an acknowledged GET_API_VERSION answer, or when a successful status is not
         * followed by the three version bytes.
         */
        fun parse(packet: GaiaPacket): GaiaApiVersion? {
            if (packet.vendor != GaiaPacket.VENDOR_GAIA) return null
            if (packet.v1v2Command != COMMAND_GET_API_VERSION) return null
            if (!packet.isV1V2Acknowledgement) return null
            val status = packet.data.getOrNull(0)?.toInt()?.and(0xFF) ?: return null
            if (status != STATUS_SUCCESS) return GaiaApiVersion(status, 0, 0, 0)
            if (packet.data.size < 4) return null
            return GaiaApiVersion(
                status = status,
                protocolVersion = packet.data[1].toInt() and 0xFF,
                apiVersionMajor = packet.data[2].toInt() and 0xFF,
                apiVersionMinor = packet.data[3].toInt() and 0xFF,
            )
        }
    }
}
