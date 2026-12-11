package com.example.hook

import android.app.Application
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.os.Binder
import android.os.SystemClock
import com.example.data.PolicyConstants
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 17 (API 37) system_server hook for internal audio playback capture (allowAudioCapture).
 *
 * Performance & stability architecture:
 * - NO module.deoptimize() on high-frequency PackageInfoUtils.generateApplicationInfo or
 *   AudioService.setMode. Only low-frequency capture-policy gate methods are deoptimized.
 * - All reflection Field/Method handles are resolved ONCE at install time (zero getDeclaredField /
 *   getDeclaredMethod lookups in any intercept callback).
 * - Zero PackageManager / ActivityThread / Binder IPC calls on any Hook hot path: interceptors
 *   perform only O(1) lookups against PolicyCache's immutable `@Volatile Set<String>` and pure
 *   in-memory `ConcurrentHashMap<Int, Boolean>`; misses immediately fall through without blocking.
 * - UID resolution & audioserver/PlaybackActivityMonitor cache flushing run exclusively on a
 *   single MIN_PRIORITY daemon ScheduledExecutorService (boot init, boot settled, Remote Preferences
 *   change, and AudioService.setMode transitions to MODE_IN_COMMUNICATION / MODE_NORMAL).
 *
 * Safety boundary: never touches Bluetooth A2DP or telephony call routing; every hook and async
 * refresh is wrapped in isolated try-catch (Throwable).
 */
object AudioCaptureHook {
    private const val TAG = "AudioCapture"
    private const val PRIVATE_FLAG_ALLOW_AUDIO_PLAYBACK_CAPTURE = 1 shl 27 // 0x08000000
    internal const val AUDIO_SYSTEM_CAPTURE_ALLOW_ALL = 0 // 0x0: clears NO_MEDIA_PROJECTION & NO_SYSTEM_CAPTURE
    internal const val ALLOW_CAPTURE_BY_ALL = 1 // AudioAttributes.ALLOW_CAPTURE_BY_ALL
    internal const val SET_MODE_REFRESH_COOLDOWN_MS = 5_000L

    private const val CLASS_PACKAGE_INFO_UTILS = "com.android.server.pm.parsing.PackageInfoUtils"
    private const val CLASS_AUDIO_SYSTEM = "android.media.AudioSystem"
    private const val CLASS_AUDIO_SERVICE = "com.android.server.audio.AudioService"
    private const val CLASS_PLAYBACK_MONITOR = "com.android.server.audio.PlaybackActivityMonitor"
    private const val CLASS_SERVICE_MANAGER = "android.os.ServiceManager"
    private const val CLASS_LOCAL_SERVICES = "com.android.server.LocalServices"
    private const val CLASS_PACKAGE_MANAGER_INTERNAL = "android.content.pm.PackageManagerInternal"
    private const val CLASS_ACTIVITY_THREAD = "android.app.ActivityThread"

    @Volatile
    private var capturedPlaybackMonitorRef: WeakReference<Any>? = null

    @Volatile
    private var capturedSystemClassLoader: ClassLoader? = null

    // Pre-cached reflection handles (resolved once during install; never looked up on hot paths)
    @Volatile
    private var cachedAudioSystemSetPolicyMethod: Method? = null

    @Volatile
    private var cachedPlaybackMonitorSetPolicyMethod: Method? = null

    @Volatile
    private var cachedAudioServiceMonitorField: Field? = null

    @Volatile
    private var cachedServiceManagerGetServiceMethod: Method? = null

    @Volatile
    private var cachedLocalServicesGetServiceMethod: Method? = null

    @Volatile
    private var cachedPmInternalClass: Class<*>? = null

    @Volatile
    private var cachedActivityThreadCurrentAppMethod: Method? = null

    private val changeListenerRegistered = AtomicBoolean(false)
    private val coalescedFlushPending = AtomicBoolean(false)
    private val lastAudioFlushElapsedMs = AtomicLong(-SET_MODE_REFRESH_COOLDOWN_MS)

