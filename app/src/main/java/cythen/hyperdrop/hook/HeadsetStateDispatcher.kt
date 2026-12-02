package cythen.hyperdrop.hook

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import cythen.hyperdrop.BuildConfig
import cythen.hyperdrop.config.ConfigManager
import cythen.hyperdrop.pods.SessionRegistry
import cythen.hyperdrop.utils.SystemApisUtils.setIconVisibility
import cythen.hyperdrop.utils.miuiStrongToast.data.OppoPodsAction

object HeadsetStateDispatcher : HookContext() {
    private var appRequestReceiverRegistered = false

    /** The running A2dpService, asked for its connected devices when the app starts or syncs. */
    @Volatile
    private var a2dpService: Any? = null

    /**
     * Addresses the user disconnected in the app. The earbud is left alone although it is
     * still connected over A2DP, until it connects anew or the user picks it again.
     */
    private val releasedByUser: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    override fun onHook() {
        runCatching {
            hookAfter(findMethod("com.android.bluetooth.btservice.AdapterService", "onCreate")) {
                registerAppRequestReceiver(instance as? Context)
            }
        }.onFailure {
            Log.w("HyperDrop", "AdapterService.onCreate hook skipped", it)
        }

        hookAfter(findMethodByParamCount("com.android.bluetooth.a2dp.A2dpService", "handleConnectionStateChanged", 3)) {
            val currState = args[2] as Int
            val fromState = args[1] as Int
            val device = args[0] as BluetoothDevice?
            val handler = getObjectField(instance, "mHandler") as Handler
            if (device == null || currState == fromState) {
                return@hookAfter
            }
            a2dpService = instance
            handler.post {
                Log.d("HyperDrop", "A2DP Connection State: $currState, isOppoPod ${isOppoPod(device)}")
                val context = instance as ContextWrapper
                registerAppRequestReceiver(context)
                if (currState == BluetoothHeadset.STATE_DISCONNECTED) releasedByUser.remove(device.address)
                if (!isOppoPod(device)) return@post

                val statusBarManager = context.getSystemService("statusbar") as StatusBarManager
                if (currState == BluetoothHeadset.STATE_CONNECTED) {
                    // A fresh connection is never held back by an earlier disconnect in the app.
                    releasedByUser.remove(device.address)
                    statusBarManager.setIconVisibility("wireless_headset", true)
                    SessionRegistry.current().connectPod(context, device, prefs)
                } else if (currState == BluetoothHeadset.STATE_DISCONNECTING || currState == BluetoothHeadset.STATE_DISCONNECTED) {
                    statusBarManager.setIconVisibility("wireless_headset", false)
                    SessionRegistry.current().disconnectedPod(context, device)
                }
            }
        }
    }

    /**
     * Starts a session for an earbud that is connected over A2DP but has none: one that was
     * already connected when this process came up, or one whose session was lost. Like the
     * official app, the list of connected A2DP devices is the starting point; a session that
     * is already bound to an earbud is left alone (one earbud at a time).
     */
    private fun reconcileConnectedDevices(context: Context) {
        val session = SessionRegistry.current()
        if (session.hasActiveSession()) return
        for (device in ConnectedDeviceDiscovery.connectedA2dpDevices(a2dpService)) {
            val address = device.address
            if (!isOppoPod(device) || address in releasedByUser) continue
            Log.d("HyperDrop", "connected earbud without session device=${device.name}/$address; starting one")
            session.connectPod(context, device, prefs)
            return
        }
    }

    private fun registerAppRequestReceiver(context: Context?) {
        if (context == null || appRequestReceiverRegistered) return
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (context == null) return
                when (intent?.action) {
                    OppoPodsAction.ACTION_PODS_UI_INIT,
                    OppoPodsAction.ACTION_REFRESH_STATUS -> {
                        context.sendBroadcast(Intent(OppoPodsAction.ACTION_MODULE_BLUETOOTH_SERVICE_ALIVE).apply {
                            setPackage(BuildConfig.APPLICATION_ID)
                            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        })
                        reconcileConnectedDevices(context)
                    }
                    OppoPodsAction.ACTION_CONNECT_POD_REQUEST -> {
                        val device = intent.getParcelableExtra("device", BluetoothDevice::class.java) ?: return
                        Log.d("HyperDrop", "connect request from app device=${device.name}/${device.address}")
                        releasedByUser.remove(device.address)
                        SessionRegistry.current().connectPod(context, device, prefs, appRequested = true)
                    }
                    OppoPodsAction.ACTION_DISCONNECT_POD_REQUEST -> {
                        val device = intent.getParcelableExtra("device", BluetoothDevice::class.java) ?: return
                        Log.d("HyperDrop", "disconnect request from app device=${device.name}/${device.address}")
                        releasedByUser.add(device.address)
                        SessionRegistry.current().disconnectedPod(context, device)
                    }
                    OppoPodsAction.ACTION_OFFICIAL_APP_PRESENCE -> {
                        val fromPackage = intent?.getStringExtra(OppoPodsAction.EXTRA_OFFICIAL_APP_PACKAGE)
                        if (fromPackage == null || !ConfigManager.officialAppPackages().contains(fromPackage)) return
                        ConfigManager.refreshFromPrefs(prefs)
                        SessionRegistry.current().noteOfficialAppPresence()
                    }
                    OppoPodsAction.ACTION_CONFIG_CHANGED -> {
                        ConfigManager.refreshFromPrefs(prefs)
                        SessionRegistry.current().evaluateYield()
                    }
                }
            }
        }, IntentFilter().apply {
            addAction(OppoPodsAction.ACTION_PODS_UI_INIT)
            addAction(OppoPodsAction.ACTION_REFRESH_STATUS)
            addAction(OppoPodsAction.ACTION_CONNECT_POD_REQUEST)
            addAction(OppoPodsAction.ACTION_DISCONNECT_POD_REQUEST)
            addAction(OppoPodsAction.ACTION_OFFICIAL_APP_PRESENCE)
            addAction(OppoPodsAction.ACTION_CONFIG_CHANGED)
        }, Context.RECEIVER_EXPORTED)
        appRequestReceiverRegistered = true
    }

    /**
     * Detect OPPO earphones by checking if the device name contains "oppo" (case insensitive).
     */
    @SuppressLint("MissingPermission")
    fun isOppoPod(device: BluetoothDevice): Boolean {
        val name = device.name ?: return false
        return cythen.hyperdrop.device.DeviceRegistry.isSupported(name)
    }
}
