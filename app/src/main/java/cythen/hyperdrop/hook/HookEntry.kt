package cythen.hyperdrop.hook

import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.RequiresApi
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import cythen.hyperdrop.config.ConfigManager
import cythen.hyperdrop.hook.milink.MiLinkServiceHook

class HookEntry : XposedModule() {
    private val TAG = "HyperDrop-HookEntry"
    private val configListeners = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (!param.isFirstPackage) return

        when (param.packageName) {
            "com.android.systemui" -> {
                loadHook(SystemUIPluginHook, param.defaultClassLoader, param.packageName)
            }
            "com.android.bluetooth" -> {
                loadHook(HeadsetStateDispatcher, param.defaultClassLoader, param.packageName)
                loadHook(BluetoothUpstreamHeadsetHook(), param.defaultClassLoader, param.packageName)
            }
            "com.milink.service" -> {
                loadHook(MiLinkServiceHook, param.defaultClassLoader, param.packageName)
            }
            "com.xiaomi.bluetooth" -> {
                loadHook(MiBluetoothToastHook, param.defaultClassLoader, param.packageName)
                loadHook(BluetoothUpstreamHeadsetHook(), param.defaultClassLoader, param.packageName)
            }
            "com.android.settings" -> {
                loadHook(SettingsHeadsetHook, param.defaultClassLoader, param.packageName)
            }
            "com.moondroplab.moondrop.moondrop_app" -> {
                loadHook(OfficialAppPresenceHook(), param.defaultClassLoader, param.packageName)
            }
        }
    }

    private fun loadHook(hook: HookContext, classLoader: ClassLoader, packageName: String) {
        Log.module = this
        Log.process = packageName
        hook.module = this
        hook.appClassLoader = classLoader
        hook.packageName = packageName
        hook.prefs = getRemotePreferences("hyperdrop_settings")
        Log.d(TAG, "loadHook package=$packageName hook=${hook.javaClass.simpleName}")
        ConfigManager.init(hook.prefs)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
            if (key == ConfigManager.PREF_KEY_CONFIG_JSON) ConfigManager.refreshFromPrefs(sharedPreferences)
        }
        configListeners.add(listener)
        hook.prefs.registerOnSharedPreferenceChangeListener(listener)
        // One failing hook install must not kill the others in the same process.
        runCatching { hook.onHook() }.onFailure {
            Log.e(TAG, "hook install failed: ${hook.javaClass.simpleName}", it)
        }
    }
}
