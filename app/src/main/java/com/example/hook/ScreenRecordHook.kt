package com.example.hook

import android.view.WindowManager
import com.example.data.PolicyConstants
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Android 17 (API 37) system_server hook for per-window screen recording relief (allowScreenRecord).
 *
 * Ultra-low-latency 120Hz hot path:
 * - NO module.deoptimize() on WindowState.isSecureLocked().
 * - Pre-caches getOwningPackage() Method and mAttrs Field once at install time (zero reflection
 *   lookups inside intercept).
 * - Immediate O(1) short-circuit when PolicyCache.screenRecordPkgs is empty.
 * - Zero PackageManager, zero ActivityManager, zero global locks, zero temporary collections,
 *   zero string allocation when unmatched or verbose logging is off.
 * - Lock-free in-memory hit counter reported only via >= 30s background batching.
 */
object ScreenRecordHook {
    private const val TAG = "ScreenRecord"
    private const val CLASS_WINDOW_STATE = "com.android.server.wm.WindowState"

    @Volatile
    private var cachedGetOwningPackageMethod: Method? = null

    @Volatile
    private var cachedAttrsField: Field? = null

    fun install(module: XposedModule, classLoader: ClassLoader): Pair<Boolean, String> {
        return try {
            val windowStateClass = HookReflect.findClassOrNull(CLASS_WINDOW_STATE, classLoader)
                ?: return false to "Class not found: $CLASS_WINDOW_STATE"

            val targetMethod = windowStateClass.declaredMethods.firstOrNull { method ->
                method.name == "isSecureLocked" &&
                    method.parameterCount == 0 &&
                    method.returnType == Boolean::class.javaPrimitiveType
            } ?: HookReflect.findMethodExactOrNull(windowStateClass, "isSecureLocked")
                ?: return false to "WindowState.isSecureLocked() not found"

            // Cache reflection handles once during install; never look up inside hot intercept.
            cachedGetOwningPackageMethod = HookReflect.findMethodExactOrNull(
                windowStateClass,
                "getOwningPackage",
            )
            cachedAttrsField = HookReflect.findFieldOrNull(windowStateClass, "mAttrs")

            module.hook(targetMethod).intercept { chain ->
                val allowSet = PolicyCache.screenRecordPkgs
                if (allowSet.isEmpty()) {
                    return@intercept chain.proceed()
                }
                val result = chain.proceed()
                if (result != true) {
                    return@intercept result
                }
                try {
                    val pkg = extractWindowPackageFast(chain.thisObject)
                    if (pkg != null && allowSet.contains(pkg)) {
                        DualTrackLogger.recordHit(TAG, pkg) { "isSecureLocked()->false" }
                        return@intercept false
                    }
                } catch (_: Throwable) {
                    // Never disrupt WindowManagerGlobalLock hot path
                }
                result
            }

            true to "WindowState.isSecureLocked() (1)"
        } catch (t: Throwable) {
            DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install", t)
            false to "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun extractWindowPackageFast(windowState: Any?): String? {
        if (windowState == null) return null
        val owningMethod = cachedGetOwningPackageMethod
        if (owningMethod != null) {
            val owning = owningMethod.invoke(windowState) as? String
            if (!owning.isNullOrEmpty()) return owning
        }
        val attrsField = cachedAttrsField
        if (attrsField != null) {
            val attrs = attrsField.get(windowState) as? WindowManager.LayoutParams
            return attrs?.packageName
        }
        return null
    }
}
