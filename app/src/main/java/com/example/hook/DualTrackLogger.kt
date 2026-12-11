package com.example.hook

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import com.example.data.PolicyConstants
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-stutter, zero-hot-path-IPC dual-track telemetry logger for system_server (libxposed API 102).
 *
 * Performance guarantees:
 * 1. Hot-path allowlist hits NEVER perform ContentProvider IPC, Broadcasts, file I/O, or
 *    synchronous app process wakeups.
 * 2. Hit counters use lock-free nested `ConcurrentHashMap<String, ConcurrentHashMap<String, AtomicLong>>`
 *    keyed by `(hookName, packageName)` — zero locks and zero string concatenation on hot paths.
 * 3. Verbose logging defaults to OFF (`false`). Even when enabled, XposedModule.log emission is
 *    strictly throttled per `(hookName, packageName)` to a >= 10-second window.
 * 4. Background ContentProvider reporting runs exclusively on a single `MIN_PRIORITY` daemon
 *    thread after a 28s boot-stabilization delay and on a >= 30-second periodic batch schedule,
 *    strictly gated by `UserManager.isUserUnlocked() == true`.
 */
object DualTrackLogger {
    private const val LOG_TAG = "ScreenPolicy"
    internal const val ERROR_THROTTLE_MS = 60_000L
    internal const val HIT_THROTTLE_MS = 10_000L
    internal const val PERIODIC_FLUSH_INTERVAL_MS = 30_000L
    private const val MAX_PENDING_REPORTS = 48
    private const val BOOT_IPC_DELAY_MS = 28_000L

