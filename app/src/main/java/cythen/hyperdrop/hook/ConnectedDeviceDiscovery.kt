package cythen.hyperdrop.hook

import android.bluetooth.BluetoothDevice

/**
 * Finds the earbuds among the devices that are connected over A2DP right now.
 *
 * The official app starts from the same list — GetConnectedDevicesRequest for the A2DP
 * profile, then DiscoveryRepositoryImpl.fetchDevices — and only afterwards opens a
 * connection of its own. So an earbud that was already connected when the app started is
 * still found; the A2DP state-change hook alone would never see it.
 */
internal object ConnectedDeviceDiscovery {

    /** [android.bluetooth.BluetoothA2dp.getConnectedDevices], read from the running A2dpService. */
    fun connectedA2dpDevices(a2dpService: Any?): List<BluetoothDevice> {
        if (a2dpService == null) return emptyList()
        return runCatching {
            val method = generateSequence(a2dpService.javaClass as Class<*>?) { it.superclass }
                .flatMap { it.declaredMethods.asSequence() }
                .firstOrNull { it.name == "getConnectedDevices" && it.parameterTypes.isEmpty() }
                ?: return emptyList()
            method.isAccessible = true
            (method.invoke(a2dpService) as? List<*>)?.filterIsInstance<BluetoothDevice>() ?: emptyList()
        }.getOrElse {
            Log.w("HyperDrop", "A2dpService.getConnectedDevices unavailable", it)
            emptyList()
        }
    }
}
