package cythen.hyperdrop.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import cythen.hyperdrop.pods.RfcommLog
import cythen.hyperdrop.utils.miuiStrongToast.data.OppoPodsAction

/**
 * Bridges a hooked host process into the module's RFCOMM debug page: receives
 * the page's connect/disconnect/clear control broadcasts and toggles the
 * in-process [RfcommLog] broadcaster, so log entries flow back to the page.
 *
 * Install once per process with any available Context. Hosts without a bridge
 * simply never receive the control broadcasts (harmless no-op).
 */
object RfcommLogBridge {
    @Volatile
    private var installed = false

    fun install(context: Context, source: String) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
        }
        RfcommLog.setSource(source)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    OppoPodsAction.ACTION_RFCOMM_LOG_CONNECT -> RfcommLog.setEnabled(true, ctx)
                    OppoPodsAction.ACTION_RFCOMM_LOG_DISCONNECT -> RfcommLog.setEnabled(false)
                    OppoPodsAction.ACTION_RFCOMM_LOG_CLEAR -> RfcommLog.clear()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(OppoPodsAction.ACTION_RFCOMM_LOG_CONNECT)
            addAction(OppoPodsAction.ACTION_RFCOMM_LOG_DISCONNECT)
            addAction(OppoPodsAction.ACTION_RFCOMM_LOG_CLEAR)
        }
        context.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        Log.i("HyperDrop-LogBridge") { "rfcomm log bridge installed in $source" }
    }
}
