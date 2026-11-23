package com.example.hook

import android.view.WindowManager
import com.example.data.PolicyConstants
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

/**
 * Android 17 (API 37) system_server hook for screenshot-only capture relief (allowScreenshot).
 *
 * Uses libxposed API 102 interceptors on targeted declaredMethods with pre-cached reflection
 * handles (zero getDeclaredField/getDeclaredMethod calls inside intercept callbacks and zero
 * deoptimize() calls on WindowManager methods).
 *
 * Split-screen / multi-window safety invariant:
 * `mCaptureSecureLayers` is only enabled when every visible FLAG_SECURE window on the captured
 * display belongs to a package explicitly allowlisted with `allowScreenshot == true`.
 */
object ScreenshotHook {
    private const val TAG = "ScreenshotCapture"
    private const val CLASS_WMS = "com.android.server.wm.WindowManagerService"
    private const val CLASS_ROOT_WINDOW_CONTAINER = "com.android.server.wm.RootWindowContainer"
    private const val CLASS_DISPLAY_CONTENT = "com.android.server.wm.DisplayContent"
    private const val CLASS_WINDOW_STATE = "com.android.server.wm.WindowState"
    private const val CLASS_SCREEN_CAPTURE = "android.window.ScreenCapture"

    @Volatile
    private var wmsInstance: Any? = null

    @Volatile
    private var cachedWmsRootField: Field? = null

    @Volatile
    private var cachedGetDisplayContentMethod: Method? = null

    @Volatile
    private var cachedGetTopFocusedDisplayContentMethod: Method? = null

    @Volatile
    private var cachedForAllWindowsMethod: Method? = null

    @Volatile
    private var cachedCurrentFocusField: Field? = null

    @Volatile
    private var cachedWsVisibleNowMethod: Method? = null

    @Volatile
    private var cachedWsVisibleMethod: Method? = null

    @Volatile
    private var cachedWsAttrsField: Field? = null

    @Volatile
    private var cachedWsOwningPkgMethod: Method? = null

    private val captureSecureLayersFields = ConcurrentHashMap<Class<*>, Field>()

    fun install(module: XposedModule, classLoader: ClassLoader): Pair<Boolean, String> {
        var wmsHooks = 0
        var scHooks = 0
        val errors = mutableListOf<String>()

        preCacheWindowHierarchyHandles(classLoader)

        try {
            val wmsClass = HookReflect.findClassOrNull(CLASS_WMS, classLoader)
            if (wmsClass != null) {
                cachedWmsRootField = HookReflect.findFieldOrNull(wmsClass, "mRoot")
                val targets = selectWmsCaptureDisplayMethods(wmsClass)
                for (method in targets) {
                    preCacheCaptureArgsFieldsFromMethod(method)
                    val displayArgIndex = method.parameterTypes.indexOfFirst {
                        it == Int::class.javaPrimitiveType
                    }
                    val captureArgsIndex = method.parameterTypes.indexOfFirst {
                        isCaptureArgsType(it)
                    }
                    module.hook(method).intercept { chain ->
                        val receiver = chain.thisObject
                        if (receiver != null) {
                            wmsInstance = receiver
                        }
                        val allowSet = PolicyCache.screenshotPkgs
                        if (allowSet.isEmpty() || receiver == null) {
                            return@intercept chain.proceed()
                        }
                        try {
                            val args = chain.args
                            val displayId = if (displayArgIndex in args.indices) {
                                args[displayArgIndex] as? Int
                            } else {
                                null
                            }
                            val captureArgs = if (captureArgsIndex in args.indices) {
                                args[captureArgsIndex]
                            } else {
                                null
                            }
                            if (captureArgs != null) {
                                applyAllowlistIfSafe(
                                    wms = receiver,
                                    displayId = displayId,
                                    captureArgs = captureArgs,
                                    allowSet = allowSet,
                                    sourceAction = "WMS.captureDisplay",
                                )
                            }
                        } catch (t: Throwable) {
                            DualTrackLogger.logError(
                                PolicyConstants.SCOPE_SYSTEM,
                                TAG,
                                "wms_captureDisplay_cb",
                                t,
                            )
                        }
                        chain.proceed()
                    }
                    wmsHooks++
                }
            } else {
                errors.add("WMS:ClassNotFound")
            }
        } catch (t: Throwable) {
            errors.add("WMS:${t.javaClass.simpleName}")
            DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install_wms", t)
        }

        try {
            val scClass = HookReflect.findClassOrNull(CLASS_SCREEN_CAPTURE, classLoader)
            if (scClass != null) {
                val targets = selectScreenCaptureMethods(scClass)
                for (method in targets) {
                    preCacheCaptureArgsFieldsFromMethod(method)
                    val methodName = method.name
                    val captureArgsIndex = method.parameterTypes.indexOfFirst {
                        isCaptureArgsType(it)
                    }
                    module.hook(method).intercept { chain ->
                        val allowSet = PolicyCache.screenshotPkgs
                        val wms = wmsInstance
                        if (allowSet.isEmpty() || wms == null) {
                            return@intercept chain.proceed()
                        }
                        try {
                            val args = chain.args
                            val captureArgs = if (captureArgsIndex in args.indices) {
                                args[captureArgsIndex]
                            } else {
                                null
                            }
                            if (captureArgs != null) {
                                applyAllowlistIfSafe(
                                    wms = wms,
                                    displayId = null,
                                    captureArgs = captureArgs,
                                    allowSet = allowSet,
                                    sourceAction = "ScreenCapture.$methodName",
                                )
                            }
                        } catch (t: Throwable) {
                            DualTrackLogger.logError(
                                PolicyConstants.SCOPE_SYSTEM,
                                TAG,
                                "screenCapture_cb",
                                t,
                            )
                        }
                        chain.proceed()
                    }
                    scHooks++
                }
            }
        } catch (t: Throwable) {
            errors.add("ScreenCapture:${t.javaClass.simpleName}")
            DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install_sc", t)
        }

        val ok = wmsHooks > 0 || scHooks > 0
        val detail = buildString {
            append("WMS.captureDisplay=").append(wmsHooks)
            append(", ScreenCapture=").append(scHooks)
            if (errors.isNotEmpty()) {
                append(" (").append(errors.joinToString("; ")).append(")")
            }
        }
        return ok to detail
    }

