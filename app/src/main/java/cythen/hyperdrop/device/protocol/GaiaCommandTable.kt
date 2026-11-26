package cythen.hyperdrop.device.protocol

/**
 * Everything that varies between models on the GAIA command layer.
 *
 * A command table owns the byte-level vocabulary of one device: which control commands
 * exist, how ANC / gain / LED values are encoded on the wire, and how to turn a received
 * payload into a [GaiaReport]. Framing itself is model-independent and lives in
 * [GaiaTransport].
 *
 * Newer controls (spatial audio, voice prompts, LHDC, dual-connection) have default
 * no-op implementations so existing tables keep compiling; a capable model overrides
 * them (see [GenericGaiaCommandTable]). Feature discovery and notification registration
 * are protocol-level defaults because every QTIL v3 device answers them.
 */
interface GaiaCommandTable {
    /** SPP UUID used to open the RFCOMM socket. */
    val sppUuid: String

    // ---- Negotiation / handshake -------------------------------------------------

    val queryGaiaVersion: ByteArray

    // ---- Capability discovery (feature BASIC = 0x00, same for every QTIL v3 device) ----

    /**
     * V1_GET_SUPPORTED_FEATURES. The official client sends it right after the API-version negotiation on
     * every connection, whatever the model, so it is not an optional control any more.
     */
    val querySupportedFeatures: ByteArray? get() = byteArrayOf(0x00, 0x1D, 0x00, 0x01)

    /** Second/subsequent page of feature discovery (V1_GET_SUPPORTED_FEATURES_NEXT). */
    val querySupportedFeaturesNext: ByteArray? get() = byteArrayOf(0x00, 0x1D, 0x00, 0x02)

    /**
     * V1_REGISTER_NOTIFICATION: the payload is the one-byte feature id. The official client registers every
     * reported feature this way before it uses it (V3BasicPlugin.registerNotification).
     */
    fun registerNotification(featureId: Int): ByteArray = byteArrayOf(0x00, 0x1D, 0x00, 0x07, featureId.toByte())

    // ---- Status GET commands -----------------------------------------------------

    val queryNoiseMode: ByteArray
    val queryGainLevel: ByteArray
    val queryLedState: ByteArray
    val querySupportedBatteries: ByteArray
    val queryBatteryLevels: ByteArray

    /**
     * GET_BATTERY_LEVELS for an explicit id list. Official flow: the ids come from GET_SUPPORTED_BATTERIES;
     * the no-arg [queryBatteryLevels] keeps the per-model default for devices that do not answer it.
     */
    fun queryBatteryLevels(ids: IntArray): ByteArray =
        byteArrayOf(0x00, 0x1D, 0x1A, 0x01, *ids.map { it.toByte() }.toByteArray())

    // ---- Control SET commands ----------------------------------------------------

    fun setNoiseMode(uiStatus: Int): ByteArray?
    fun setGainLevel(uiValue: Int): ByteArray?
    fun setLedEnabled(enabled: Boolean): ByteArray

    // ---- Value translation (for optimistic UI updates before the echo arrives) ----

    fun gainUiToWire(uiValue: Int): Int?
    fun gainWireToUi(wire: Int): Int?
    fun ancUiToWire(uiStatus: Int): Int?

    // ---- Optional extended controls ---------------------------------------------

    /** GAIA feature that carries ANC. Default: ANC_V2. */
    val ancPath: AncPathKind get() = AncPathKind.ANC_V2

    val querySpatialAudio: ByteArray? get() = null
    val queryHeadTracking: ByteArray? get() = null
    val queryVoiceConfig: ByteArray? get() = null
    val queryLhdc: ByteArray? get() = null
    val queryLc3: ByteArray? get() = null
    val queryLdac: ByteArray? get() = null
    val queryDualConnection: ByteArray? get() = null

    fun setSpatialAudio(enabled: Boolean): ByteArray? = null
    fun setHeadTracking(enabled: Boolean): ByteArray? = null
    fun setTransparencyVocal(enabled: Boolean): ByteArray? = null
    fun setPromptTone(enabled: Boolean, volume: Int = 50, index: Int = 0): ByteArray? = null
    fun setLhdc(enabled: Boolean): ByteArray? = null
    fun setLc3(enabled: Boolean): ByteArray? = null
    fun setLdac(enabled: Boolean): ByteArray? = null
    fun setDualConnection(enabled: Boolean): ByteArray? = null

    // ---- Receive path ------------------------------------------------------------

    fun parse(payload: ByteArray): GaiaReport

    /** Ordered ANC uiStatus cycle used by the "cycle ANC" action. */
    val ancCycle: List<Int>
}
