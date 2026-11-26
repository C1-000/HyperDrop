package cythen.hyperdrop.device.protocol

/**
 * Packet type carried in bits 7-8 of a QTIL v3 command word.
 *
 * Mirrors [com.qualcomm.qti.gaiaclient.core.gaia.core.v3.packets.V3PacketType] (COMMAND, NOTIFICATION,
 * RESPONSE, ERROR). HyperDrop tables address a packet by the two low bytes of its command word,
 * `feature << 1 | type >> 1` and `(type & 1) << 7 | command`, so a RESPONSE for ANC_V2 (feature 0x20)
 * command 0x03 is `00 1D 41 03`.
 */
enum class GaiaPacketType(val value: Int) {
    COMMAND(0),
    NOTIFICATION(1),
    RESPONSE(2),
    ERROR(3),
}

/**
 * One decoded GAIA packet: the 4-byte header plus the parameter bytes.
 *
 * Layout: `[vendor u16 BE][commandValue u16 BE][params...]`.
 * The command word of vendor 0x001D (QTIL v3) is `(feature << 9) + (type << 7) + command` — the official
 * client builds it with two `add-int/2addr` (V3Command.buildCommandValue), there is no `& 0x7F` mask.
 * The command word of vendor 0x000A (GAIA v1/v2) uses bit 15 as the acknowledgement flag
 * (V1V2Packet.<init>([B)), so [feature]/[type] are meaningless for that vendor and callers must use
 * [isV1V2Acknowledgement] and [v1v2Command] instead.
 */
class GaiaPacket(
    val vendor: Int,
    val feature: Int,
    val type: GaiaPacketType,
    val command: Int,
    val data: ByteArray,
) {
    /**
     * The raw second uint16. Feature (7 bits) + type (2 bits) + command (7 bits) cover all 16 bits, so this is
     * the original command word even for vendor 0x000A, which does not use that split.
     */
    val rawCommandValue: Int = commandValue(feature, type, command)

    val isV1V2Acknowledgement: Boolean
        get() = (rawCommandValue and V1V2_ACK_FLAG) != 0

    /** Command with the acknowledgement flag removed (v1/v2 packets). */
    val v1v2Command: Int
        get() = rawCommandValue and V1V2_COMMAND_MASK

    override fun toString(): String =
        "GaiaPacket(vendor=0x%04X, feature=0x%02X, type=%s, command=0x%02X, data=%s)".format(
            vendor,
            feature,
            type,
            command,
            data.joinToString(" ") { "%02X".format(it) },
        )

    companion object {
        const val HEADER_SIZE = 4

        /** Vendor of the GAIA v1/v2 transport commands (GET_API_VERSION 0x300). */
        const val VENDOR_GAIA = 0x000A

        /** Vendor of every QTIL v3 feature plugin (QTILVendorIDs.QTIL_V3_VENDOR_ID). */
        const val VENDOR_QTIL_V3 = 0x001D

        /** Bit 15 of a v1/v2 command word marks an acknowledgement (V1V2Packet.isAcknowledgement). */
        const val V1V2_ACK_FLAG = 0x8000

        const val V1V2_COMMAND_MASK = 0x7FFF

        /**
         * V3Command.buildCommandValue: feature in bits 9-15, type in bits 7-8, command in bits 0-6.
         * The official code is a plain shift-and-add, so callers must pass in-range values.
         */
        fun commandValue(feature: Int, type: GaiaPacketType, command: Int): Int =
            (feature shl 9) + (type.value shl 7) + command

        /** Builds the 4-byte header plus [data]. */
        fun encode(
            vendor: Int,
            feature: Int,
            type: GaiaPacketType,
            command: Int,
            data: ByteArray = ByteArray(0),
        ): ByteArray {
            val commandWord = commandValue(feature, type, command)
            val out = ByteArray(HEADER_SIZE + data.size)
            out[0] = (vendor ushr 8).toByte()
            out[1] = vendor.toByte()
            out[2] = (commandWord ushr 8).toByte()
            out[3] = commandWord.toByte()
            data.copyInto(out, HEADER_SIZE)
            return out
        }

        /** Returns null when [payload] is shorter than the 4-byte header. */
        fun decode(payload: ByteArray): GaiaPacket? {
            if (payload.size < HEADER_SIZE) return null
            val vendor = readUint16(payload, 0)
            val commandWord = readUint16(payload, 2)
            val feature = (commandWord ushr 9) and 0x7F
            val type = GaiaPacketType.entries.first { it.value == ((commandWord ushr 7) and 0x03) }
            val command = commandWord and 0x7F
            return GaiaPacket(
                vendor = vendor,
                feature = feature,
                type = type,
                command = command,
                data = payload.copyOfRange(HEADER_SIZE, payload.size),
            )
        }

        private fun readUint16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }
}