    private fun preCacheWindowHierarchyHandles(classLoader: ClassLoader) {
        try {
            val rootClass = HookReflect.findClassOrNull(CLASS_ROOT_WINDOW_CONTAINER, classLoader)
            if (rootClass != null) {
                cachedGetDisplayContentMethod = HookReflect.findMethodExactOrNull(
                    rootClass,
                    "getDisplayContent",
                    Int::class.javaPrimitiveType!!,
                )
                cachedGetTopFocusedDisplayContentMethod = HookReflect.findMethodExactOrNull(
                    rootClass,
                    "getTopFocusedDisplayContent",
                )
            }
            val displayClass = HookReflect.findClassOrNull(CLASS_DISPLAY_CONTENT, classLoader)
            if (displayClass != null) {
                cachedForAllWindowsMethod = HookReflect.findMethodExactOrNull(
                    displayClass,
                    "forAllWindows",
                    Consumer::class.java,
                    Boolean::class.javaPrimitiveType!!,
                )
                cachedCurrentFocusField = HookReflect.findFieldOrNull(displayClass, "mCurrentFocus")
            }
            val wsClass = HookReflect.findClassOrNull(CLASS_WINDOW_STATE, classLoader)
            if (wsClass != null) {
                cachedWsVisibleNowMethod = HookReflect.findMethodExactOrNull(wsClass, "isVisibleNow")
                cachedWsVisibleMethod = HookReflect.findMethodExactOrNull(wsClass, "isVisible")
                cachedWsAttrsField = HookReflect.findFieldOrNull(wsClass, "mAttrs")
                cachedWsOwningPkgMethod = HookReflect.findMethodExactOrNull(wsClass, "getOwningPackage")
            }
            // Pre-cache common ScreenCapture CaptureArgs subclasses
            for (argsClassName in listOf(
                "android.window.ScreenCapture\$CaptureArgs",
                "android.window.ScreenCapture\$DisplayCaptureArgs",
                "android.window.ScreenCapture\$LayerCaptureArgs",
            )) {
                val cls = HookReflect.findClassOrNull(argsClassName, classLoader) ?: continue
                HookReflect.findFieldOrNull(cls, "mCaptureSecureLayers")?.let { field ->
                    captureSecureLayersFields[cls] = field
                }
            }
        } catch (_: Throwable) {
            // Non-fatal: missing optional handles simply no-op safely
        }
    }

    private fun preCacheCaptureArgsFieldsFromMethod(method: Method) {
        for (type in method.parameterTypes) {
            if (type.isPrimitive) continue
            HookReflect.findFieldOrNull(type, "mCaptureSecureLayers")?.let { field ->
                captureSecureLayersFields[type] = field
            }
        }
    }

