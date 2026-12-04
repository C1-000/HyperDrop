package cythen.hyperdrop.pods

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.SystemClock
import cythen.hyperdrop.hook.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import cythen.hyperdrop.BuildConfig
import cythen.hyperdrop.config.ConfigManager
import cythen.hyperdrop.device.DeviceRegistry
import cythen.hyperdrop.device.FeatureGate
import cythen.hyperdrop.device.FeatureRegistration
import cythen.hyperdrop.device.FeatureSnapshot
import cythen.hyperdrop.device.putFeatureSnapshot
import cythen.hyperdrop.device.putObservedFeatures
import cythen.hyperdrop.device.protocol.GaiaCommandTable
import cythen.hyperdrop.device.protocol.GaiaPacket
import cythen.hyperdrop.device.protocol.GaiaReport
import cythen.hyperdrop.device.protocol.GaiaTransport
import cythen.hyperdrop.device.protocol.AncPathKind
import cythen.hyperdrop.device.protocol.AncPathSelector
import cythen.hyperdrop.device.protocol.GenericGaiaCommandTable
import cythen.hyperdrop.device.protocol.QtilFeature
import cythen.hyperdrop.device.protocol.RuntimeAncCommandTable
import cythen.hyperdrop.pods.gaia.GaiaHandshake
import cythen.hyperdrop.pods.gaia.GaiaHandshakeRunner
import cythen.hyperdrop.utils.MediaControl
import cythen.hyperdrop.utils.SystemApisUtils
import cythen.hyperdrop.utils.SystemApisUtils.setIconVisibility
import cythen.hyperdrop.utils.miuiStrongToast.MiuiStrongToastUtil
import cythen.hyperdrop.utils.miuiStrongToast.MiuiStrongToastUtil.cancelPodsNotificationByMiuiBt
import cythen.hyperdrop.utils.miuiStrongToast.data.BatteryParams
import cythen.hyperdrop.utils.miuiStrongToast.data.OppoPodsAction
import cythen.hyperdrop.utils.miuiStrongToast.data.PodParams
import java.io.IOException
import java.io.InputStream
import android.content.SharedPreferences
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "HyperDrop-DeviceSession"
private const val AUTO_RECONNECT_DELAY_MS = 120_000L
// Safety net for a missed ACTION_PODS_UI_CLOSED. The UI is what really decides active
// state; a long window keeps status echoes flowing while the earbuds page stays open
// (an LHDC codec switch can drop the RFCOMM link for far longer than the old 75s).
private const val APP_UI_ACTIVE_TIMEOUT_MS = 600_000L
// While an optimistic LHDC/dual write awaits confirmation, contradictory reports are
// ignored for this long (mirrors miuixmoondrop's "keep optimistic value on timeout").
private const val WRITE_CONFIRM_GRACE_MS = 5_000L
// Guard against a malformed device that always reports "more pages" forever.
private const val MAX_FEATURE_PAGES = 8
// The official client retries a dropped transport twice, 400 ms apart (ConnectionRequest
// .onError), before its ReconnectionDelegate backs off to seconds; the long timer follows.
private const val QUICK_RECONNECT_DELAY_MS = 400L
private const val QUICK_RECONNECT_ATTEMPTS = 2
// GET_SUPPORTED_BATTERIES is answered at once by the firmware seen so far. If it stays
// silent, the level query goes out with the model table's default battery ids instead.
private const val BATTERY_IDS_WAIT_MS = 2_000L

/**
 * Delay before the opening battery probe. The connection toast must not wait for the
 * GAIA feature handshake: its ACTIVATE step alone can burn several seconds on firmware
 * that ignores REGISTER_NOTIFICATION, which is why the island used to pop ~4 s late.
 */
private const val EARLY_BATTERY_PROBE_DELAY_MS = 250L
private const val DEFAULT_GAIN_LEVEL = 1 // medium (UI low/medium/high = 0/1/2)

/** UI/system write actions that must not reach the earbuds while control is yielded. */
private val YIELD_BLOCKED_ACTIONS = setOf(
    OppoPodsAction.ACTION_ANC_SELECT,
    OppoPodsAction.ACTION_REFRESH_STATUS,
    OppoPodsAction.ACTION_GAIN_LEVEL_SET,
    OppoPodsAction.ACTION_LED_STATE_SET,
    OppoPodsAction.ACTION_CYCLE_ANC,
    OppoPodsAction.ACTION_RFCOMM_DEBUG_SEND,
    OppoPodsAction.ACTION_TRANSPARENCY_VOCAL_ENHANCEMENT_SET,
    OppoPodsAction.ACTION_SPATIAL_AUDIO_SET,
    OppoPodsAction.ACTION_EQ_PRESET_SET,
    OppoPodsAction.ACTION_PROMPT_TONE_SET,
    OppoPodsAction.ACTION_PROMPT_VOLUME_SET,
    OppoPodsAction.ACTION_HEAD_TRACKING_SET,
    OppoPodsAction.ACTION_LHDC_SET,
    OppoPodsAction.ACTION_LC3_SET,
    OppoPodsAction.ACTION_LDAC_SET,
    OppoPodsAction.ACTION_DUAL_CONNECTION_SET,
)

@SuppressLint("MissingPermission", "StaticFieldLeak")
class DeviceSession {

    init {
        // Tag RFCOMM debug entries emitted by this process for the debug page.
        RfcommLog.setSource("bluetooth")
    }

    // Basic Objects
    private var socket: BluetoothSocket? = null
    private var mContext: Context? = null
    lateinit var mDevice: BluetoothDevice
    private lateinit var mPrefs: SharedPreferences

    private var scanToken: MediaRouter2.ScanToken? = null
    var routes: List<MediaRoute2Info> = listOf()
    private lateinit var mediaRouter: MediaRouter2

    // Status
    private var mShowedConnectedToast = false
    private var isConnected = false
    private var lastTempBatt = 0
    lateinit var currentBatteryParams: BatteryParams
    private var currentAnc: Int = 1
    /** -1 = unknown / not in smart mode; otherwise a [NoiseControlMode].ordinal of the
     *  level smart mode is currently auto-applying (light/medium/deep). */
    private var currentSmartAncLevel: Int = -1
    private var currentTransparencyVocalEnhancement: Boolean = false
    private var currentSpatialAudioMode: Int = SpatialAudioMode.OFF
    /** -1 = unknown; otherwise one of [EqPreset.ALL]. */
    private var currentEqPreset: Int = -1
    private var currentGainLevel = DEFAULT_GAIN_LEVEL
    private var currentLedEnabled = true
    /** Last voice-config report from the device, used as a safe default when the UI
     *  omits an extra in the prompt-volume set broadcast. */
    private var currentPromptToneEnabled: Boolean = false
    private var currentPromptVolume: Int = 50
    private var currentVoiceIndex: Int = 0
    private var currentLhdcEnabled: Boolean = false
    private var currentLc3Enabled: Boolean = false
    private var currentLdacEnabled: Boolean = false
    private var currentDualConnectionEnabled: Boolean = false
    private var currentHeadTrackingEnabled: Boolean = false
    /** Timestamp until which a contradictory device report for LHDC is treated as a
     *  transient reconnect artifact and ignored (see [setLhdc]). */
    private var lhdcWriteGraceUntilMs = 0L
    private var lc3WriteGraceUntilMs = 0L
    private var ldacWriteGraceUntilMs = 0L
    private var dualWriteGraceUntilMs = 0L
    /** UI value we just wrote to the device; contradictory ANC reports are ignored
     *  during [ancWriteGraceUntilMs] so a stale GET echo cannot bounce the UI back. */
    private var ancWriteGraceUntilMs = 0L
    private var ancWriteExpectedUi = -1
    /** Number of follow-up feature pages already requested in the current discovery. */
    private val featurePageCount = AtomicInteger(0)
    private var lastKnownLeftBattery: Int = 0
    private var lastKnownRightBattery: Int = 0
    private var lastKnownCaseBattery: Int = 0
    private var lastKnownLeftCharging: Boolean = false
    private var lastKnownRightCharging: Boolean = false
    private var lastKnownCaseCharging: Boolean = false
    private var cachedDeviceName: String = ""
    private var receiverRegistered = false
    private var routeScanStarted = false
    private var appUiActive = false
    private var appUiActiveUntilMs = 0L

    /** True while control has been yielded to the official MOONDROP app. */
    private var yielded = false
    private var yieldWatchJob: kotlinx.coroutines.Job? = null
    /** Monotonic timestamp of the last ACTION_OFFICIAL_APP_PRESENCE received in this
     *  (bluetooth) process. In-memory is authoritative: it avoids depending on
     *  RemotePreferences writes from another process propagating here. */
    private var officialAppLastSeenMs = 0L

    data class StatusSnapshot(
        val battery: BatteryParams?,
        val anc: Int,
        val transparencyVocalEnhancement: Boolean,
        val address: String?,
        val deviceName: String?,
        val connected: Boolean,
        val connecting: Boolean,
        val reconnectPending: Boolean,
    )