    private val flushScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ScreenPolicy-AudioFlush").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val privateFlagsField: Field? by lazy {
        try {
            ApplicationInfo::class.java.getDeclaredField("privateFlags").apply {
                isAccessible = true
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun installPackageInfoLayer(module: XposedModule, classLoader: ClassLoader): Pair<Int, String?> {
        capturedSystemClassLoader = classLoader
        return try {
            val pkgInfoUtils = HookReflect.findClassOrNull(CLASS_PACKAGE_INFO_UTILS, classLoader)
                ?: return 0 to "PackageInfoUtils:ClassNotFound"

            val field = privateFlagsField
            val targets = selectGenerateAppInfoMethods(pkgInfoUtils)
            var count = 0
            for (method in targets) {
                // High-frequency method: NEVER call module.deoptimize(method) here.
                module.hook(method).intercept { chain ->
                    val allowSet = PolicyCache.audioPkgs
                    if (allowSet.isEmpty() || field == null) {
                        return@intercept chain.proceed()
                    }
                    val result = chain.proceed()
                    try {
                        val info = result as? ApplicationInfo
                        val pkg = info?.packageName
                        if (info != null && pkg != null && allowSet.contains(pkg)) {
                            val current = field.getInt(info)
                            if ((current and PRIVATE_FLAG_ALLOW_AUDIO_PLAYBACK_CAPTURE) == 0) {
                                field.setInt(info, current or PRIVATE_FLAG_ALLOW_AUDIO_PLAYBACK_CAPTURE)
                                DualTrackLogger.recordHit(TAG, pkg) { "ApplicationInfo.privateFlags+=ALLOW_CAPTURE" }
                            }
                        }
                    } catch (_: Throwable) {
                        // Silent fail on high-frequency PackageManager path
                    }
                    result
                }
                count++
            }
            count to null
        } catch (t: Throwable) {
            DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install_pkg_layer", t)
            0 to "PackageInfoUtils:${t.javaClass.simpleName}"
        }
    }

    fun installAudioServiceLayer(module: XposedModule, classLoader: ClassLoader): Pair<Int, String?> {
        capturedSystemClassLoader = classLoader
        preCacheBackgroundHandles(classLoader)

        return try {
            var audioHookCount = 0
            val errors = mutableListOf<String>()

            val audioSystemCount = try {
                hookAudioSystemGate(module, classLoader)
            } catch (t: Throwable) {
                DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install_audiosystem", t)
                errors.add("AudioSystem:${t.javaClass.simpleName}")
                0
            }
            audioHookCount += audioSystemCount

            val audioServiceCount = try {
                hookCapturePolicyClass(module, classLoader, CLASS_AUDIO_SERVICE, captureMonitor = false)
            } catch (t: Throwable) {
                DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install_audioservice", t)
                errors.add("AudioService:${t.javaClass.simpleName}")
                0
            }
            audioHookCount += audioServiceCount

            val playbackMonitorCount = try {
                hookCapturePolicyClass(module, classLoader, CLASS_PLAYBACK_MONITOR, captureMonitor = true)
            } catch (t: Throwable) {
                DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install_playback_monitor", t)
                errors.add("PlaybackMonitor:${t.javaClass.simpleName}")
                0
            }
            audioHookCount += playbackMonitorCount

            val setModeCount = try {
                hookAudioServiceSetMode(module, classLoader)
            } catch (t: Throwable) {
                DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install_setMode", t)
                errors.add("AudioService.setMode:${t.javaClass.simpleName}")
                0
            }
            audioHookCount += setModeCount

            registerDynamicRefreshListener(classLoader)

            val summaryError = errors.takeIf { it.isNotEmpty() }?.joinToString("; ")
            audioHookCount to summaryError
        } catch (t: Throwable) {
            DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "install_audio_layer", t)
            0 to "AudioService:${t.javaClass.simpleName}"
        }
    }

    fun combineResult(
        pkgResult: Pair<Int, String?>,
        audioResult: Pair<Int, String?>,
    ): Pair<Boolean, String> {
        val pkgHookCount = pkgResult.first
        val audioHookCount = audioResult.first
        val errors = listOfNotNull(pkgResult.second, audioResult.second)
        val ok = pkgHookCount > 0 || audioHookCount > 0
        val detail = buildString {
            append("PackageInfoUtils=").append(pkgHookCount)
            append(", AudioGate=").append(audioHookCount)
            if (errors.isNotEmpty()) {
                append(" (").append(errors.joinToString("; ")).append(")")
            }
        }
        return ok to detail
    }

    private fun preCacheBackgroundHandles(classLoader: ClassLoader) {
        try {
            val intType = Int::class.javaPrimitiveType!!
            val audioSystemClass = HookReflect.findClassOrNull(CLASS_AUDIO_SYSTEM, classLoader)
                ?: HookReflect.findClassOrNull(CLASS_AUDIO_SYSTEM, null)
            if (audioSystemClass != null) {
                cachedAudioSystemSetPolicyMethod = selectAudioSystemSetPolicyMethod(audioSystemClass)
            }

            val playbackMonitorClass = HookReflect.findClassOrNull(CLASS_PLAYBACK_MONITOR, classLoader)
            if (playbackMonitorClass != null) {
                cachedPlaybackMonitorSetPolicyMethod = HookReflect.findMethodExactOrNull(
                    playbackMonitorClass,
                    "setAllowedCapturePolicy",
                    intType,
                    intType,
                )
            }

            val audioServiceClass = HookReflect.findClassOrNull(CLASS_AUDIO_SERVICE, classLoader)
            if (audioServiceClass != null) {
                cachedAudioServiceMonitorField = HookReflect.findFieldOrNull(
                    audioServiceClass,
                    "mPlaybackMonitor",
                ) ?: if (playbackMonitorClass != null) {
                    findFieldByType(audioServiceClass, playbackMonitorClass)
                } else {
                    null
                }
            }

            val serviceManagerClass = HookReflect.findClassOrNull(CLASS_SERVICE_MANAGER, classLoader)
                ?: HookReflect.findClassOrNull(CLASS_SERVICE_MANAGER, null)
            if (serviceManagerClass != null) {
                cachedServiceManagerGetServiceMethod = HookReflect.findMethodExactOrNull(
                    serviceManagerClass,
                    "getService",
                    String::class.java,
                )
            }

            val localServicesClass = HookReflect.findClassOrNull(CLASS_LOCAL_SERVICES, classLoader)
                ?: HookReflect.findClassOrNull(CLASS_LOCAL_SERVICES, null)
            if (localServicesClass != null) {
                cachedLocalServicesGetServiceMethod = HookReflect.findMethodExactOrNull(
                    localServicesClass,
                    "getService",
                    Class::class.java,
                )
            }

            cachedPmInternalClass = HookReflect.findClassOrNull(CLASS_PACKAGE_MANAGER_INTERNAL, classLoader)
                ?: HookReflect.findClassOrNull(CLASS_PACKAGE_MANAGER_INTERNAL, null)

            val activityThreadClass = HookReflect.findClassOrNull(CLASS_ACTIVITY_THREAD, null)
            if (activityThreadClass != null) {
                cachedActivityThreadCurrentAppMethod = HookReflect.findMethodExactOrNull(
                    activityThreadClass,
                    "currentApplication",
                )
            }
        } catch (_: Throwable) {
            // Non-fatal: missing optional handles fail safely during async background flush
        }
    }

    private fun findFieldByType(ownerClass: Class<*>, targetType: Class<*>): Field? {
        var current: Class<*>? = ownerClass
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (targetType.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    return field
                }
            }
            current = current.superclass
        }
        return null
    }

    /**
     * Registers a one-time PolicyCache listener so any Remote Preferences update asynchronously
     * refreshes in-memory UID allowlists and flushes audioserver/PlaybackActivityMonitor policies.
     */
    private fun registerDynamicRefreshListener(classLoader: ClassLoader) {
        if (!changeListenerRegistered.compareAndSet(false, true)) return
        PolicyCache.addPolicyChangeListener {
            scheduleCoalescedRefresh(
                classLoader = capturedSystemClassLoader ?: classLoader,
                delayMs = 150L,
                reason = "prefs_changed",
            )
        }
    }

    internal fun scheduleCoalescedRefresh(
        classLoader: ClassLoader,
        delayMs: Long,
        reason: String,
    ) {
        if (!coalescedFlushPending.compareAndSet(false, true)) return
        try {
            flushScheduler.schedule(
                {
                    coalescedFlushPending.set(false)
                    try {
                        refreshUidsAndFlushAudioPolicies(classLoader, reason)
                    } catch (t: Throwable) {
                        DualTrackLogger.logError(
                            PolicyConstants.SCOPE_SYSTEM,
                            TAG,
                            "cache_flush_$reason",
                            t,
                        )
                    }
                },
                delayMs.coerceAtLeast(0L),
                TimeUnit.MILLISECONDS,
            )
        } catch (t: Throwable) {
            coalescedFlushPending.set(false)
            DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "schedule_flush_$reason", t)
        }
    }

    /**
     * Schedules an asynchronous MIN_PRIORITY background UID resolution + audioserver/
     * PlaybackActivityMonitor cache refresh.
     */
    fun scheduleActiveCacheRefresh(
        classLoader: ClassLoader,
        delayMs: Long = 0L,
        reason: String = "init",
    ) {
        try {
            flushScheduler.schedule(
                {
                    try {
                        refreshUidsAndFlushAudioPolicies(classLoader, reason)
                    } catch (t: Throwable) {
                        DualTrackLogger.logError(
                            PolicyConstants.SCOPE_SYSTEM,
                            TAG,
                            "cache_flush_$reason",
                            t,
                        )
                    }
                },
                delayMs.coerceAtLeast(0L),
                TimeUnit.MILLISECONDS,
            )
        } catch (t: Throwable) {
            DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEM, TAG, "schedule_flush_$reason", t)
        }
    }

    /**
     * Runs EXCLUSIVELY on the MIN_PRIORITY background thread:
     * 1. Resolves real UIDs for allowAudioCapture & blockCaptureDetect packages and updates
     *    PolicyCache's pure in-memory ConcurrentHashMap<Int, Boolean> maps.
     * 2. Proactively invokes AudioSystem.setAllowedCapturePolicy(uid, 0) and
     *    PlaybackActivityMonitor.setAllowedCapturePolicy(uid, 1) to clear stale audioserver cache.
     */
    fun refreshUidsAndFlushAudioPolicies(
        classLoader: ClassLoader,
        reason: String = "manual",
    ): Int {
        val audioPackages = PolicyCache.audioPkgs
        val detectPackages = PolicyCache.detectPkgs

        // Refresh capture-detection UID map asynchronously so CaptureDetectHook stays 100% O(1) memory-only
        if (detectPackages.isEmpty()) {
            PolicyCache.replaceResolvedDetectUids(emptyMap())
        } else {
            val resolvedDetect = HashMap<Int, String>(detectPackages.size)
            for (pkg in detectPackages) {
                val uid = resolveUidForPackageOnBackground(pkg, classLoader)
                if (uid > 0) {
                    resolvedDetect[uid] = pkg
                }
            }
            if (resolvedDetect.isNotEmpty()) {
                PolicyCache.replaceResolvedDetectUids(resolvedDetect)
            }
        }

        if (audioPackages.isEmpty()) {
            PolicyCache.replaceResolvedAudioUids(emptyMap())
            return 0
        }

        val resolvedAudio = LinkedHashMap<Int, String>(audioPackages.size)
        for (pkg in audioPackages) {
            val uid = resolveUidForPackageOnBackground(pkg, classLoader)
            if (uid > 0) {
                resolvedAudio[uid] = pkg
            }
        }
        if (resolvedAudio.isNotEmpty()) {
            PolicyCache.replaceResolvedAudioUids(resolvedAudio)
        }

        val audioSystemMethod = cachedAudioSystemSetPolicyMethod
            ?: (HookReflect.findClassOrNull(CLASS_AUDIO_SYSTEM, classLoader)
                ?: HookReflect.findClassOrNull(CLASS_AUDIO_SYSTEM, null))
                ?.let { selectAudioSystemSetPolicyMethod(it) }
                ?.also { cachedAudioSystemSetPolicyMethod = it }
        val playbackMonitor = resolvePlaybackActivityMonitorInstance(classLoader)

        lastAudioFlushElapsedMs.set(SystemClock.elapsedRealtime())
        var flushedCount = 0
        for ((uid, pkg) in resolvedAudio) {
            try {
                val (audioSysOk, monitorOk) = flushPolicyUsingHandles(
                    uid = uid,
                    audioSystemMethod = audioSystemMethod,
                    playbackMonitorInstance = playbackMonitor,
                    playbackMonitorMethod = cachedPlaybackMonitorSetPolicyMethod,
                )
                if (audioSysOk || monitorOk) {
                    flushedCount++
                    DualTrackLogger.recordHit(TAG, pkg) {
                        "flush($reason) uid=$uid audioSystem=$audioSysOk playbackMonitor=$monitorOk"
                    }
                }
            } catch (t: Throwable) {
                DualTrackLogger.logError(
                    PolicyConstants.SCOPE_SYSTEM,
                    TAG,
                    "flush_pkg_$pkg",
                    t,
                )
            }
        }
        return flushedCount
    }

    /**
     * Layer 2: Hooks android.media.AudioSystem.setAllowedCapturePolicy(int uid, int flags) —
     * the final JNI gate into native audioserver (low-frequency; safe to deoptimize).
     * Forces flags = 0 (clearing AUDIO_FLAG_NO_MEDIA_PROJECTION and AUDIO_FLAG_NO_SYSTEM_CAPTURE)
     * for UIDs present in PolicyCache's pure in-memory audioAllowedUids map.
     */
    private fun hookAudioSystemGate(module: XposedModule, classLoader: ClassLoader): Int {
        val targetMethod = cachedAudioSystemSetPolicyMethod
            ?: (HookReflect.findClassOrNull(CLASS_AUDIO_SYSTEM, classLoader)
                ?: HookReflect.findClassOrNull(CLASS_AUDIO_SYSTEM, null))
                ?.let { selectAudioSystemSetPolicyMethod(it) }
            ?: return 0

        cachedAudioSystemSetPolicyMethod = targetMethod
        runCatching { module.deoptimize(targetMethod) }

        module.hook(targetMethod).intercept { chain ->
            if (PolicyCache.audioPkgs.isEmpty()) {
                return@intercept chain.proceed()
            }
            try {
                val args = chain.args
                if (args.size >= 2 && args[0] is Int && args[1] is Int) {
                    val uid = args[0] as Int
                    val flags = args[1] as Int
                    if (flags != AUDIO_SYSTEM_CAPTURE_ALLOW_ALL &&
                        PolicyCache.isAudioCaptureUidAllowed(uid)
                    ) {
                        val effectiveFlags = computeEffectiveAudioSystemFlags(flags, isAllowlisted = true)
                        val updatedArgs = args.toTypedArray()
                        updatedArgs[1] = effectiveFlags
                        val pkg = PolicyCache.getAudioPackageNameForUid(uid) ?: "uid:$uid"
                        DualTrackLogger.recordHit(TAG, pkg) {
                            "AudioSystem.setAllowedCapturePolicy(uid=$uid, flags=0x${flags.toString(16)}->0)"
                        }
                        return@intercept chain.proceed(updatedArgs)
                    }
                }
            } catch (t: Throwable) {
                DualTrackLogger.logError(
                    PolicyConstants.SCOPE_SYSTEM,
                    TAG,
                    "audioSystem_setAllowedCapturePolicy_cb",
                    t,
                )
            }
            chain.proceed()
        }
        return 1
    }

    /**
     * Lightweight AudioService.setMode listener (NO deoptimize, zero main-thread blocking).
     * When entering multiplayer voice chat (MODE_IN_COMMUNICATION = 3) or returning to
     * MODE_NORMAL (0) while allowAudioCapture has entries, asynchronously schedules a debounced
     * background cache flush so audioserver retains flags=0 for allowlisted games.
     */
    private fun hookAudioServiceSetMode(module: XposedModule, classLoader: ClassLoader): Int {
        val audioServiceClass = HookReflect.findClassOrNull(CLASS_AUDIO_SERVICE, classLoader)
            ?: return 0

        val targets = selectAudioServiceSetModeMethods(audioServiceClass)
        var count = 0
        for (method in targets) {
            // Pure observation listener: never deoptimize, never modify args, never block chain.proceed().
            // Only dispatches async audioserver cache refresh when audioPkgs is non-empty and >= 5s
            // has elapsed since the last refresh.
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                try {
                    if (PolicyCache.audioPkgs.isNotEmpty()) {
                        val args = chain.args
                        if (args.isNotEmpty() && args[0] is Int) {
                            val mode = args[0] as Int
                            val now = SystemClock.elapsedRealtime()
                            val lastFlush = lastAudioFlushElapsedMs.get()
                            if (shouldTriggerSetModeRefresh(mode, true, now, lastFlush) &&
                                lastAudioFlushElapsedMs.compareAndSet(lastFlush, now)
                            ) {
                                scheduleCoalescedRefresh(
                                    classLoader = capturedSystemClassLoader ?: classLoader,
                                    delayMs = 200L,
                                    reason = "setMode_$mode",
                                )
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Swallow all exceptions so AudioService.setMode is completely unaffected
                }
                result
            }
            count++
        }
        return count
    }

    internal fun selectAudioServiceSetModeMethods(audioServiceClass: Class<*>): List<Method> {
        return audioServiceClass.declaredMethods.filter { method ->
            method.name == "setMode" &&
                method.parameterCount >= 1 &&
                method.parameterTypes[0] == Int::class.javaPrimitiveType
        }.sortedByDescending { it.parameterCount }.take(2)
    }

    internal fun shouldTriggerFlushForAudioMode(mode: Int, hasAudioAllowlist: Boolean): Boolean {
        if (!hasAudioAllowlist) return false
        return mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_NORMAL
    }

    internal fun shouldTriggerSetModeRefresh(
        mode: Int,
        hasAudioAllowlist: Boolean,
        nowElapsedMs: Long,
        lastFlushElapsedMs: Long,
    ): Boolean {
        if (!shouldTriggerFlushForAudioMode(mode, hasAudioAllowlist)) return false
        return nowElapsedMs - lastFlushElapsedMs >= SET_MODE_REFRESH_COOLDOWN_MS
    }

    private fun selectGenerateAppInfoMethods(pkgInfoUtils: Class<*>): List<Method> {
        val candidates = pkgInfoUtils.declaredMethods.filter { method ->
            method.name == "generateApplicationInfo" &&
                method.returnType == ApplicationInfo::class.java &&
                method.parameterCount >= 3
        }
        return candidates.sortedByDescending { it.parameterCount }.take(2)
    }

    internal fun selectAudioSystemSetPolicyMethod(audioSystemClass: Class<*>): Method? {
        return audioSystemClass.declaredMethods.firstOrNull { method ->
            method.name == "setAllowedCapturePolicy" &&
                method.parameterCount == 2 &&
                method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                method.parameterTypes[1] == Int::class.javaPrimitiveType
        }?.apply { isAccessible = true }
    }

    internal fun computeEffectiveAudioSystemFlags(currentFlags: Int, isAllowlisted: Boolean): Int {
        return if (isAllowlisted) AUDIO_SYSTEM_CAPTURE_ALLOW_ALL else currentFlags
    }

    internal fun computeEffectiveServiceCapturePolicy(currentPolicy: Int, isAllowlisted: Boolean): Int {
        return if (isAllowlisted) ALLOW_CAPTURE_BY_ALL else currentPolicy
    }

    internal fun flushPolicyForTarget(
        uid: Int,
        audioSystemClass: Class<*>?,
        playbackMonitorInstance: Any?,
    ): Pair<Boolean, Boolean> {
        val intType = Int::class.javaPrimitiveType!!
        val audioSysMethod = audioSystemClass?.let { selectAudioSystemSetPolicyMethod(it) }
        val monitorMethod = playbackMonitorInstance?.let {
            HookReflect.findMethodExactOrNull(
                it.javaClass,
                "setAllowedCapturePolicy",
                intType,
                intType,
            )
        }
        return flushPolicyUsingHandles(uid, audioSysMethod, playbackMonitorInstance, monitorMethod)
    }

    private fun flushPolicyUsingHandles(
        uid: Int,
        audioSystemMethod: Method?,
        playbackMonitorInstance: Any?,
        playbackMonitorMethod: Method?,
    ): Pair<Boolean, Boolean> {
        val audioSysOk = if (audioSystemMethod != null) {
            try {
                audioSystemMethod.invoke(null, uid, AUDIO_SYSTEM_CAPTURE_ALLOW_ALL)
                true
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }

        val monitorOk = if (playbackMonitorInstance != null && playbackMonitorMethod != null) {
            try {
                playbackMonitorMethod.invoke(playbackMonitorInstance, uid, ALLOW_CAPTURE_BY_ALL)
                true
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }

        return audioSysOk to monitorOk
    }

    private fun resolvePlaybackActivityMonitorInstance(classLoader: ClassLoader): Any? {
        capturedPlaybackMonitorRef?.get()?.let { return it }

        return try {
            val getService = cachedServiceManagerGetServiceMethod ?: return null
            val audioService = getService.invoke(null, "audio") ?: return null
            val field = cachedAudioServiceMonitorField ?: return null
            val monitor = field.get(audioService)
            if (monitor != null) {
                capturedPlaybackMonitorRef = WeakReference(monitor)
            }
            monitor
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Resolves a package's real UID EXCLUSIVELY on the MIN_PRIORITY background thread.
     * Never invoked from any Hook intercept callback.
     */
    private fun resolveUidForPackageOnBackground(packageName: String, classLoader: ClassLoader): Int {
        // 1. PackageManagerInternal via LocalServices (authoritative in system_server, zero Binder IPC)
        try {
            val getService = cachedLocalServicesGetServiceMethod
            val pmInternalClass = cachedPmInternalClass
            if (getService != null && pmInternalClass != null) {
                val pmInternal = getService.invoke(null, pmInternalClass)
                if (pmInternal != null) {
                    val longFlagsUid = HookReflect.callMethodExactOrNull(
                        pmInternal,
                        "getPackageUid",
                        arrayOf(
                            String::class.java,
                            Long::class.javaPrimitiveType!!,
                            Int::class.javaPrimitiveType!!,
                        ),
                        packageName,
                        0L,
                        0,
                    ) as? Int
                    if (longFlagsUid != null && longFlagsUid > 0) {
                        return longFlagsUid
                    }
                    val intFlagsUid = HookReflect.callMethodExactOrNull(
                        pmInternal,
                        "getPackageUid",
                        arrayOf(
                            String::class.java,
                            Int::class.javaPrimitiveType!!,
                            Int::class.javaPrimitiveType!!,
                        ),
                        packageName,
                        0,
                        0,
                    ) as? Int
                    if (intFlagsUid != null && intFlagsUid > 0) {
                        return intFlagsUid
                    }
                }
            }
        } catch (_: Throwable) {
            // Fall through to currentApplication PackageManager
        }

        // 2. Fallback to currentApplication().packageManager (background thread only)
        try {
            val app = cachedActivityThreadCurrentAppMethod?.invoke(null) as? Application
            val uid = app?.packageManager?.getPackageUid(packageName, 0) ?: -1
            if (uid > 0) return uid
        } catch (_: Throwable) {
            // Package may not be installed or PM not ready yet
        }

        return -1
    }

    private fun hookCapturePolicyClass(
        module: XposedModule,
        classLoader: ClassLoader,
        className: String,
        captureMonitor: Boolean,
    ): Int {
        val targetClass = HookReflect.findClassOrNull(className, classLoader) ?: return 0
        val simpleName = targetClass.simpleName
        var count = 0

        val setTargets = targetClass.declaredMethods.filter { method ->
            method.name == "setAllowedCapturePolicy" &&
                method.parameterCount in 1..2 &&
                method.parameterTypes.all { it == Int::class.javaPrimitiveType }
        }.take(2)

        for (method in setTargets) {
            runCatching { module.deoptimize(method) }
            module.hook(method).intercept { chain ->
                if (captureMonitor) {
                    chain.thisObject?.let { capturedPlaybackMonitorRef = WeakReference(it) }
                }
                if (PolicyCache.audioPkgs.isEmpty()) {
                    return@intercept chain.proceed()
                }
                try {
                    val args = chain.args
                    if (args.isNotEmpty()) {
                        val (uid, policyIndex) = when {
                            args.size >= 2 && args[0] is Int && args[1] is Int ->
                                (args[0] as Int) to 1
                            args[0] is Int ->
                                Binder.getCallingUid() to 0
                            else -> null
                        } ?: return@intercept chain.proceed()

                        val currentPolicy = args[policyIndex] as Int
                        if (currentPolicy != ALLOW_CAPTURE_BY_ALL &&
                            PolicyCache.isAudioCaptureUidAllowed(uid)
                        ) {
                            val effectivePolicy = computeEffectiveServiceCapturePolicy(
                                currentPolicy = currentPolicy,
                                isAllowlisted = true,
                            )
                            val updatedArgs = args.toTypedArray()
                            updatedArgs[policyIndex] = effectivePolicy
                            val pkg = PolicyCache.getAudioPackageNameForUid(uid) ?: "uid:$uid"
                            DualTrackLogger.recordHit(TAG, pkg) {
                                "$simpleName.setAllowedCapturePolicy(uid=$uid, $currentPolicy->ALLOW_CAPTURE_BY_ALL)"
                            }
                            return@intercept chain.proceed(updatedArgs)
                        }
                    }
                } catch (t: Throwable) {
                    DualTrackLogger.logError(
                        PolicyConstants.SCOPE_SYSTEM,
                        TAG,
                        "setAllowedCapturePolicy_cb",
                        t,
                    )
                }
                chain.proceed()
            }
            count++
        }

        val getTargets = targetClass.declaredMethods.filter { method ->
            method.name == "getAllowedCapturePolicy" &&
                method.returnType == Int::class.javaPrimitiveType &&
                method.parameterCount in 0..1 &&
                method.parameterTypes.all { it == Int::class.javaPrimitiveType }
        }.take(2)

        for (method in getTargets) {
            // Query path: avoid deoptimize() to prevent ART interpreter overhead during audio routing.
            module.hook(method).intercept { chain ->
                if (captureMonitor) {
                    chain.thisObject?.let { capturedPlaybackMonitorRef = WeakReference(it) }
                }
                if (PolicyCache.audioPkgs.isEmpty()) {
                    return@intercept chain.proceed()
                }
                val result = chain.proceed()
                try {
                    val current = result as? Int
                    if (current != null && current != ALLOW_CAPTURE_BY_ALL) {
                        val args = chain.args
                        val uid = if (args.isNotEmpty() && args[0] is Int) {
                            args[0] as Int
                        } else {
                            Binder.getCallingUid()
                        }
                        if (PolicyCache.isAudioCaptureUidAllowed(uid)) {
                            val pkg = PolicyCache.getAudioPackageNameForUid(uid) ?: "uid:$uid"
                            DualTrackLogger.recordHit(TAG, pkg) {
                                "$simpleName.getAllowedCapturePolicy(uid=$uid)->ALLOW_CAPTURE_BY_ALL"
                            }
                            return@intercept ALLOW_CAPTURE_BY_ALL
                        }
                    }
                } catch (t: Throwable) {
                    DualTrackLogger.logError(
                        PolicyConstants.SCOPE_SYSTEM,
                        TAG,
                        "getAllowedCapturePolicy_cb",
                        t,
                    )
                }
                result
            }
            count++
        }

        return count
    }
}