    private fun selectWmsCaptureDisplayMethods(wmsClass: Class<*>): List<Method> {
        val candidates = wmsClass.declaredMethods.filter { method ->
            method.name == "captureDisplay" &&
                method.parameterCount >= 2 &&
                method.parameterTypes.any { it == Int::class.javaPrimitiveType } &&
                method.parameterTypes.any { isCaptureArgsType(it) }
        }
        return candidates.sortedByDescending { it.parameterCount }.take(2)
    }

    private fun selectScreenCaptureMethods(scClass: Class<*>): List<Method> {
        val displayTargets = scClass.declaredMethods.filter { method ->
            method.name == "captureDisplay" &&
                method.parameterCount >= 1 &&
                method.parameterTypes.any { isCaptureArgsType(it) }
        }.sortedByDescending { it.parameterCount }.take(1)

        val layerTargets = scClass.declaredMethods.filter { method ->
            method.name == "captureLayers" &&
                method.parameterCount >= 1 &&
                method.parameterTypes.any { isCaptureArgsType(it) }
        }.sortedByDescending { it.parameterCount }.take(1)

        return displayTargets + layerTargets
    }

    private fun isCaptureArgsType(type: Class<*>): Boolean {
        if (type.isPrimitive) return false
        return type.name.contains("CaptureArgs") ||
            HookReflect.findFieldOrNull(type, "mCaptureSecureLayers") != null
    }

    private fun resolveCachedCaptureSecureLayersField(captureArgs: Any): Field? {
        var cls: Class<*>? = captureArgs.javaClass
        while (cls != null && cls != Any::class.java) {
            captureSecureLayersFields[cls]?.let { return it }
            cls = cls.superclass
        }
        return null
    }

    private fun applyAllowlistIfSafe(
        wms: Any,
        displayId: Int?,
        captureArgs: Any,
        allowSet: Set<String>,
        sourceAction: String,
    ) {
        val field = resolveCachedCaptureSecureLayersField(captureArgs) ?: return
        if (field.getBoolean(captureArgs)) return

        val matchedPackages = collectSafeScreenshotPackagesOnDisplay(wms, displayId, allowSet) ?: return
        if (matchedPackages.isEmpty()) return

        field.setBoolean(captureArgs, true)
        DualTrackLogger.logHit(
            scope = PolicyConstants.SCOPE_SYSTEM,
            tag = TAG,
            packageName = matchedPackages.first(),
            action = "$sourceAction -> mCaptureSecureLayers=true",
        )
    }

    private fun collectSafeScreenshotPackagesOnDisplay(
        wms: Any,
        displayId: Int?,
        allowSet: Set<String>,
    ): Set<String>? {
        val root = cachedWmsRootField?.get(wms) ?: return null
        val displayContent = when {
            displayId != null -> cachedGetDisplayContentMethod?.invoke(root, displayId)
            else -> null
        } ?: cachedGetTopFocusedDisplayContentMethod?.invoke(root)
            ?: return null

        val securePackages = linkedSetOf<String>()
        var hasForbiddenSecureWindow = false

        val consumer = Consumer<Any> { windowState ->
            try {
                val visible = (cachedWsVisibleNowMethod?.invoke(windowState) as? Boolean)
                    ?: (cachedWsVisibleMethod?.invoke(windowState) as? Boolean)
                    ?: false
                if (!visible) return@Consumer

                val attrs = cachedWsAttrsField?.get(windowState) as? WindowManager.LayoutParams
                val hasFlagSecure = attrs != null &&
                    (attrs.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
                if (!hasFlagSecure) return@Consumer

                val pkg = extractWindowPackageFast(windowState, attrs)
                if (pkg != null && allowSet.contains(pkg)) {
                    securePackages.add(pkg)
                } else {
                    hasForbiddenSecureWindow = true
                }
            } catch (_: Throwable) {
                hasForbiddenSecureWindow = true
            }
        }

        val forAllMethod = cachedForAllWindowsMethod
        if (forAllMethod != null) {
            forAllMethod.invoke(displayContent, consumer, true)
        } else {
            val focused = cachedCurrentFocusField?.get(displayContent) ?: return null
            consumer.accept(focused)
        }

        if (hasForbiddenSecureWindow || securePackages.isEmpty()) {
            return null
        }
        return securePackages
    }

    private fun extractWindowPackageFast(
        windowState: Any,
        attrs: WindowManager.LayoutParams?,
    ): String? {
        return try {
            val owning = cachedWsOwningPkgMethod?.invoke(windowState) as? String
            if (!owning.isNullOrEmpty()) owning else attrs?.packageName
        } catch (_: Throwable) {
            attrs?.packageName
        }
    }
}