    // RFCOMM jobs
    private var connectionJob: kotlinx.coroutines.Job? = null
    private var reconnectJob: kotlinx.coroutines.Job? = null
    private var readerJob: kotlinx.coroutines.Job? = null
    // Coalesce the many ACTION_REFRESH_STATUS sources so one event walks the query
    // sequence only once (see StatusQueryDebounce). Cleared when the job completes.
    private var statusQueryJob: kotlinx.coroutines.Job? = null
    private var lastStatusQueryAtMs: Long = -1L
    private val reconnectAttempts = AtomicInteger(0)
    private var reconnectPending = false
    private val decoder = GaiaTransport.StreamDecoder()
    /**
     * Protocol version of the frames commands are sent in: the version negotiated in the
     * opening sequence once it completed (the official sender does the same), v4 before
     * and otherwise, which is what every model behaved with so far.
     */
    @Volatile
    private var frameVersion: Int = GaiaTransport.PROTOCOL_V4
    /** Decoded packets of the current connection, consumed by the opening sequence. */
    private var handshakeInbox: Channel<GaiaPacket>? = null
    /** True while the opening sequence pages through the feature list itself. */
    @Volatile
    private var handshakeActive = false
    /** Battery ids GET_SUPPORTED_BATTERIES named in this connection, in reported order. */
    @Volatile
    private var batteryIds: IntArray? = null
    /** Completed by the reader with the answer to the pending GET_SUPPORTED_BATTERIES. */
    @Volatile
    private var batteryIdsAnswer: CompletableDeferred<IntArray>? = null
    /** Guards the socket output stream so that frames are never written interleaved. */
    private val writeLock = Any()

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(p0: Context?, p1: Intent?) {
            handleUIEvent(p1!!)
        }
    }

    private fun changeUIAncStatus(status: Int) {
        if (status < 1 || status > 8) return
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_ANC_CHANGED) {
            if (::mDevice.isInitialized) this.putExtra("address", mDevice.address)
            this.putExtra("status", status)
        }
        sendExternalPodsStatusBroadcast(OppoPodsAction.ACTION_PODS_ANC_CHANGED) {
            putExtra("status", status)
        }
    }

    private fun changeUIBatteryStatus(status: BatteryParams) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_BATTERY_CHANGED) {
            if (::mDevice.isInitialized) this.putExtra("address", mDevice.address)
            this.putExtra("status", status)
            putBatteryExtras(status)
        }
        sendExternalPodsStatusBroadcast(OppoPodsAction.ACTION_PODS_BATTERY_CHANGED) {
            putExtra("status", status)
            putBatteryExtras(status)
        }
    }

    private var currentWearStatus = WearStatus()

    private fun changeUIWearStatus(status: WearStatus) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_WEAR_STATUS_CHANGED) {
            if (::mDevice.isInitialized) this.putExtra("address", mDevice.address)
            putWearStatusExtras(status)
        }
        sendExternalPodsStatusBroadcast(OppoPodsAction.ACTION_PODS_WEAR_STATUS_CHANGED) {
            putWearStatusExtras(status)
        }
    }

    private fun changeUITransparencyVocalEnhancementStatus(enabled: Boolean) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_TRANSPARENCY_VOCAL_ENHANCEMENT_CHANGED) {
            this.putExtra("enabled", enabled)
        }
        sendExternalPodsStatusBroadcast(OppoPodsAction.ACTION_PODS_TRANSPARENCY_VOCAL_ENHANCEMENT_CHANGED) {
            putExtra("enabled", enabled)
        }
    }

    private fun changeUISpatialAudioStatus(mode: Int) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_SPATIAL_AUDIO_CHANGED) {
            this.putExtra("mode", mode)
        }
    }

    private fun changeUIEqPreset(presetId: Int) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_EQ_PRESET_CHANGED) {
            this.putExtra("preset", presetId)
        }
    }

    private fun changeUISmartAncLevel(ordinal: Int) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_SMART_ANC_LEVEL_CHANGED) {
            this.putExtra("ordinal", ordinal)
        }
    }

    private fun changeUIGainLevel(level: Int) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_GAIN_LEVEL_CHANGED) {
            putExtra("level", level)
        }
    }

    private fun changeUILedState(enabled: Boolean) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_LED_STATE_CHANGED) {
            putExtra("enabled", enabled)
        }
    }

    private fun changeUIPromptTone(enabled: Boolean, volume: Int, index: Int) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PROMPT_TONE_CHANGED) {
            putExtra("enabled", enabled)
            putExtra("volume", volume)
            putExtra("index", index)
        }
    }

    private fun changeUIHeadTracking(enabled: Boolean) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_HEAD_TRACKING_CHANGED) {
            putExtra("enabled", enabled)
        }
    }

    private fun changeUILhdc(enabled: Boolean, answered: Boolean = false) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_LHDC_CHANGED) {
            putExtra("enabled", enabled)
            // "supported" is set only when a genuine per-codec GAIA answer arrived. The
            // app process uses it to learn codec support; the ON/OFF value is only the
            // current switch state and must not be read as support.
            putExtra("supported", answered)
            // Carry the Bluetooth name so the App process can attribute the codec
            // observation to the same device key it passes to detectDeviceCapabilities.
            putExtra("device_name", deviceName())
        }
    }

    private fun changeUILc3(enabled: Boolean, answered: Boolean = false) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_LC3_CHANGED) {
            putExtra("enabled", enabled)
            putExtra("supported", answered)
            putExtra("device_name", deviceName())
        }
    }

    private fun changeUILdac(enabled: Boolean, answered: Boolean = false) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_LDAC_CHANGED) {
            putExtra("enabled", enabled)
            putExtra("supported", answered)
            putExtra("device_name", deviceName())
        }
    }

    private fun changeUIDualConnection(enabled: Boolean) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_DUAL_CONNECTION_CHANGED) {
            putExtra("enabled", enabled)
        }
    }

    fun handleUIEvent(intent: Intent) {
        if (yielded && YIELD_BLOCKED_ACTIONS.contains(intent.action ?: "")) {
            Log.d(TAG, "dropped UI event while yielded: ${intent.action}")
            return
        }
        when (intent.action) {
            OppoPodsAction.ACTION_GET_PODS_MAC -> {
                if (::mDevice.isInitialized) {
                    Intent(OppoPodsAction.ACTION_PODS_MAC_RECEIVED).apply {
                        setPackage("com.android.systemui")
                        putExtra("mac", mDevice.address)
                        addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        mContext?.sendBroadcast(this)
                    }
                    Log.i(TAG, "ACTION_GET_PODS_MAC mac=${mDevice.address}")
                }
            }
            OppoPodsAction.ACTION_PODS_UI_INIT -> {
                markAppUiActive()
                Log.i(TAG, "UI Init")
                changeUIConnectionState(currentConnectionState())
                if (::currentBatteryParams.isInitialized)
                    changeUIBatteryStatus(currentBatteryParams)
                changeUIWearStatus(currentWearStatus)
                changeUIAncStatus(currentAnc)
                changeUISmartAncLevel(currentSmartAncLevel)
                changeUITransparencyVocalEnhancementStatus(currentTransparencyVocalEnhancement)
                changeUISpatialAudioStatus(currentSpatialAudioMode)
                changeUIEqPreset(currentEqPreset)
                changeUIGainLevel(currentGainLevel)
                changeUILedState(currentLedEnabled)
                changeUIPromptTone(currentPromptToneEnabled, currentPromptVolume, currentVoiceIndex)
                changeUIHeadTracking(currentHeadTrackingEnabled)
                changeUILhdc(currentLhdcEnabled)
                changeUILc3(currentLc3Enabled)
                changeUILdac(currentLdacEnabled)
                changeUIDualConnection(currentDualConnectionEnabled)
                if (::mDevice.isInitialized && isConnected) {
                    // Our own UI still needs to know which device is connected, otherwise the
                    // popup title falls back to the app name. While yielded we only refresh the
                    // in-app snapshot and never touch the channel the official app now owns.
                    sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_CONNECTED) {
                        this.putExtra("address", mDevice.address)
                        this.putExtra("device_name", mDevice.name ?: cachedDeviceName)
                    }
                    if (!yielded) {
                        sendExternalPodsStatusBroadcast(OppoPodsAction.ACTION_PODS_CONNECTED) {
                            putExtra("device_name", mDevice.name ?: cachedDeviceName)
                        }
                        // The standalone detail page always asks the earbuds themselves for fresh
                        // left/right/case battery instead of trusting Android's single generic battery.
                        queryStatus(immediateReconnect = false)
                    }
                }
            }
            OppoPodsAction.ACTION_PODS_UI_CLOSED -> {
                appUiActive = false
                appUiActiveUntilMs = 0L
                Log.i(TAG, "UI Closed")
            }
            OppoPodsAction.ACTION_ANC_SELECT -> {
                val status = intent.getIntExtra("status", 0)
                setANCMode(status)
            }
            OppoPodsAction.ACTION_REFRESH_STATUS -> {
                queryStatus(immediateReconnect = true)
            }
            OppoPodsAction.ACTION_TRANSPARENCY_VOCAL_ENHANCEMENT_SET -> {
                val enabled = intent.getBooleanExtra("enabled", false)
                setTransparencyVocalEnhancement(enabled)
            }
            OppoPodsAction.ACTION_SPATIAL_AUDIO_SET -> {
                val mode = intent.getIntExtra("mode", SpatialAudioMode.OFF)
                setSpatialAudioMode(mode)
            }
            OppoPodsAction.ACTION_EQ_PRESET_SET -> {
                val preset = intent.getIntExtra("preset", -1)
                if (preset in EqPreset.ALL) setEqPreset(preset)
            }
            OppoPodsAction.ACTION_GAIN_LEVEL_SET -> {
                setGainLevel(intent.getIntExtra("level", currentGainLevel))
            }
            OppoPodsAction.ACTION_LED_STATE_SET -> {
                setLedEnabled(intent.getBooleanExtra("enabled", currentLedEnabled))
            }
            OppoPodsAction.ACTION_PROMPT_TONE_SET -> {
                val enabled = intent.getBooleanExtra("enabled", false)
                val volume = intent.getIntExtra("volume", 50)
                val index = intent.getIntExtra("index", 0)
                setPromptTone(enabled, volume, index)
            }
            OppoPodsAction.ACTION_PROMPT_VOLUME_SET -> {
                val enabled = if (intent.hasExtra("enabled")) {
                    intent.getBooleanExtra("enabled", false)
                } else {
                    currentPromptToneEnabled
                }
                val index = intent.getIntExtra("index", currentVoiceIndex)
                val volume = intent.getIntExtra("volume", currentPromptVolume)
                setPromptVolume(enabled, volume, index)
            }
            OppoPodsAction.ACTION_HEAD_TRACKING_SET -> {
                setHeadTracking(intent.getBooleanExtra("enabled", false))
            }
            OppoPodsAction.ACTION_LHDC_SET -> {
                setLhdc(intent.getBooleanExtra("enabled", false))
            }
            OppoPodsAction.ACTION_LC3_SET -> {
                setLc3(intent.getBooleanExtra("enabled", false))
            }
            OppoPodsAction.ACTION_LDAC_SET -> {
                setLdac(intent.getBooleanExtra("enabled", false))
            }
            OppoPodsAction.ACTION_DUAL_CONNECTION_SET -> {
                setDualConnection(intent.getBooleanExtra("enabled", false))
            }
            OppoPodsAction.ACTION_CYCLE_ANC -> {
                cycleAnc()
            }
            OppoPodsAction.ACTION_CONFIG_CHANGED -> {
                ConfigManager.refreshFromPrefs(mPrefs)
                Log.d(TAG, "Config synced")
                evaluateYield()
                if (!currentCapabilities().adaptiveSupported && currentAnc == 4) {
                    setANCMode(2)
                }
            }
            OppoPodsAction.ACTION_OFFICIAL_APP_PRESENCE -> {
                val fromPackage = intent.getStringExtra(OppoPodsAction.EXTRA_OFFICIAL_APP_PACKAGE)
                val allowed = ConfigManager.officialAppPackages()
                if (fromPackage == null || !allowed.contains(fromPackage)) return
                ConfigManager.refreshFromPrefs(mPrefs)
                noteOfficialAppPresence()
            }
            OppoPodsAction.ACTION_RFCOMM_LOG_CONNECT -> {
                if (!RfcommLog.isEnabled()) {
                    RfcommLog.setEnabled(true, mContext)
                }
            }
            OppoPodsAction.ACTION_RFCOMM_LOG_DISCONNECT -> {
                RfcommLog.setEnabled(false)
            }
            OppoPodsAction.ACTION_RFCOMM_LOG_CLEAR -> {
                RfcommLog.clear()
            }
            OppoPodsAction.ACTION_RFCOMM_DEBUG_SEND -> {
                val hex = intent.getStringExtra("hex").orEmpty()
                sendDebugHex(hex)
            }
        }
    }

    fun currentStatusSnapshot(): StatusSnapshot {
        return StatusSnapshot(
            battery = if (::currentBatteryParams.isInitialized) currentBatteryParams else null,
            anc = currentAnc,
            transparencyVocalEnhancement = currentTransparencyVocalEnhancement,
            address = if (::mDevice.isInitialized) mDevice.address else null,
            deviceName = if (::mDevice.isInitialized) mDevice.name ?: cachedDeviceName else cachedDeviceName.takeIf { it.isNotEmpty() },
            connected = isConnected && socket != null,
            connecting = connectionJob?.isActive == true,
            reconnectPending = reconnectPending,
        )
    }

    private fun currentConnectionState(): String = when {
        isConnected && socket != null && ::currentBatteryParams.isInitialized -> "connected"
        connectionJob?.isActive == true || reconnectPending -> "connecting"
        isConnected && socket != null -> "connecting"
        else -> "disconnected"
    }

    private fun changeUIConnectionState(state: String) {
        sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_CONNECTION_STATE_CHANGED) {
            if (::mDevice.isInitialized) {
                putExtra("address", mDevice.address)
                putExtra("device_name", mDevice.name ?: cachedDeviceName)
            }
            putExtra("state", state)
            // The app process has its own DeviceRegistry: tell it what this connection
            // reported, so its capability view is gated exactly like the one in here.
            val snapshot = DeviceRegistry.supportedFeaturesFor(deviceName())
            if (snapshot != null) {
                putFeatureSnapshot(snapshot)
            } else {
                val observed = DeviceRegistry.observedFeaturesFor(deviceName())
                if (observed.isNotEmpty()) putObservedFeatures(observed)
            }
        }
    }

    private fun sendAppStatusBroadcast(action: String, fill: Intent.() -> Unit = {}) {
        val ctx = mContext ?: return
        if (!isAppUiActive()) return
        Intent(action).apply {
            fill()
            this.`package` = BuildConfig.APPLICATION_ID
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            ctx.sendBroadcast(this)
        }
    }

    private fun isAppUiActive(): Boolean {
        if (!appUiActive) return false
        if (SystemClock.elapsedRealtime() <= appUiActiveUntilMs) return true
        appUiActive = false
        appUiActiveUntilMs = 0L
        Log.d(TAG, "app UI active timeout, stop app status broadcasts")
        return false
    }

    private fun markAppUiActive() {
        appUiActive = true
        appUiActiveUntilMs = SystemClock.elapsedRealtime() + APP_UI_ACTIVE_TIMEOUT_MS
    }


    fun miuiRefreshPayload(battery: BatteryParams?, anc: Int, transparencyVocalEnhancement: Boolean = false): String {
        val values = MutableList(16) { "" }
        values[0] = miuiBatteryValue(battery?.left)
        values[1] = miuiBatteryValue(battery?.right)
        values[2] = miuiBatteryValue(battery?.case)
        values[7] = miuiAncLevel(anc, transparencyVocalEnhancement)
        values[8] = "true"
        values[11] = "00"
        values[13] = "00"
        values[14] = "00"
        return values.joinToString(",")
    }

    private fun miuiBatteryValue(params: PodParams?): String {
        if (params?.isConnected != true) return "255"
        val value = params.battery.coerceIn(0, 100)
        return (if (params.isCharging) value or 128 else value).toString()
    }

    private fun miuiAncLevel(anc: Int, transparencyVocalEnhancement: Boolean): String {
        // Reuse HyperOS' existing ANC level UI as PUDDING's three modes.
        return when (anc) {
            2 -> "0100" // Basic ANC
            4 -> "0101" // Adaptive ANC
            5 -> "0102" // Wind-noise reduction
            3 -> "0200" // Transparency
            else -> "0000" // Off
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun handleBatteryChanged(result: BatteryParser.BatteryResult) {
        // GAIA battery notifications/responses may contain a subset of components. Preserve
        // the last value for components not present in this packet instead of turning them
        // into 0/disconnected. This keeps the three-battery UI stable.
        result.left?.let {
            lastKnownLeftBattery = it.level
            lastKnownLeftCharging = it.isCharging
        }
        result.right?.let {
            lastKnownRightBattery = it.level
            lastKnownRightCharging = it.isCharging
        }
        result.case?.let {
            lastKnownCaseBattery = it.level
            lastKnownCaseCharging = it.isCharging
        }

        val previous = if (::currentBatteryParams.isInitialized) currentBatteryParams else BatteryParams()
        val left = result.left?.let { PodParams(it.level, it.isCharging, true, 0) }
            ?: previous.left?.takeIf { it.isConnected }
            ?: PodParams(lastKnownLeftBattery, lastKnownLeftCharging, lastKnownLeftBattery > 0, 0)
        val right = result.right?.let { PodParams(it.level, it.isCharging, true, 0) }
            ?: previous.right?.takeIf { it.isConnected }
            ?: PodParams(lastKnownRightBattery, lastKnownRightCharging, lastKnownRightBattery > 0, 0)
        val case = result.case?.let { PodParams(it.level, it.isCharging, true, 0) }
            ?: previous.case?.takeIf { it.isConnected }
            ?: PodParams(lastKnownCaseBattery, lastKnownCaseCharging, lastKnownCaseBattery > 0, 0)

        Log.i(
            TAG,
            "PUDDING battery snapshot left=${left.battery}/${left.isConnected} " +
                    "right=${right.battery}/${right.isConnected} case=${case.battery}/${case.isConnected}"
        )

        val shouldShowToast = !mShowedConnectedToast
        if (shouldShowToast) {
            // Wait until at least one connected ear has valid battery data
            val hasValidData = (left.isConnected && left.battery > 0) ||
                    (right.isConnected && right.battery > 0)
            if (!hasValidData) return
        }

        val batteryParams = BatteryParams(left, right, case)
        currentBatteryParams = batteryParams

        if (shouldShowToast) {
            changeUIConnectionState("connected")
            sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_CONNECTED) {
                this.putExtra("address", mDevice.address)
                this.putExtra("device_name", mDevice.name ?: cachedDeviceName)
            }
            sendExternalPodsStatusBroadcast(OppoPodsAction.ACTION_PODS_CONNECTED) {
                putExtra("device_name", mDevice.name ?: cachedDeviceName)
            }
            // The temporary module island is a self-drawn focus notification, so it may
            // only be emitted in ISLAND_MODE_MODULE. In ISLAND_MODE_OFFICIAL the native
            // Xiaomi island is kept alive by BluetoothUpstreamHeadsetHook, and posting our
            // own focus notification there would be a second writer for the same focus
            // slot. ISLAND_MODE_MODULE also swallows the native island, so exactly one
            // island exists in either mode.
            if (ConfigManager.islandMode() == ConfigManager.ISLAND_MODE_MODULE) {
                MiuiStrongToastUtil.showPodsBatteryToastByMiuiBt(mContext!!, batteryParams, mDevice)
            }
            mShowedConnectedToast = true
        }
        MiuiStrongToastUtil.showPodsNotificationByMiuiBt(mContext!!, batteryParams, mDevice)
        changeUIBatteryStatus(batteryParams)

        lastTempBatt = if (left.isConnected && right.isConnected)
            minOf(left.battery, right.battery)
        else if (left.isConnected)
            left.battery
        else if (right.isConnected)
            right.battery
        else SystemApisUtils.BATTERY_LEVEL_UNKNOWN

        setRegularBatteryLevel(lastTempBatt)
    }

    private val routeCallback = object : MediaRouter2.RouteCallback() {
        override fun onRoutesUpdated(routes: List<MediaRoute2Info>) {
            Log.v(TAG) { "routes updated: $routes" }
            this@DeviceSession.routes = routes
        }
    }

    private fun startRoutesScan() {
        if (routeScanStarted) return
        val executor = Executor { p0 ->
            CoroutineScope(Dispatchers.IO).launch { p0?.run() }
        }
        val preferredFeature = listOf(MediaRoute2Info.FEATURE_LIVE_AUDIO, MediaRoute2Info.FEATURE_LIVE_VIDEO)
        mediaRouter.registerRouteCallback(executor, routeCallback, RouteDiscoveryPreference.Builder(preferredFeature, true).build())
        scanToken = mediaRouter.requestScan(MediaRouter2.ScanRequest.Builder().build())
        routeScanStarted = true
    }

    private fun stopRoutesScan() {
        scanToken?.let { mediaRouter.cancelScanRequest(it) }
        if (routeScanStarted) {
            mediaRouter.unregisterRouteCallback(routeCallback)
            routeScanStarted = false
        }
    }

    /**
     * The official client opens an insecure RFCOMM socket (ConnectionThread.createSocket).
     * The secure variant stays as a fallback for earbuds whose SPP channel insists on it.
     */
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket {
        val uuid = UUID.fromString(commandTable().sppUuid)
        val insecure = device.createInsecureRfcommSocketToServiceRecord(uuid)
        try {
            insecure.connect()
            return insecure
        } catch (insecureFailure: IOException) {
            runCatching { insecure.close() }
            Log.d(TAG, "insecure RFCOMM socket failed (${insecureFailure.message.orEmpty()}), retrying secure")
        }
        return device.createRfcommSocketToServiceRecord(uuid).also { it.connect() }
    }

    /** True while this session holds [device] as its earbud, connected or reconnecting. */
    fun isTracking(device: BluetoothDevice): Boolean =
        isConnected && ::mDevice.isInitialized && mDevice.address.equals(device.address, ignoreCase = true)

    /** True while this session is bound to an earbud at all (connected or waiting to reconnect). */
    fun hasActiveSession(): Boolean = isConnected && ::mDevice.isInitialized

    fun connectPod(context: Context, device: BluetoothDevice, prefs: SharedPreferences, appRequested: Boolean = false) {
        connectionJob?.cancel()
        reconnectJob?.cancel()
        readerJob?.cancel()
        closeSocketOnly()
        mContext = context
        mDevice = device
        mPrefs = prefs
        cachedDeviceName = device.name ?: ""
        // Never carry a partial battery snapshot from a previous RFCOMM session into a
        // fresh PUDDING connection. The official app polls GAIA battery repeatedly and
        // receives LEFT(1), RIGHT(2) and CASE(3) independently.
        currentBatteryParams = BatteryParams()
        lastKnownLeftBattery = 0
        lastKnownRightBattery = 0
        lastKnownCaseBattery = 0
        lastKnownLeftCharging = false
        lastKnownRightCharging = false
        lastKnownCaseCharging = false
        if (appRequested) {
            markAppUiActive()
        }
        ConfigManager.refreshFromPrefs(mPrefs)
        Log.d(TAG, "Adaptive support initial: ${currentCapabilities().adaptiveSupported}")
        Log.d(TAG, "RFCOMM UUID: ${commandTable().sppUuid}")
        // transportType in the official app is not a server-side per-model table: it comes
        // from the local Bluetooth stack (BluetoothDevice.getType(), 1=CLASSIC/2=LE/3=DUAL)
        // and is passed from Dart back into native. GAIA-over-BLE is not implemented in this
        // build, so the actual link is always SPP; log the detected local type for accuracy.
        val profile = DeviceRegistry.profileFor(cachedDeviceName)
        val localTransport = when (device.type) {
            android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE -> "LOW_ENERGY"
            android.bluetooth.BluetoothDevice.DEVICE_TYPE_DUAL -> "DUAL"
            else -> "CLASSIC"
        }
        RfcommLog.i(
            mContext,
            TAG,
            "identify: name='$cachedDeviceName' address=${device.address} " +
                "bluetoothType=${device.type}($localTransport) " +
                "model=${profile.id} verified=${profile.verified} " +
                "officialTransport=$localTransport link=CLASSIC (GAIA over BLE not implemented)",
        )

        if (!receiverRegistered) {
            context.registerReceiver(broadcastReceiver, IntentFilter().apply {
                this.addAction(OppoPodsAction.ACTION_ANC_SELECT)
                this.addAction(OppoPodsAction.ACTION_PODS_UI_INIT)
                this.addAction(OppoPodsAction.ACTION_PODS_UI_CLOSED)
                this.addAction(OppoPodsAction.ACTION_REFRESH_STATUS)
                this.addAction(OppoPodsAction.ACTION_GET_PODS_MAC)
                this.addAction(OppoPodsAction.ACTION_TRANSPARENCY_VOCAL_ENHANCEMENT_SET)
                this.addAction(OppoPodsAction.ACTION_SPATIAL_AUDIO_SET)
                this.addAction(OppoPodsAction.ACTION_EQ_PRESET_SET)
                this.addAction(OppoPodsAction.ACTION_GAIN_LEVEL_SET)
                this.addAction(OppoPodsAction.ACTION_LED_STATE_SET)
                this.addAction(OppoPodsAction.ACTION_PROMPT_TONE_SET)
                this.addAction(OppoPodsAction.ACTION_PROMPT_VOLUME_SET)
                this.addAction(OppoPodsAction.ACTION_HEAD_TRACKING_SET)
                this.addAction(OppoPodsAction.ACTION_LHDC_SET)
                this.addAction(OppoPodsAction.ACTION_LC3_SET)
                this.addAction(OppoPodsAction.ACTION_LDAC_SET)
                this.addAction(OppoPodsAction.ACTION_DUAL_CONNECTION_SET)
                this.addAction(OppoPodsAction.ACTION_CYCLE_ANC)
                this.addAction(OppoPodsAction.ACTION_CONFIG_CHANGED)
                this.addAction(OppoPodsAction.ACTION_OFFICIAL_APP_PRESENCE)
                this.addAction(OppoPodsAction.ACTION_RFCOMM_LOG_CONNECT)
                this.addAction(OppoPodsAction.ACTION_RFCOMM_LOG_DISCONNECT)
                this.addAction(OppoPodsAction.ACTION_RFCOMM_LOG_CLEAR)
                this.addAction(OppoPodsAction.ACTION_RFCOMM_DEBUG_SEND)
            }, Context.RECEIVER_EXPORTED)
            receiverRegistered = true
        }

        MediaControl.mContext = mContext
        mediaRouter = MediaRouter2.getInstance(mContext!!)
        startRoutesScan()

        isConnected = true
        changeUIConnectionState("connecting")

        // Decide whether the official app currently owns the channel before opening RFCOMM.
        evaluateYield()
        connectRfcomm(initialDelayMs = 500L)

    }

    private fun sendExternalPodsStatusBroadcast(action: String, fill: Intent.() -> Unit = {}) {
        val ctx = mContext ?: return
        listOf("com.milink.service", "com.xiaomi.bluetooth", "com.android.settings").forEach { targetPackage ->
            Intent(action).apply {
                if (::mDevice.isInitialized) {
                    putExtra("address", mDevice.address)
                    putExtra("device_name", mDevice.name ?: cachedDeviceName)
                }
                fill()
                setPackage(targetPackage)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                ctx.sendBroadcast(this)
            }
        }
    }

    /**
     * Re-evaluate the official-app lease and enter/leave the yielded state.
     * Idempotent: safe to call from heartbeats, config changes, connect and the watch loop.
     */
    fun evaluateYield() {
        val enabled = ConfigManager.current().yieldToOfficialApp
        val prefsLastSeen = if (::mPrefs.isInitialized)
            mPrefs.getLong(YieldPolicy.PREF_KEY_OFFICIAL_APP_LAST_SEEN_MS, 0L) else 0L
        // PRESENCE broadcasts are delivered in-process and are authoritative (no
        // dependency on RemotePreferences writes from another process propagating).
        // Fall back to the prefs lease only when no broadcast has been received yet.
        val lastSeen = if (officialAppLastSeenMs > 0L) officialAppLastSeenMs else prefsLastSeen
        val officialAlive = YieldPolicy.officialAlive(SystemClock.elapsedRealtime(), lastSeen)
        val headsetConnected = isConnected && ::mDevice.isInitialized
        val shouldYield = YieldPolicy.shouldYield(enabled, officialAlive, headsetConnected)
        if (shouldYield && !yielded) {
            yieldControl()
        } else if (!shouldYield && yielded) {
            resumeControl()
        }
    }

    /** Record that the official app is alive in this process, then re-evaluate. */
    fun noteOfficialAppPresence() {
        officialAppLastSeenMs = SystemClock.elapsedRealtime()
        evaluateYield()
    }

    private fun yieldControl() {
        yielded = true
        connectionJob?.cancel()
        reconnectJob?.cancel()
        readerJob?.cancel()
        reconnectPending = false
        closeSocketOnly()
        Log.i(TAG, "control -> official app (lease fresh)")
        // Drop the MIUI bluetooth card: it would otherwise keep showing the last battery/ANC
        // snapshot we pushed, which is stale once the official app owns the channel.
        runCatching {
            val ctx = mContext
            if (ctx != null && ::mDevice.isInitialized) {
                cancelPodsNotificationByMiuiBt(ctx, mDevice)
            }
        }.onFailure { Log.w(TAG, "cancel pods notification on yield skipped", it) }
        sendControlStateBroadcast(OppoPodsAction.ACTION_CONTROL_YIELDED)
        yieldWatchJob?.cancel()
        yieldWatchJob = CoroutineScope(Dispatchers.IO).launch {
            while (yielded) {
                delay(YieldPolicy.YIELD_CHECK_INTERVAL_MS)
                evaluateYield()
            }
        }
    }

    private fun resumeControl() {
        yielded = false
        yieldWatchJob?.cancel()
        yieldWatchJob = null
        Log.i(TAG, "official app -> control (lease expired)")
        sendControlStateBroadcast(OppoPodsAction.ACTION_CONTROL_RESUMED)
        if (isConnected && ::mDevice.isInitialized) {
            connectRfcomm(initialDelayMs = 800L)
        }
    }

    /** Notify every L2 status consumer, including the bluetooth process itself. */
    private fun sendControlStateBroadcast(action: String) {
        val ctx = mContext ?: return
        listOf(
            "com.milink.service",
            "com.xiaomi.bluetooth",
            "com.android.settings",
            "com.android.bluetooth",
        ).forEach { targetPackage ->
            Intent(action).apply {
                if (::mDevice.isInitialized) {
                    putExtra("address", mDevice.address)
                    putExtra("device_name", mDevice.name ?: cachedDeviceName)
                }
                setPackage(targetPackage)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                ctx.sendBroadcast(this)
            }
        }
    }

    private fun Intent.putBatteryExtras(status: BatteryParams) {
        putExtra("left_battery", status.left?.battery ?: 0)
        putExtra("left_charging", status.left?.isCharging == true)
        putExtra("left_connected", status.left?.isConnected == true)
        putExtra("right_battery", status.right?.battery ?: 0)
        putExtra("right_charging", status.right?.isCharging == true)
        putExtra("right_connected", status.right?.isConnected == true)
        putExtra("case_battery", status.case?.battery ?: 0)
        putExtra("case_charging", status.case?.isCharging == true)
        putExtra("case_connected", status.case?.isConnected == true)
    }

    private fun Intent.putWearStatusExtras(status: WearStatus) {
        putExtra("left_wear_status", status.left?.value ?: -1)
        putExtra("right_wear_status", status.right?.value ?: -1)
        putExtra("case_wear_status", status.case?.value ?: -1)
    }

    private fun mergeWearStatus(current: WearStatus, update: WearStatus): WearStatus {
        return WearStatus(
            left = update.left ?: current.left,
            right = update.right ?: current.right,
            case = update.case ?: current.case
        )
    }

    private fun connectRfcomm(initialDelayMs: Long = 0L) {
        connectionJob?.cancel()
        connectionJob = CoroutineScope(Dispatchers.IO).launch {
            if (initialDelayMs > 0) delay(initialDelayMs)
            if (!isConnected || !::mDevice.isInitialized) return@launch
            if (yielded) {
                Log.d(TAG, "RFCOMM connect skipped while yielded")
                return@launch
            }
            closeSocketOnly()
            try {
                val connectStartedAtMs = SystemClock.elapsedRealtime()
                val newSocket = openRfcommSocket(mDevice)
                // A yield may have landed while connect() was blocking (cancellation
                // does not interrupt the blocking call). Never keep a socket the
                // official app is trying to own, and never start a reader after
                // closeSocketOnly() ran in yieldControl().
                if (yielded) {
                    runCatching { newSocket.close() }
                    Log.d(TAG, "RFCOMM socket released: yielded during connect")
                    return@launch
                }
                socket = newSocket
                reconnectAttempts.set(0)
                reconnectPending = false
                Log.d(TAG) {
                    "RFCOMM connected! uuid=${commandTable().sppUuid} " +
                        "in ${SystemClock.elapsedRealtime() - connectStartedAtMs}ms"
                }
                RfcommLog.i(mContext, TAG) {
                    "connected uuid=${commandTable().sppUuid} " +
                        "in ${SystemClock.elapsedRealtime() - connectStartedAtMs}ms"
                }
                changeUIConnectionState("connecting")

                startPacketReader(newSocket.inputStream)

                // The transport is up. The UI is told at once, as before at the end of the
                // fixed burst; the official app likewise knows a device from its Bluetooth
                // profiles before any GAIA answer. The battery toast keeps waiting for the
                // first battery answer until the opening queries have been sent.
                changeUIConnectionState("connected")
                sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_CONNECTED) {
                    putExtra("address", mDevice.address)
                    putExtra("device_name", mDevice.name ?: cachedDeviceName)
                }
                sendExternalPodsStatusBroadcast(OppoPodsAction.ACTION_PODS_CONNECTED) {
                    putExtra("device_name", mDevice.name ?: cachedDeviceName)
                }

                // Ask for the battery as soon as the transport is up instead of waiting for
                // the opening sequence. Both consumers can read the same answer: the handshake
                // inbox gets a non-blocking copy while the report is still parsed normally, so
                // the island/notification appears within a few hundred ms of the connection.
                CoroutineScope(Dispatchers.IO).launch {
                    delay(EARLY_BATTERY_PROBE_DELAY_MS)
                    if (!isConnected || socket == null) return@launch
                    if (mShowedConnectedToast) return@launch
                    queryBatterySequence()
                }

                // Every connection negotiates again and reads the feature list afresh
                // (official: VendorHandler.start -> fetchFeatures on each connect).
                batteryIds = null
                val inbox = Channel<GaiaPacket>(Channel.UNLIMITED)
                handshakeInbox = inbox
                runOpeningSequence(inbox)
            } catch (e: IOException) {
                Log.e(TAG, "RFCOMM connect failed", e)
                changeUIConnectionState("error")
                scheduleReconnect("connect failed")
            }
        }
    }

    /** Commands go out in frames of the negotiated protocol version. */
    private fun frame(payload: ByteArray): ByteArray = GaiaTransport.frame(frameVersion, payload)

    /**
     * The official opening sequence — negotiate the GAIA version, read the feature list,
     * register for the features that are driven — followed by status queries limited to
     * what the earbud reported. Any failure falls back to the fixed query burst that every
     * model worked with so far, ungated and on the strength of the model table.
     */
    private suspend fun runOpeningSequence(inbox: Channel<GaiaPacket>) {
        val table = commandTable()
        handshakeActive = true
        // Frames are v4 until the negotiation says otherwise; a failed negotiation leaves it there.
        frameVersion = GaiaTransport.PROTOCOL_V4
        try {
            val machine = GaiaHandshake(negotiateRequest = table.queryGaiaVersion)
            val runner = GaiaHandshakeRunner(
                nowMs = { SystemClock.elapsedRealtime() },
                awaitPacket = { waitMs ->
                    inbox.tryReceive().getOrNull() ?: withTimeoutOrNull(waitMs) { inbox.receive() }
                },
                send = { version, payload, _ -> sendPacketSafe(GaiaTransport.frame(version, payload)) },
                spaceSendsMs = { delay(GaiaHandshake.REGISTRATION_SPACING_MS) },
                note = { Log.d(TAG, "handshake: $it") },
            )
            when (val outcome = runner.run(machine)) {
                is GaiaHandshake.Output.Complete -> {
                    frameVersion = outcome.frameVersion
                    val snapshot = outcome.snapshot
                    DeviceRegistry.recordSupportedFeatures(deviceName(), snapshot)
                    val summary = snapshot.features.entries.joinToString(" ") { "0x%02X=%d".format(it.key, it.value) }
                    val refused = snapshot.registration.filterValues { it == FeatureRegistration.FAILED }.keys
                    RfcommLog.i(
                        mContext,
                        TAG,
                        "handshake complete: api=${outcome.apiVersion.apiVersionMajor}.${outcome.apiVersion.apiVersionMinor} " +
                            "protocol=${outcome.apiVersion.protocolVersion} features=[$summary]" +
                            (if (refused.isEmpty()) "" else " refused=$refused") +
                            (if (snapshot.registrationSupported) "" else " registration unanswered"),
                    )
                    // Replays the connection state, now carrying the snapshot for the app process.
                    changeUIConnectionState("connected")
                    sendStatusQueryPackets(immediateReconnect = false)
                }

                is GaiaHandshake.Output.Fail -> {
                    DeviceRegistry.clearSupportedFeatures(deviceName())
                    RfcommLog.w(mContext, TAG, "handshake failed: ${outcome.failure}; fixed query sequence used instead")
                    sendLegacyOpeningQueries()
                }

                is GaiaHandshake.Output.Send -> Unit
                is GaiaHandshake.Output.Note -> Unit
            }
        } finally {
            handshakeActive = false
            handshakeInbox = null
        }
    }

    /** Fixed query burst that every model worked with before the opening sequence existed. */
    private suspend fun sendLegacyOpeningQueries() {
        delay(180)
        // Negotiate GAIA with a v1 API-version request, then use v4 for the commands.
        sendPacketSafe(GaiaTransport.v1(commandTable().queryGaiaVersion))
        delay(180)
        sendPacketSafe(frame(commandTable().queryNoiseMode))
        delay(100)
        sendPacketSafe(frame(commandTable().queryGainLevel))
        delay(100)
        sendPacketSafe(frame(commandTable().queryLedState))
        delay(100)
        queryBatterySequence()
        // Do NOT latch mShowedConnectedToast here: the battery report usually arrives
        // after this point, and latching first would swallow the once-per-connection
        // island entirely. The latch is only set when the island is actually emitted.
    }

    // No periodic RFCOMM polling. ANC changes are consumed from the earbud's GAIA
    // notifications/echoes. Fresh status is queried only on connect, when a UI/system page
    // explicitly opens/refreshes, or when a real ANC change triggers a battery refresh.

    private fun scheduleReconnect(reason: String, immediate: Boolean = false) {
        if (yielded) return
        if (!isConnected || !::mDevice.isInitialized || mContext == null) return
        RfcommLog.w(mContext, TAG, "schedule reconnect reason=$reason immediate=$immediate")
        closeSocketOnly()
        reconnectPending = true
        if (immediate) {
            if (connectionJob?.isActive == true) {
                Log.d(TAG, "immediate RFCOMM reconnect skipped: connecting reason=$reason")
                return
            }
            Log.d(TAG, "immediate RFCOMM reconnect reason=$reason")
            reconnectJob?.cancel()
            reconnectJob = null
            reconnectPending = false
            connectRfcomm()
            return
        }
        if (reconnectJob?.isActive == true) {
            Log.d(TAG, "RFCOMM reconnect already scheduled reason=$reason")
            return
        }
        val attempt = reconnectAttempts.incrementAndGet()
        // The official client's first retries come quickly (ConnectionRequest.onError:
        // two more attempts, 400 ms apart); only then does its reconnection delegate
        // back off to seconds.
        val delayMs = if (attempt <= QUICK_RECONNECT_ATTEMPTS) QUICK_RECONNECT_DELAY_MS else AUTO_RECONNECT_DELAY_MS
        Log.d(TAG, "schedule RFCOMM reconnect reason=$reason attempt=$attempt delay=${delayMs}ms")
        reconnectJob = CoroutineScope(Dispatchers.IO).launch {
            delay(delayMs)
            reconnectJob = null
            reconnectPending = false
            connectRfcomm()
        }
    }

    private fun reconnectNowForRequest(reason: String) {
        if (socket != null && !reconnectPending) return
        scheduleReconnect(reason, immediate = true)
    }

    private fun closeSocketOnly() {
        readerJob?.cancel()
        readerJob = null
        decoder.reset()
        handshakeInbox = null
        try {
            socket?.close()
        } catch (_: IOException) {}
        socket = null
    }

    private fun startPacketReader(inputStream: InputStream) {
        readerJob?.cancel()
        readerJob = CoroutineScope(Dispatchers.IO).launch {
            val buffer = ByteArray(1024)
            try {
                while (isConnected) {
                    val bytesRead = inputStream.read(buffer)
                    if (bytesRead > 0) {
                        val chunk = buffer.copyOfRange(0, bytesRead)
                        RfcommLog.d(mContext, "RFCOMM/RX") { chunk.toHexString(HexFormat.UpperCase) }
                        decoder.feed(chunk).forEach(::handleGaiaPayload)
                    } else if (bytesRead == -1) {
                        Log.d(TAG, "RFCOMM stream ended")
                        RfcommLog.w(mContext, TAG, "stream ended")
                        scheduleReconnect("stream ended")
                        break
                    }
                }
            } catch (e: IOException) {
                if (isConnected) {
                    Log.e(TAG, "RFCOMM read error", e)
                    RfcommLog.e(mContext, TAG, "read error: ${e.message.orEmpty()}")
                    scheduleReconnect("read error")
                }
            }
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun handleGaiaPayload(payload: ByteArray) {
        describeGaiaFrame(payload)?.let { frame ->
            RfcommLog.d(mContext, "RFCOMM/FRAME") { frame }
            Log.d(TAG) { "GAIA frame: $frame" }
        }
        Log.v(TAG, "GAIA payload: ${payload.toHexString(HexFormat.UpperCase)}")
        // While the opening sequence runs every packet is handed to it first. The reader
        // thread stays the only writer here, and normal handling goes on below.
        if (handshakeActive) {
            GaiaPacket.decode(payload)?.let { handshakeInbox?.trySend(it) }
        }
        when (val report = commandTable().parse(payload)) {
            is GaiaReport.AncMode -> {
                // After an app-originated SET we already show the optimistic value. Some
                // AUDIO_CURATION devices echo a stale/GET-style value in the follow-up
                // query, which previously bounced the UI back until a second tap. Ignore
                // any contradictory report inside the short write-confirm grace window;
                // a matching report just confirms our optimistic value.
                if (ancWriteExpectedUi >= 0 &&
                    SystemClock.elapsedRealtime() < ancWriteGraceUntilMs &&
                    report.uiStatus != ancWriteExpectedUi
                ) {
                    Log.i(
                        TAG,
                        "ANC: ignoring contradictory report ui=${report.uiStatus} " +
                            "during write-confirm grace (expected=$ancWriteExpectedUi)",
                    )
                } else {
                    val previousAnc = currentAnc
                    currentAnc = report.uiStatus
                    ancWriteGraceUntilMs = 0L
                    ancWriteExpectedUi = -1
                    changeUIAncStatus(currentAnc)
                    Log.i(TAG, "noise mode: ui=${report.uiStatus} wire=${report.wire} previous=$previousAnc")
                    // A mode change made outside HyperDrop (e.g. an earbud long-press) refreshes
                    // battery immediately. App-originated SETs update currentAnc first, so their
                    // echo does not trigger an extra battery query.
                    if (previousAnc != currentAnc) queryBattery()
                }
            }
            is GaiaReport.Battery -> {
                val left = report.left?.let { BatteryParser.BatteryInfo(it, false) }
                val right = report.right?.let { BatteryParser.BatteryInfo(it, false) }
                val case = report.case?.let { BatteryParser.BatteryInfo(it, false) }
                if (left != null || right != null || case != null) {
                    handleBatteryChanged(BatteryParser.BatteryResult(left, right, case))
                    Log.i(TAG, "battery: left=${report.left} right=${report.right} case=${report.case}")
                }
            }
            is GaiaReport.GainLevel -> {
                currentGainLevel = report.uiValue
                changeUIGainLevel(currentGainLevel)
                Log.i(TAG, "gain level: ui=${report.uiValue} wire=${report.wire}")
            }
            is GaiaReport.LedEnabled -> {
                currentLedEnabled = report.enabled
                changeUILedState(currentLedEnabled)
                Log.i(TAG, "LED enabled: $currentLedEnabled")
            }
            is GaiaReport.SpatialAudio -> {
                currentSpatialAudioMode = if (report.enabled) 1 else 0
                changeUISpatialAudioStatus(currentSpatialAudioMode)
                Log.i(TAG, "spatial audio: ${report.enabled}")
            }
            is GaiaReport.HeadTracking -> {
                currentHeadTrackingEnabled = report.enabled
                changeUIHeadTracking(report.enabled)
                Log.i(TAG, "head tracking: ${report.enabled}")
            }
            is GaiaReport.VoiceConfig -> {
                currentPromptToneEnabled = report.enabled
                currentPromptVolume = report.volume
                currentVoiceIndex = report.index
                changeUIPromptTone(report.enabled, report.volume, report.index)
                Log.i(
                    TAG,
                    "voice config: enabled=${report.enabled} volume=${report.volume} index=${report.index}",
                )
            }
            is GaiaReport.Lhdc -> {
                // An LHDC switch drops the RFCOMM link; during the write-confirm grace a
                // transient OFF report is a reconnect artifact, not a real state change.
                if (report.enabled != currentLhdcEnabled &&
                    !report.enabled &&
                    SystemClock.elapsedRealtime() < lhdcWriteGraceUntilMs
                ) {
                    Log.i(TAG, "LHDC: ignoring transient OFF during reconnect grace")
                } else {
                    // Any GAIA answer proves the codec exists; report.enabled is only the
                    // current switch state. DeviceRegistry also ignores verified models.
                    DeviceRegistry.recordObservedCodec(
                        deviceName(),
                        DeviceRegistry.ObservedCodec.LHDC,
                        true,
                    )
                    currentLhdcEnabled = report.enabled
                    lhdcWriteGraceUntilMs = 0L
                    changeUILhdc(report.enabled, answered = true)
                    Log.i(TAG) { "LHDC: ${report.enabled} raw=${payload.toHexString(HexFormat.UpperCase)}" }
                }
            }
            is GaiaReport.Lc3 -> {
                // Like LHDC, an LC3 codec switch can drop the link; ignore a transient
                // OFF report during the write-confirm grace window.
                if (report.enabled != currentLc3Enabled &&
                    !report.enabled &&
                    SystemClock.elapsedRealtime() < lc3WriteGraceUntilMs
                ) {
                    Log.i(TAG, "LC3: ignoring transient OFF during reconnect grace")
                } else {
                    // Any GAIA answer proves the codec exists; report.enabled is only the
                    // current switch state. DeviceRegistry also ignores verified models.
                    DeviceRegistry.recordObservedCodec(
                        deviceName(),
                        DeviceRegistry.ObservedCodec.LC3,
                        true,
                    )
                    currentLc3Enabled = report.enabled
                    lc3WriteGraceUntilMs = 0L
                    changeUILc3(report.enabled, answered = true)
                    Log.i(TAG) { "LC3: ${report.enabled} raw=${payload.toHexString(HexFormat.UpperCase)}" }
                }
            }
            is GaiaReport.Ldac -> {
                // LDAC is also a codec switch on the same feature; ignore transient OFF.
                if (report.enabled != currentLdacEnabled &&
                    !report.enabled &&
                    SystemClock.elapsedRealtime() < ldacWriteGraceUntilMs
                ) {
                    Log.i(TAG, "LDAC: ignoring transient OFF during reconnect grace")
                } else {
                    // Any GAIA answer proves the codec exists; report.enabled is only the
                    // current switch state. DeviceRegistry also ignores verified models.
                    DeviceRegistry.recordObservedCodec(
                        deviceName(),
                        DeviceRegistry.ObservedCodec.LDAC,
                        true,
                    )
                    currentLdacEnabled = report.enabled
                    ldacWriteGraceUntilMs = 0L
                    changeUILdac(report.enabled, answered = true)
                    Log.i(TAG) { "LDAC: ${report.enabled} raw=${payload.toHexString(HexFormat.UpperCase)}" }
                }
            }
            is GaiaReport.DualConnection -> {
                if (report.enabled != currentDualConnectionEnabled &&
                    !report.enabled &&
                    SystemClock.elapsedRealtime() < dualWriteGraceUntilMs
                ) {
                    Log.i(TAG, "dual connection: ignoring transient OFF during reconnect grace")
                } else {
                    currentDualConnectionEnabled = report.enabled
                    dualWriteGraceUntilMs = 0L
                    changeUIDualConnection(report.enabled)
                    Log.i(TAG, "dual connection: ${report.enabled}")
                }
            }
            is GaiaReport.SupportedFeatures -> {
                Log.i(TAG, "supported features: ${report.features} hasMore=${report.hasMore}")
                // The opening sequence pages through the list itself and stores the
                // complete result; this walker only serves the legacy query burst.
                if (handshakeActive) return
                DeviceRegistry.recordObservedFeatures(deviceName(), report.features)
                // Hands the ids to the app process, which keeps its own copy of the list.
                changeUIConnectionState(currentConnectionState())
                // Walk follow-up pages until the device says it has no more, with a hard
                // cap so a malformed "always more" device cannot loop forever.
                if (report.hasMore && featurePageCount.get() < MAX_FEATURE_PAGES) {
                    commandTable().querySupportedFeaturesNext?.let { next ->
                        val page = featurePageCount.incrementAndGet()
                        CoroutineScope(Dispatchers.IO).launch {
                            delay(100)
                            sendPacketSafe(frame(next), "supported features page $page")
                        }
                    }
                }
            }
            is GaiaReport.SupportedBatteries -> {
                val ids = report.ids.toIntArray()
                RfcommLog.i(mContext, TAG) { "supported batteries: ${report.ids}" }
                batteryIds = ids
                // Official order: GET_SUPPORTED_BATTERIES, then GET_BATTERY_LEVELS for
                // exactly the ids that were named (V3BatteryPlugin.fetchBatteryLevels).
                CoroutineScope(Dispatchers.IO).launch {
                    sendPacketSafe(frame(commandTable().queryBatteryLevels(ids)), "battery levels query")
                }
                batteryIdsAnswer?.complete(ids)
            }
            is GaiaReport.Error -> {
                Log.d(
                    TAG,
                    "GAIA error: feature=0x%02X command=0x%02X status=%d".format(report.feature, report.command, report.status),
                )
            }
            is GaiaReport.GaiaNegotiation -> {
                Log.d(TAG) { "GAIA negotiation response: ${report.apiVersion ?: payload.toHexString(HexFormat.UpperCase)}" }
            }
            GaiaReport.Unknown -> {
                Log.d(TAG) { "Unhandled GAIA payload: ${payload.toHexString(HexFormat.UpperCase)}" }
            }
        }
    }

    fun disconnectedPod(context: Context, device: BluetoothDevice) {
        isConnected = false
        yielded = false
        yieldWatchJob?.cancel()
        yieldWatchJob = null
        connectionJob?.cancel()
        reconnectJob?.cancel()
        readerJob?.cancel()
        reconnectAttempts.set(0)
        reconnectPending = false

        closeSocketOnly()

        mContext?.let {
            stopRoutesScan()
            cancelPodsNotificationByMiuiBt(context, device)
            sendAppStatusBroadcast(OppoPodsAction.ACTION_PODS_DISCONNECTED) {
                putExtra("address", device.address)
            }
            if (receiverRegistered) {
                it.unregisterReceiver(broadcastReceiver)
                receiverRegistered = false
            }
        }

        mShowedConnectedToast = false
        currentWearStatus = WearStatus()
        currentAnc = 1
        currentSmartAncLevel = -1
        currentTransparencyVocalEnhancement = false
        currentSpatialAudioMode = SpatialAudioMode.OFF
        currentEqPreset = -1
        currentGainLevel = DEFAULT_GAIN_LEVEL
        currentLedEnabled = true
        lastKnownLeftBattery = 0
        lastKnownRightBattery = 0
        lastKnownCaseBattery = 0
        lastKnownLeftCharging = false
        lastKnownRightCharging = false
        lastKnownCaseCharging = false
        currentBatteryParams = BatteryParams()
        changeUIConnectionState("disconnected")
        cachedDeviceName = ""
        mContext = null
        MediaControl.mContext = null
    }

    private fun sendPacketSafe(packet: ByteArray, requestReason: String? = null) {
        if (yielded) {
            Log.d(TAG, "dropped GAIA write while yielded")
            return
        }
        if (requestReason != null) reconnectNowForRequest(requestReason)
        try {
            val currentSocket = socket ?: run {
                RfcommLog.w(mContext, "RFCOMM/TX") { "socket null: ${packet.toHexString(HexFormat.UpperCase)}" }
                scheduleReconnect("socket null before send", immediate = requestReason != null)
                return
            }
            noteTxForPairing(packet)
            RfcommLog.d(mContext, "RFCOMM/TX") { packet.toHexString(HexFormat.UpperCase) }
            // Several coroutines write to the one socket; a frame must never be interleaved
            // with another.
            synchronized(writeLock) {
                currentSocket.outputStream.write(packet)
                currentSocket.outputStream.flush()
            }
        } catch (e: IOException) {
            Log.e(TAG, "Send packet failed", e)
            RfcommLog.e(mContext, TAG, "send failed: ${e.message.orEmpty()}")
            scheduleReconnect("send error", immediate = requestReason != null)
        }
    }

    /** Records the GAIA cmd/sub of an outgoing framed packet for [GaiaPairing] TX/RX correlation. */
    private fun noteTxForPairing(packet: ByteArray) {
        // Frame: FF <ver> <flags> <len> <payload=00 1D <cmd> <sub> ...>
        if (packet.size < 8 || packet[0] != GaiaTransport.SOF.toByte()) return
        if (packet[4] != 0x00.toByte() || packet[5] != 0x1D.toByte()) return
        GaiaPairing.noteTx(
            packet[6].toInt() and 0xFF,
            packet[7].toInt() and 0xFF,
            SystemClock.elapsedRealtime(),
        )
    }

    /** Hex + `cmd sub` prefix + pairing annotation for one decoded GAIA payload, or null for non-GAIA bytes. */
    @OptIn(ExperimentalStdlibApi::class)
    private fun describeGaiaFrame(payload: ByteArray): String? {
        if (payload.size < 4 || payload[0] != 0x00.toByte() || payload[1] != 0x1D.toByte()) return null
        val cmd = payload[2].toInt() and 0xFF
        val sub = payload[3].toInt() and 0xFF
        val note = GaiaPairing.noteRx(cmd, sub, SystemClock.elapsedRealtime())
        return buildString {
            append(String.format("%02X %02X ", cmd, sub))
            append(payload.toHexString(HexFormat.UpperCase))
            note?.let {
                append(" — ")
                append(it)
            }
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun sendDebugHex(hex: String) {
        val normalized = hex.filterNot { it.isWhitespace() || it == ':' || it == '-' }
        if (normalized.isEmpty() || normalized.length % 2 != 0 || !normalized.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            RfcommLog.e(mContext, "RFCOMM/DEBUG") { "invalid HEX: $hex" }
            return
        }
        val bytes = normalized.hexToByteArray()
        // Accept both full frames (FF ...) and bare payloads (00 1D <cmd> <sub> ...);
        // bare payloads are wrapped with the v4 framer automatically.
        val isFullFrame = bytes.size >= 2 && bytes[0] == GaiaTransport.SOF.toByte()
        val packet = if (isFullFrame) bytes else {
            if (bytes.size < 4) {
                RfcommLog.e(mContext, "RFCOMM/DEBUG") { "payload too short (need 00 1D cmd sub ...): $hex" }
                return
            }
            GaiaTransport.v4(bytes)
        }
        RfcommLog.i(mContext, "RFCOMM/DEBUG") {
            "send ${packet.size} bytes${if (isFullFrame) " (raw frame)" else " (framed payload)"}"
        }
        sendPacketSafe(packet, "rfcomm debug send")
    }

    fun setTransparencyVocalEnhancement(enabled: Boolean) {
        val packet = commandTable().setTransparencyVocal(enabled) ?: run {
            Log.d(TAG, "transparency vocal enhancement unsupported; ignored=$enabled")
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "transparency vocal")
            commandTable().queryVoiceConfig?.let { q ->
                delay(140)
                sendPacketSafe(frame(q), "voice config query")
            }
        }
    }

    fun setSpatialAudioMode(mode: Int) {
        val enabled = mode != 0
        val packet = commandTable().setSpatialAudio(enabled) ?: run {
            Log.d(TAG, "spatial audio unsupported; ignored=$mode")
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "spatial audio")
            commandTable().querySpatialAudio?.let { q ->
                delay(140)
                sendPacketSafe(frame(q), "spatial audio query")
            }
        }
    }

    /** Head tracking toggle (feature 0x18, sub 0x04). */
    fun setHeadTracking(enabled: Boolean) {
        val packet = commandTable().setHeadTracking(enabled) ?: return
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "head tracking")
            commandTable().queryHeadTracking?.let { q ->
                delay(140)
                sendPacketSafe(frame(q), "head tracking query")
            }
        }
    }

    /** Voice prompt on/off with volume (0..100) and prompt index. */
    fun setPromptTone(enabled: Boolean, volume: Int = 50, index: Int = 0) {
        val packet = commandTable().setPromptTone(enabled, volume, index) ?: return
        // Optimistic echo like gain/LED: reflect the requested state immediately, then
        // let the readback confirm (or correct) it.
        currentPromptToneEnabled = enabled
        currentPromptVolume = volume.coerceIn(0, 100)
        currentVoiceIndex = index
        changeUIPromptTone(enabled, currentPromptVolume, index)
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "prompt tone")
            commandTable().queryVoiceConfig?.let { q ->
                delay(140)
                sendPacketSafe(frame(q), "voice config query")
            }
        }
    }

    /** Prompt volume only; keeps the current enabled/index values as reported by the device. */
    fun setPromptVolume(enabled: Boolean, volume: Int, index: Int) {
        currentPromptToneEnabled = enabled
        currentPromptVolume = volume.coerceIn(0, 100)
        currentVoiceIndex = index
        setPromptTone(enabled, currentPromptVolume, index)
    }

    /** LHDC codec toggle (feature 0x10). Uses optimistic echo + a readback grace
     *  window so the codec-switch reconnect cannot bounce the switch back. */
    fun setLhdc(enabled: Boolean) {
        val packet = commandTable().setLhdc(enabled) ?: return
        currentLhdcEnabled = enabled
        lhdcWriteGraceUntilMs = SystemClock.elapsedRealtime() + WRITE_CONFIRM_GRACE_MS
        changeUILhdc(enabled)
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "LHDC")
            commandTable().queryLhdc?.let { q ->
                delay(140)
                sendPacketSafe(frame(q), "LHDC query")
            }
        }
    }

    /** LC3 codec toggle (feature 0x10), same optimistic + readback strategy as LHDC. */
    fun setLc3(enabled: Boolean) {
        val packet = commandTable().setLc3(enabled) ?: return
        currentLc3Enabled = enabled
        lc3WriteGraceUntilMs = SystemClock.elapsedRealtime() + WRITE_CONFIRM_GRACE_MS
        changeUILc3(enabled)
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "LC3")
            commandTable().queryLc3?.let { q ->
                delay(140)
                sendPacketSafe(frame(q), "LC3 query")
            }
        }
    }

    /** LDAC codec toggle (feature 0x10), same optimistic + readback strategy. */
    fun setLdac(enabled: Boolean) {
        val packet = commandTable().setLdac(enabled) ?: return
        currentLdacEnabled = enabled
        ldacWriteGraceUntilMs = SystemClock.elapsedRealtime() + WRITE_CONFIRM_GRACE_MS
        changeUILdac(enabled)
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "LDAC")
            commandTable().queryLdac?.let { q ->
                delay(140)
                sendPacketSafe(frame(q), "LDAC query")
            }
        }
    }

    /** Dual-connection toggle (feature 0x14), same optimistic + grace strategy. */
    fun setDualConnection(enabled: Boolean) {
        val packet = commandTable().setDualConnection(enabled) ?: return
        currentDualConnectionEnabled = enabled
        dualWriteGraceUntilMs = SystemClock.elapsedRealtime() + WRITE_CONFIRM_GRACE_MS
        changeUIDualConnection(enabled)
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "dual connection")
            commandTable().queryDualConnection?.let { q ->
                delay(140)
                sendPacketSafe(frame(q), "dual connection query")
            }
        }
    }

    /** Ask the earbud for its supported-feature list (feature 0x00). */
    fun querySupportedFeatures() {
        val query = commandTable().querySupportedFeatures ?: return
        featurePageCount.set(0)
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(query), "supported features query")
        }
    }

    fun setEqPreset(presetId: Int) { Log.d(TAG, "OPPO EQ preset protocol removed; ignored=$presetId") }

    fun setGainLevel(level: Int) {
        val packet = commandTable().setGainLevel(level) ?: return
        currentGainLevel = level
        changeUIGainLevel(currentGainLevel)
        CoroutineScope(Dispatchers.IO).launch {
            Log.d(TAG, "set gain: ui=$level wire=${commandTable().gainUiToWire(level)}")
            sendPacketSafe(frame(packet), "gain")
            delay(140)
            sendPacketSafe(frame(commandTable().queryGainLevel))
        }
    }

    fun setLedEnabled(enabled: Boolean) {
        currentLedEnabled = enabled
        changeUILedState(enabled)
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(commandTable().setLedEnabled(enabled)), "LED")
            delay(140)
            sendPacketSafe(frame(commandTable().queryLedState))
        }
    }

    fun cycleAnc() {
        val cycle = commandTable().ancCycle
        if (cycle.isEmpty()) return
        val currentIndex = cycle.indexOf(currentAnc)
        val next = cycle[(currentIndex + 1).floorMod(cycle.size)]
        setANCMode(next)
    }

    private fun deviceName(): String =
        if (::mDevice.isInitialized) mDevice.name ?: cachedDeviceName else cachedDeviceName

    /**
     * Command table for the current connection.
     *
     * The ANC command family follows the feature list reported by the opening sequence —
     * the same authority the capability gate uses — while every other command family keeps
     * the model's real-device-verified table. For a verified model whose reported features
     * match its declaration (PUDDING: 0x20 / ANC_V2) this returns the original table byte for
     * byte; only a device that reports a different ANC family is redirected.
     */
    private fun commandTable(): GaiaCommandTable {
        val name = deviceName()
        val profile = DeviceRegistry.profileFor(name)
        val table = profile.commandTable
        val snapshot = DeviceRegistry.supportedFeaturesFor(name) ?: return table
        val declared = profile.controlProfile.ancPath
        val selected = AncPathSelector.select(snapshot, declared)
        if (selected == declared) return table
        val ancDelegate = GenericGaiaCommandTable(
            ancPathKind = selected,
            ancSetMap = profile.controlProfile.ancSetMap,
            ancGetMap = profile.controlProfile.ancGetMap,
            gainMap = profile.controlProfile.gainMap,
        )
        RfcommLog.d(mContext, TAG, "ANC command family follows reported feature: $declared -> $selected")
        return RuntimeAncCommandTable(table, ancDelegate, selected)
    }

    private fun currentCapabilities(): cythen.hyperdrop.device.DeviceCapabilities {
        return cythen.hyperdrop.device.DeviceRegistry.detectDeviceCapabilities(
            deviceName = deviceName(),
            adaptiveOverride = ConfigManager.adaptiveCapabilityOverride(),
            spatialAudioOverride = ConfigManager.spatialAudioCapabilityOverride(),
            spatialSoundSwitchOverride = ConfigManager.spatialSoundSwitchCapabilityOverride(),
            ancImplementationOverride = ConfigManager.ancImplementationCapabilityOverride(),
        )
    }

    private fun Int.floorMod(divisor: Int): Int = ((this % divisor) + divisor) % divisor

    fun setANCMode(mode: Int) {
        val packet = commandTable().setNoiseMode(mode) ?: return
        Log.d(TAG, "set noise mode: ui=$mode wire=${commandTable().ancUiToWire(mode)}")
        currentAnc = mode
        // Protect the optimistic UI value: ignore contradictory reports briefly while
        // the device settles, so a stale GET echo cannot bounce the selection back.
        ancWriteExpectedUi = mode
        ancWriteGraceUntilMs = SystemClock.elapsedRealtime() + WRITE_CONFIRM_GRACE_MS
        changeUIAncStatus(mode)
        CoroutineScope(Dispatchers.IO).launch {
            sendPacketSafe(frame(packet), "noise control")
            delay(180)
            sendPacketSafe(frame(commandTable().queryNoiseMode))
        }
    }

    fun queryBattery() {
        CoroutineScope(Dispatchers.IO).launch {
            queryBatterySequence()
        }
    }

    /**
     * Asks which batteries exist, then reads exactly those (official: V3BatteryPlugin).
     * The id list is asked for once per connection; an earbud that does not answer within
     * [BATTERY_IDS_WAIT_MS] gets the model table's default ids as before.
     */
    private suspend fun queryBatterySequence() {
        val table = commandTable()
        val known = batteryIds
        if (known != null) {
            sendPacketSafe(frame(table.queryBatteryLevels(known)))
            return
        }
        val answer = CompletableDeferred<IntArray>()
        batteryIdsAnswer = answer
        sendPacketSafe(frame(table.querySupportedBatteries), "battery query")
        val ids = withTimeoutOrNull(BATTERY_IDS_WAIT_MS) { answer.await() }
        if (batteryIdsAnswer === answer) batteryIdsAnswer = null
        if (ids == null && batteryIds == null) {
            Log.d(TAG, "GET_SUPPORTED_BATTERIES unanswered; querying the table's default battery ids")
            sendPacketSafe(frame(table.queryBatteryLevels), "battery levels query")
        }
    }

    fun queryStatus(immediateReconnect: Boolean = true) {
        if (handshakeActive) {
            // The opening sequence asks for every status itself as soon as it is done.
            Log.d(TAG, "status query skipped: opening sequence still running")
            return
        }
        val now = SystemClock.elapsedRealtime()
        val inFlight = statusQueryJob?.isActive == true
        if (!StatusQueryDebounce.shouldStart(now, lastStatusQueryAtMs, inFlight)) {
            Log.d(TAG) { "status query coalesced: inFlight=$inFlight sinceLastMs=${if (lastStatusQueryAtMs < 0) -1 else now - lastStatusQueryAtMs}" }
            return
        }
        lastStatusQueryAtMs = now
        statusQueryJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                sendStatusQueryPackets(immediateReconnect)
            } finally {
                // Only clear if no newer query replaced this one while it was running.
                if (statusQueryJob === coroutineContext[Job]) statusQueryJob = null
            }
        }
    }

    /**
     * Reads every status the earbud supports. With a feature list from the opening
     * sequence only the reported features are asked, as the official client only starts
     * plugins for reported features; without one everything is asked as before.
     */
    private suspend fun sendStatusQueryPackets(immediateReconnect: Boolean = true) {
        val table = commandTable()
        val reason = if (immediateReconnect) "status query" else null
        val snapshot = DeviceRegistry.supportedFeaturesFor(deviceName())
        val allowed = { feature: QtilFeature -> FeatureGate.queryAllowed(snapshot, feature) }
        // ANC follows the runtime family; query only when that family is usable, so a
        // device that reported no ANC plugin never receives an ANC GET (same as the
        // official app, which starts no ANC plugin at all).
        val ancFeature = when (val ancPath = table.ancPath) {
            AncPathKind.ANC_V2 -> QtilFeature.ANC_V2
            AncPathKind.ANC_V1 -> QtilFeature.ANC
            AncPathKind.AUDIO_CURATION -> QtilFeature.AUDIO_CURATION
        }
        if (allowed(ancFeature)) {
            sendPacketSafe(frame(table.queryNoiseMode), reason)
        }
        delay(100)
        if (snapshot == null) {
            // Feature discovery first so observation can open capabilities before the UI reads them.
            featurePageCount.set(0)
            table.querySupportedFeatures?.let {
                sendPacketSafe(frame(it), "supported features query")
            }
            delay(100)
        }
        if (allowed(QtilFeature.DAC_GAIN)) {
            sendPacketSafe(frame(table.queryGainLevel))
        }
        delay(100)
        if (allowed(QtilFeature.LED)) {
            sendPacketSafe(frame(table.queryLedState))
        }
        delay(100)
        // Space the feature queries too: back-to-back RFCOMM frames can be coalesced
        // by the earbud and one of the responses lost.
        if (allowed(QtilFeature.SPATIAL_AUDIO)) {
            table.querySpatialAudio?.let { sendPacketSafe(frame(it), "spatial audio query") }
            delay(100)
            table.queryHeadTracking?.let { sendPacketSafe(frame(it), "head tracking query") }
        }
        delay(100)
        if (allowed(QtilFeature.VOICE)) {
            table.queryVoiceConfig?.let { sendPacketSafe(frame(it), "voice config query") }
        }
        delay(100)
        if (allowed(QtilFeature.CODEC_TYPE)) {
            table.queryLhdc?.let { sendPacketSafe(frame(it), "LHDC query") }
            delay(100)
            table.queryLc3?.let { sendPacketSafe(frame(it), "LC3 query") }
            delay(100)
            table.queryLdac?.let { sendPacketSafe(frame(it), "LDAC query") }
        }
        delay(100)
        if (allowed(QtilFeature.ONEBRINGTWO)) {
            table.queryDualConnection?.let { sendPacketSafe(frame(it), "dual connection query") }
        }
        delay(100)
        if (allowed(QtilFeature.BATTERY)) {
            queryBatterySequence()
        }
        // Do NOT latch mShowedConnectedToast here either; see sendLegacyOpeningQueries().
    }

    fun disconnectAudio(context: Context, device: BluetoothDevice?) {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        MediaControl.sendPause()

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        val method = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                        method.invoke(proxy, device)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }
            override fun onServiceDisconnected(profile: Int) { }
        }, BluetoothProfile.HEADSET)

        CoroutineScope(Dispatchers.Default).launch {
            delay(500)
            for (route in routes) {
                if (route.type == MediaRoute2Info.TYPE_BUILTIN_SPEAKER) {
                    Log.d(TAG, "found speaker route $route")
                    mediaRouter.transferTo(route)
                }
            }
        }

        setRegularBatteryLevel(lastTempBatt)
    }

    fun connectAudio(context: Context, device: BluetoothDevice?) {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        val method = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                        method.invoke(proxy, device)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }
            override fun onServiceDisconnected(profile: Int) { }
        }, BluetoothProfile.HEADSET)

        for (route in routes) {
            if (route.type == MediaRoute2Info.TYPE_BLUETOOTH_A2DP && route.name == device!!.name) {
                Log.d(TAG, "found bt route $route")
                mediaRouter.transferTo(route)
            }
        }

        val statusBarManager = context.getSystemService("statusbar") as StatusBarManager
        statusBarManager.setIconVisibility("wireless_headset", true)
        setRegularBatteryLevel(lastTempBatt)
    }

    fun setRegularBatteryLevel(level: Int) {
        try {
            val service = getObjectField(mContext, "mAdapterService")
            callMethod(service, "setBatteryLevel", mDevice, level, false)
        } catch (e: Exception) {
            Log.e(TAG, "setRegularBatteryLevel failed", e)
        }
    }

    private fun getObjectField(instance: Any?, fieldName: String): Any? {
        if (instance == null) return null
        var cls: Class<*>? = instance.javaClass
        while (cls != null) {
            runCatching {
                return cls.getDeclaredField(fieldName).apply { isAccessible = true }.get(instance)
            }
            cls = cls.superclass
        }
        throw NoSuchFieldException(fieldName)
    }

    private fun callMethod(instance: Any?, methodName: String, vararg args: Any?): Any? {
        if (instance == null) return null
        var cls: Class<*>? = instance.javaClass
        while (cls != null) {
            cls.declaredMethods.firstOrNull { it.name == methodName && it.parameterTypes.size == args.size }?.let {
                it.isAccessible = true
                return it.invoke(instance, *args)
            }
            cls = cls.superclass
        }
        throw NoSuchMethodException(methodName)
    }
}
