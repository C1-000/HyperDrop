package cythen.hyperdrop.hook

import android.content.SharedPreferences
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import cythen.hyperdrop.config.ConfigManager

abstract class HookContext {
    lateinit var module: XposedModule
    lateinit var appClassLoader: ClassLoader
    lateinit var prefs: SharedPreferences
    lateinit var packageName: String

    abstract fun onHook()

    fun fakeDeviceId(): String = ConfigManager.fakeDeviceId()

    fun fakeSupport(): String = ConfigManager.fakeSupport()

    fun refreshConfig() {
        ConfigManager.refreshFromPrefs(prefs)
    }

    fun findClass(name: String): Class<*> = Class.forName(name, false, appClassLoader)

    fun findMethod(className: String, methodName: String, vararg parameterTypes: Class<*>): Method =
        findClass(className).getDeclaredMethod(methodName, *parameterTypes).apply { isAccessible = true }

    fun findConstructor(className: String, vararg parameterTypes: Class<*>): Constructor<*> =
        findClass(className).getDeclaredConstructor(*parameterTypes).apply { isAccessible = true }

    fun findMethodByParamCount(className: String, methodName: String, paramCount: Int): Method =
        findClass(className).declaredMethods.first { it.name == methodName && it.parameterTypes.size == paramCount }
            .apply { isAccessible = true }

    fun findConstructorByParamCount(className: String, paramCount: Int): Constructor<*> =
        findClass(className).declaredConstructors.first { it.parameterTypes.size == paramCount }
            .apply { isAccessible = true }

    fun hookAfter(method: Method, block: HookParam.() -> Unit) {
        module.hook(method).intercept { chain ->
            val result = chain.proceed()
            val param = HookParam(chain, result)
            runCatching { param.block() }.onFailure {
                Log.e(HOOK_CALLBACK_TAG, "hookAfter failed on ${method.declaringClass.simpleName}.${method.name}", it)
            }
            param.result
        }
    }

    fun hookBefore(method: Method, block: HookParam.() -> Unit) {
        module.hook(method).intercept { chain ->
            val param = HookParam(chain, null)
            runCatching { param.block() }.onFailure {
                Log.e(HOOK_CALLBACK_TAG, "hookBefore failed on ${method.declaringClass.simpleName}.${method.name}", it)
            }
            if (param.hasResult) param.result else chain.proceed()
        }
    }

    fun hookConstructorAfter(constructor: Constructor<*>, block: HookParam.() -> Unit) {
        module.hook(constructor).intercept { chain ->
            chain.proceed().also { instance ->
                val param = HookParam(chain, instance)
                runCatching { param.block() }.onFailure {
                    Log.e(HOOK_CALLBACK_TAG, "hookConstructorAfter failed on ${constructor.declaringClass.simpleName}", it)
                }
            }
        }
    }

    companion object {
        private const val HOOK_CALLBACK_TAG = "HyperDrop-HookParam"
    }
}

/**
 * Unified logger for every process.
 *
 * - In hooked processes `module` is set by [HookEntry] and output goes through
 *   the Xposed API; in the module app process it falls back to `android.util.Log`.
 * - Message strings are only built when the level gate passes — prefer the
 *   lambda overloads for anything non-trivial (hex dumps, toString, describe()).
 * - `process` is set to the host package by [HookEntry] so multi-process logs
 *   are distinguishable; it stays null in the module app process.
 * - Levels map to real logcat priorities (VERBOSE/DEBUG/INFO/WARN/ERROR).
 */
object Log {
    @Volatile
    var module: XposedModule? = null

    @Volatile
    var process: String? = null

    fun v(tag: String, message: () -> String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_DEBUG) return
        emit(android.util.Log.VERBOSE, tag, message())
    }

    fun d(tag: String, message: () -> String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_DEBUG) return
        emit(android.util.Log.DEBUG, tag, message())
    }

    fun d(tag: String, message: () -> String, throwable: Throwable) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_DEBUG) return
        emit(android.util.Log.DEBUG, tag, message(), throwable)
    }

    fun i(tag: String, message: () -> String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        emit(android.util.Log.INFO, tag, message())
    }

    fun w(tag: String, message: () -> String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        emit(android.util.Log.WARN, tag, message())
    }

    fun e(tag: String, message: () -> String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        emit(android.util.Log.ERROR, tag, message())
    }

    fun v(tag: String, message: String) = v(tag) { message }

    fun d(tag: String, message: String) = d(tag) { message }

    fun i(tag: String, message: String) = i(tag) { message }

    fun w(tag: String, message: String) = w(tag) { message }

    fun e(tag: String, message: String) = e(tag) { message }

    fun d(tag: String, message: String, throwable: Throwable) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_DEBUG) return
        emit(android.util.Log.DEBUG, tag, message, throwable)
    }

    fun w(tag: String, message: String, throwable: Throwable) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        emit(android.util.Log.WARN, tag, message, throwable)
    }

    fun e(tag: String, message: String, throwable: Throwable) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        emit(android.util.Log.ERROR, tag, message, throwable)
    }

    private fun emit(priority: Int, tag: String, message: String, throwable: Throwable? = null) {
        val full = process?.let { "[$it] $message" } ?: message
        val m = module
        if (m != null) {
            if (throwable != null) m.log(priority, tag, full, throwable) else m.log(priority, tag, full)
        } else {
            val text = if (throwable != null) {
                "$full\n${android.util.Log.getStackTraceString(throwable)}"
            } else full
            android.util.Log.println(priority, tag, text)
        }
    }
}

class HookParam(private val chain: XposedInterface.Chain, initialResult: Any?) {
    val args: List<Any?> = chain.args
    val instance: Any? = chain.thisObject
    var hasResult = false
        private set
    var result: Any? = initialResult
        set(value) {
            hasResult = true
            field = value
        }
}

fun getObjectField(instance: Any?, fieldName: String): Any? {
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

fun setObjectField(instance: Any?, fieldName: String, value: Any?) {
    if (instance == null) return
    var cls: Class<*>? = instance.javaClass
    while (cls != null) {
        runCatching {
            cls.getDeclaredField(fieldName).apply { isAccessible = true }.set(instance, value)
            return
        }
        cls = cls.superclass
    }
    throw NoSuchFieldException(fieldName)
}

fun callMethod(instance: Any?, methodName: String, vararg args: Any?): Any? {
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
