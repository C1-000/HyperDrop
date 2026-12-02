package cythen.hyperdrop.device.protocol

/**
 * The 32 feature ids of the Qualcomm QTIL v3 plugin family.
 *
 * Ids and names follow [com.qualcomm.qti.gaiaclient.core.gaia.qtil.data.QTILFeature] (`<clinit>`); the device
 * reports a subset of them as `(id, version)` pairs in answer to GET_SUPPORTED_FEATURES. 0x1C is not assigned.
 */
enum class QtilFeature(val id: Int) {
    BASIC(0x00),
    EARBUD(0x01),
    ANC(0x02),
    VOICE_UI(0x03),
    DEBUG(0x04),
    MUSIC_PROCESSING(0x05),
    UPGRADE(0x06),
    HANDSET_SERVICE(0x07),
    AUDIO_CURATION(0x08),
    EARBUD_FIT(0x09),
    VOICE_PROCESSING(0x0A),
    GESTURE_CONFIGURATION(0x0B),
    STATISTICS(0x0C),
    BATTERY(0x0D),
    VOICE(0x0E),
    DAC_GAIN(0x0F),
    CODEC_TYPE(0x10),
    LIGHT_SENSOR(0x11),
    SPATIAL_AUDIO(0x12),
    LED(0x13),
    ONEBRINGTWO(0x14),
    BT_ADDRESS(0x15),
    TOUCHV2(0x16),
    AUDIO_RESOURCE(0x17),
    POWER_CONTROL(0x18),
    POWER_TIMEOUT(0x19),
    TOUCHV3(0x1A),
    DYBASS(0x1B),
    AUDIO_FILE_STORAGE(0x1D),
    LR_CHANNEL(0x1E),
    TOUCHV4(0x1F),
    ANC_V2(0x20);

    companion object {
        /** Null for ids the official client does not know (it logs "Unknown QTIL feature" and ignores them). */
        fun fromId(id: Int): QtilFeature? = entries.firstOrNull { it.id == id }
    }
}