    private val providerUri: Uri by lazy { Uri.parse(PolicyConstants.PROVIDER_URI_STRING) }

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ScreenPolicy-Telemetry").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private data class HookStatusRecord(
        val scope: String,
        val hookKey: String,
        val success: Boolean,
        val detail: String,
        val timestampMs: Long,
    )

    private data class PendingCall(
        val method: String,
        val extras: Bundle,
    )

    private val hookStatusMemory = ConcurrentHashMap<String, HookStatusRecord>()
    private val errorCooldowns = ConcurrentHashMap<String, AtomicLong>()

    // Lock-free nested maps keyed by (hookName -> (packageName -> AtomicLong)) to eliminate
    // string concatenation and allocation on high-frequency hot paths.
    private val hitCounters = ConcurrentHashMap<String, ConcurrentHashMap<String, AtomicLong>>()
    private val hitLogLastElapsedMs = ConcurrentHashMap<String, ConcurrentHashMap<String, AtomicLong>>()
    private val totalPendingHits = AtomicLong(0L)

    private val pendingQueue = ConcurrentLinkedQueue<PendingCall>()
    private val initialFlushScheduled = AtomicBoolean(false)
    private val bootIpcReady = AtomicBoolean(false)

    @Volatile
    private var moduleRef: XposedModule? = null

    @Volatile
    private var appContextRef: Context? = null

    fun attachModule(module: XposedModule) {
        moduleRef = module
    }

    fun attachContext(context: Context?) {
        if (context == null) return
        appContextRef = context.applicationContext ?: context
    }

    /**
     * Records hook mount result purely in memory (< 1ms, zero Binder IPC).
     */
    fun recordHookStatus(scope: String, hookKey: String, success: Boolean, detail: String) {
        val nowMs = System.currentTimeMillis()
        hookStatusMemory["$scope:$hookKey"] = HookStatusRecord(
            scope = scope,
            hookKey = hookKey,
            success = success,
            detail = detail,
            timestampMs = nowMs,
        )
        safeModuleLog(
            priority = if (success) Log.INFO else Log.WARN,
            line = "[$scope][$hookKey] mount=${if (success) "OK" else "FAIL"}: $detail",
        )

        val extras = Bundle().apply {
            putString(PolicyConstants.EXTRA_SCOPE, scope)
            putString(PolicyConstants.EXTRA_HOOK_KEY, hookKey)
            putBoolean(PolicyConstants.EXTRA_SUCCESS, success)
            putString(PolicyConstants.EXTRA_DETAIL, detail)
            putLong(PolicyConstants.EXTRA_TIMESTAMP, nowMs)
        }
        enqueuePending(PolicyConstants.METHOD_REPORT_STATUS, extras)
    }

    /**
     * Records startup mount timing summary purely in memory for deferred boot flush.
     */
    fun recordStartupSummary(scope: String, message: String) {
        safeModuleLog(Log.INFO, "[$scope][Startup] $message")
        val extras = Bundle().apply {
            putString(PolicyConstants.EXTRA_SCOPE, scope)
            putString(PolicyConstants.EXTRA_LEVEL, "INFO")
            putString(PolicyConstants.EXTRA_TAG, "Startup")
            putString(PolicyConstants.EXTRA_MESSAGE, message)
            putLong(PolicyConstants.EXTRA_TIMESTAMP, System.currentTimeMillis())
        }
        enqueuePending(PolicyConstants.METHOD_REPORT_LOG, extras)
    }

    /**
     * Schedules the first ContentProvider flush after boot stabilization (>= 28s) and starts
     * a >= 30s periodic background batch flush on the single MIN_PRIORITY daemon thread.
     */
    fun scheduleDeferredBootFlush(delayMs: Long = BOOT_IPC_DELAY_MS) {
        val effectiveDelay = delayMs.coerceAtLeast(15_000L)
        if (!initialFlushScheduled.compareAndSet(false, true)) return
        try {
            scheduler.scheduleWithFixedDelay(
                {
                    bootIpcReady.set(true)
                    flushBatchSafely()
                },
                effectiveDelay,
                PERIODIC_FLUSH_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        } catch (_: Throwable) {
            // Never disrupt system process if scheduler rejects
        }
    }

    fun logError(scope: String, tag: String, errorKey: String, throwable: Throwable) {
        val now = SystemClock.elapsedRealtime()
        val dedupeKey = "$scope:$tag:$errorKey"
        val slot = errorCooldowns.computeIfAbsent(dedupeKey) { AtomicLong(-ERROR_THROTTLE_MS) }
        val prev = slot.get()
        if (now - prev < ERROR_THROTTLE_MS || !slot.compareAndSet(prev, now)) return

        val msg = "${throwable.javaClass.simpleName}: ${throwable.message ?: errorKey}"
        safeModuleLog(Log.ERROR, "[$scope][$tag] ERROR ($errorKey): $msg", throwable)

        val extras = Bundle().apply {
            putString(PolicyConstants.EXTRA_SCOPE, scope)
            putString(PolicyConstants.EXTRA_LEVEL, "ERROR")
            putString(PolicyConstants.EXTRA_TAG, tag)
            putString(PolicyConstants.EXTRA_MESSAGE, "$errorKey -> $msg")
            putLong(PolicyConstants.EXTRA_TIMESTAMP, System.currentTimeMillis())
        }
        enqueuePending(PolicyConstants.METHOD_REPORT_LOG, extras)
    }

    /**
     * Lock-free, zero-IPC, zero-string-allocation hot-path hit recorder.
     *
     * - Increments an in-memory `AtomicLong` counter for `(hookName, packageName)` without locks.
     * - When `verboseLogging` is `false` (default): returns immediately with zero string allocation,
     *   zero logging, and zero IPC.
     * - When `verboseLogging` is `true`: emits at most one `XposedModule.log` entry per
     *   `(hookName, packageName)` every >= 10 seconds, and lets the >= 30s background timer batch
     *   aggregated hit counts to `TelemetryContentProvider`.
     */
    inline fun recordHit(
        hookName: String,
        packageName: String,
        actionProvider: () -> String = { "allowed" },
    ) {
        incrementHitCounter(hookName, packageName)
        if (!PolicyCache.isVerboseEnabled()) return
        val now = SystemClock.elapsedRealtime()
        if (tryAcquireHitLogSlot(hookName, packageName, now)) {
            emitThrottledVerboseHit(hookName, packageName, actionProvider())
        }
    }

    @PublishedApi
    internal fun incrementHitCounter(hookName: String, packageName: String): Long {
        val pkgMap = hitCounters[hookName] ?: hitCounters.computeIfAbsent(hookName) {
            ConcurrentHashMap()
        }
        val counter = pkgMap[packageName] ?: pkgMap.computeIfAbsent(packageName) {
            AtomicLong(0L)
        }
        totalPendingHits.incrementAndGet()
        return counter.incrementAndGet()
    }

    @PublishedApi
    internal fun tryAcquireHitLogSlot(
        hookName: String,
        packageName: String,
        nowElapsedMs: Long,
    ): Boolean {
        val pkgMap = hitLogLastElapsedMs[hookName] ?: hitLogLastElapsedMs.computeIfAbsent(hookName) {
            ConcurrentHashMap()
        }
        val lastSlot = pkgMap[packageName] ?: pkgMap.computeIfAbsent(packageName) {
            AtomicLong(Long.MIN_VALUE / 2)
        }
        val prev = lastSlot.get()
        if (nowElapsedMs - prev < HIT_THROTTLE_MS) {
            return false
        }
        return lastSlot.compareAndSet(prev, nowElapsedMs)
    }

    @PublishedApi
    internal fun emitThrottledVerboseHit(hookName: String, packageName: String, action: String) {
        safeModuleLog(
            Log.INFO,
            "[${PolicyConstants.SCOPE_SYSTEM}][$hookName] HIT: $packageName -> $action",
        )
    }

    /**
     * Atomically drains all accumulated lock-free hit counts for batched >= 30s background reporting.
     */
    internal fun drainAggregatedHits(): Map<String, Long> {
        if (totalPendingHits.getAndSet(0L) == 0L) return emptyMap()
        val drained = LinkedHashMap<String, Long>()
        for ((hookName, pkgMap) in hitCounters) {
            for ((pkg, counter) in pkgMap) {
                val delta = counter.getAndSet(0L)
                if (delta > 0L) {
                    drained["$hookName/$pkg"] = delta
                }
            }
        }
        return drained
    }

    internal fun resetCountersForTest() {
        hitCounters.clear()
        hitLogLastElapsedMs.clear()
        totalPendingHits.set(0L)
        errorCooldowns.clear()
    }

    fun snapshotHookStatusCount(): Int = hookStatusMemory.size

    private fun enqueuePending(method: String, extras: Bundle) {
        if (pendingQueue.size >= MAX_PENDING_REPORTS) {
            pendingQueue.poll()
        }
        pendingQueue.offer(PendingCall(method, extras))
    }

    /**
     * Runs exclusively on the single MIN_PRIORITY background scheduler thread (>= 30s period).
     * Never wakes up the app process when idle or while the device is locked.
     */
    private fun flushBatchSafely() {
        try {
            val hasPendingItems = !pendingQueue.isEmpty()
            val verbose = PolicyCache.isVerboseEnabled()
            val hasHitDeltas = totalPendingHits.get() > 0L

            if (!hasPendingItems && (!verbose || !hasHitDeltas)) {
                // Keep memory bounded if verbose logging is off
                if (!verbose && hasHitDeltas) {
                    drainAggregatedHits()
                }
                return
            }

            val ctx = resolveContext() ?: return
            if (!isUserUnlocked(ctx)) {
                return
            }

            // 1. Flush pending startup mount statuses and throttled error reports
            val drainedCalls = ArrayList<PendingCall>()
            while (true) {
                val item = pendingQueue.poll() ?: break
                drainedCalls.add(item)
            }
            for (item in drainedCalls) {
                val ok = dispatchToProvider(ctx, item.method, item.extras)
                if (!ok && pendingQueue.size < MAX_PENDING_REPORTS) {
                    // Re-queue for the next 30s cycle if provider is temporarily unavailable
                    pendingQueue.offer(item)
                }
            }

            // 2. Batch all accumulated allowlist hit counts into ONE single IPC call per >= 30s window
            if (verbose && hasHitDeltas) {
                val aggregated = drainAggregatedHits()
                if (aggregated.isNotEmpty()) {
                    val summary = aggregated.entries
                        .sortedByDescending { it.value }
                        .take(16)
                        .joinToString(", ") { (k, count) -> "$k×$count" }
                    val extras = Bundle().apply {
                        putString(PolicyConstants.EXTRA_SCOPE, PolicyConstants.SCOPE_SYSTEM)
                        putString(PolicyConstants.EXTRA_LEVEL, "HIT")
                        putString(PolicyConstants.EXTRA_TAG, "Batch")
                        putString(PolicyConstants.EXTRA_MESSAGE, summary)
                        putLong(PolicyConstants.EXTRA_TIMESTAMP, System.currentTimeMillis())
                    }
                    dispatchToProvider(ctx, PolicyConstants.METHOD_REPORT_LOG, extras)
                }
            }
        } catch (_: Throwable) {
            // Completely isolate telemetry failures
        }
    }

    private fun isUserUnlocked(ctx: Context): Boolean {
        return try {
            val um = ctx.getSystemService(UserManager::class.java)
            um?.isUserUnlocked ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun dispatchToProvider(ctx: Context, method: String, extras: Bundle): Boolean {
        return try {
            val result = ctx.contentResolver.call(providerUri, method, null, extras)
            result != null
        } catch (_: Throwable) {
            // App process may not be ready yet during direct boot; fail silently
            false
        }
    }

    private fun resolveContext(): Context? {
        appContextRef?.let { return it }
        return try {
            val atClass = HookReflect.findClassOrNull("android.app.ActivityThread", null)
                ?: return null
            val app = HookReflect.callStaticZeroArgOrNull(atClass, "currentApplication") as? Context
            if (app != null) {
                appContextRef = app
                app
            } else {
                val thread = HookReflect.callStaticZeroArgOrNull(atClass, "currentActivityThread")
                val sysCtx = thread?.let {
                    HookReflect.callZeroArgOrNull(it, "getSystemContext") as? Context
                }
                if (sysCtx != null) {
                    appContextRef = sysCtx
                }
                sysCtx
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun safeModuleLog(priority: Int, line: String, throwable: Throwable? = null) {
        try {
            val mod = moduleRef
            if (mod != null) {
                if (throwable != null) {
                    mod.log(priority, LOG_TAG, line, throwable)
                } else {
                    mod.log(priority, LOG_TAG, line)
                }
            } else {
                Log.println(priority, LOG_TAG, line)
            }
        } catch (_: Throwable) {
        }
    }
}
