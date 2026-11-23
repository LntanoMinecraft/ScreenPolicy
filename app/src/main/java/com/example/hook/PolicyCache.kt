package com.example.hook

import android.content.SharedPreferences
import com.example.data.PolicyConstants
import com.example.data.PolicyJsonCodec
import com.example.model.AppPolicy
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lock-free, zero-IPC, zero-reflection runtime policy cache for system_server and SystemUI.
 *
 * Performance contract:
 * - Splits allowlisted packages into 4 independent immutable `@Volatile Set<String>` snapshots
 *   (`screenshotPkgs`, `screenRecordPkgs`, `audioPkgs`, `detectPkgs`) rebuilt atomically off
 *   hot paths whenever Remote Preferences load or change.
 * - Maintains pure in-memory `ConcurrentHashMap<Int, Boolean>` UID sets (`audioAllowedUids`,
 *   `detectAllowedUids`) populated asynchronously ONLY on a MIN_PRIORITY background thread.
 * - NEVER invokes PackageManager, ActivityThread, or any Binder IPC on any Hook hot path;
 *   cache misses immediately return false with zero blocking.
 */
object PolicyCache {
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    var screenshotPkgs: Set<String> = emptySet()
        private set

    @Volatile
    var screenRecordPkgs: Set<String> = emptySet()
        private set

    @Volatile
    var audioPkgs: Set<String> = emptySet()
        private set

    @Volatile
    var detectPkgs: Set<String> = emptySet()
        private set

    val audioAllowedUids: ConcurrentHashMap<Int, Boolean> = ConcurrentHashMap()
    private val audioUidToPackage: ConcurrentHashMap<Int, String> = ConcurrentHashMap()

    val detectAllowedUids: ConcurrentHashMap<Int, Boolean> = ConcurrentHashMap()
    private val detectUidToPackage: ConcurrentHashMap<Int, String> = ConcurrentHashMap()

    private val prefsChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ ->
        try {
            applyFromPreferences(prefs)
        } catch (_: Throwable) {
            // Never disrupt framework callback thread
        }
    }

    @Volatile
    var fixGameDashboardRecord: Boolean = true
        private set

    @Volatile
    var autoConfirmGameDashboardRecord: Boolean = false
        private set

    @Volatile
    var verboseLogging: Boolean = false
        private set

    fun init(module: XposedModule, scope: String) {
        try {
            val prefs = module.getRemotePreferences(PolicyConstants.REMOTE_PREFS_GROUP)
            remotePrefs = prefs
            applyFromPreferences(prefs)
            prefs.registerOnSharedPreferenceChangeListener(prefsChangeListener)
        } catch (t: Throwable) {
            DualTrackLogger.logError(scope, "PolicyCache", "init_remote_prefs_failed", t)
        }
    }

    fun addPolicyChangeListener(listener: () -> Unit) {
        changeListeners.addIfAbsent(listener)
    }

    internal fun removePolicyChangeListener(listener: () -> Unit) {
        changeListeners.remove(listener)
    }

    internal fun applyFromPreferences(prefs: SharedPreferences) {
        val raw = prefs.getString(PolicyConstants.PREF_KEY_CONFIG_JSON, null)
        val config = runCatching { PolicyJsonCodec.decode(raw) }.getOrDefault(
            com.example.model.GlobalPolicyConfig()
        )
        fixGameDashboardRecord = prefs.getBoolean(
            PolicyConstants.PREF_KEY_FIX_GAME_DASHBOARD,
            config.fixGameDashboardRecord,
        )
        autoConfirmGameDashboardRecord = prefs.getBoolean(
            PolicyConstants.PREF_KEY_AUTO_CONFIRM_GAME_DASHBOARD,
            config.autoConfirmGameDashboardRecord,
        )
        verboseLogging = prefs.getBoolean(
            PolicyConstants.PREF_KEY_VERBOSE_LOGGING,
            config.verboseLogging,
        )

        val nextScreenshot = HashSet<String>()
        val nextScreenRecord = HashSet<String>()
        val nextAudio = HashSet<String>()
        val nextDetect = HashSet<String>()

        config.appPolicies.forEach { (pkg: String, policy: AppPolicy) ->
            if (pkg.isEmpty()) return@forEach
            if (policy.allowScreenshot) nextScreenshot.add(pkg)
            if (policy.allowScreenRecord) nextScreenRecord.add(pkg)
            if (policy.allowAudioCapture) nextAudio.add(pkg)
            if (policy.blockCaptureDetect) nextDetect.add(pkg)
        }

        screenshotPkgs = if (nextScreenshot.isEmpty()) {
            emptySet()
        } else {
            Collections.unmodifiableSet(nextScreenshot)
        }
        screenRecordPkgs = if (nextScreenRecord.isEmpty()) {
            emptySet()
        } else {
            Collections.unmodifiableSet(nextScreenRecord)
        }
        audioPkgs = if (nextAudio.isEmpty()) {
            emptySet()
        } else {
            Collections.unmodifiableSet(nextAudio)
        }
        detectPkgs = if (nextDetect.isEmpty()) {
            emptySet()
        } else {
            Collections.unmodifiableSet(nextDetect)
        }

        if (nextAudio.isEmpty()) {
            audioAllowedUids.clear()
            audioUidToPackage.clear()
        }
        if (nextDetect.isEmpty()) {
            detectAllowedUids.clear()
            detectUidToPackage.clear()
        }

        for (listener in changeListeners) {
            try {
                listener()
            } catch (_: Throwable) {
                // Keep policy change dispatch isolated
            }
        }
    }

    fun isScreenshotAllowed(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        return screenshotPkgs.contains(packageName)
    }

    fun isScreenRecordAllowed(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        return screenRecordPkgs.contains(packageName)
    }

    fun isAudioCaptureAllowed(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        return audioPkgs.contains(packageName)
    }

    fun isBlockCaptureDetectEnabled(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        return detectPkgs.contains(packageName)
    }

    fun isAudioCaptureUidAllowed(uid: Int): Boolean {
        if (uid <= 0 || audioPkgs.isEmpty()) return false
        return audioAllowedUids[uid] == true
    }

    fun getAudioPackageNameForUid(uid: Int): String? {
        return audioUidToPackage[uid]
    }

    fun isCaptureDetectUidAllowed(uid: Int): Boolean {
        if (uid <= 0 || detectPkgs.isEmpty()) return false
        return detectAllowedUids[uid] == true
    }

    fun getCaptureDetectPackageNameForUid(uid: Int): String? {
        return detectUidToPackage[uid]
    }

    /**
     * Atomically reconciles the in-memory audio UID allowlist from background UID resolution.
     * Only invoked on MIN_PRIORITY background threads — never on Hook hot paths.
     */
    internal fun replaceResolvedAudioUids(uidToPkg: Map<Int, String>) {
        val allowedSet = uidToPkg.keys
        val iter = audioAllowedUids.keys.iterator()
        while (iter.hasNext()) {
            val existingUid = iter.next()
            if (!allowedSet.contains(existingUid)) {
                iter.remove()
                audioUidToPackage.remove(existingUid)
            }
        }
        uidToPkg.forEach { (uid, pkg) ->
            if (uid > 0 && pkg.isNotEmpty()) {
                audioAllowedUids[uid] = true
                audioUidToPackage[uid] = pkg
            }
        }
    }

    /**
     * Atomically reconciles the in-memory capture-detection UID allowlist from background UID resolution.
     * Only invoked on MIN_PRIORITY background threads — never on Hook hot paths.
     */
    internal fun replaceResolvedDetectUids(uidToPkg: Map<Int, String>) {
        val allowedSet = uidToPkg.keys
        val iter = detectAllowedUids.keys.iterator()
        while (iter.hasNext()) {
            val existingUid = iter.next()
            if (!allowedSet.contains(existingUid)) {
                iter.remove()
                detectUidToPackage.remove(existingUid)
            }
        }
        uidToPkg.forEach { (uid, pkg) ->
            if (uid > 0 && pkg.isNotEmpty()) {
                detectAllowedUids[uid] = true
                detectUidToPackage[uid] = pkg
            }
        }
    }

    internal fun registerAudioUidForTest(uid: Int, packageName: String) {
        if (uid > 0 && packageName.isNotEmpty()) {
            audioAllowedUids[uid] = true
            audioUidToPackage[uid] = packageName
        }
    }

    internal fun registerDetectUidForTest(uid: Int, packageName: String) {
        if (uid > 0 && packageName.isNotEmpty()) {
            detectAllowedUids[uid] = true
            detectUidToPackage[uid] = packageName
        }
    }

    fun isGameDashboardFixEnabled(): Boolean {
        return fixGameDashboardRecord
    }

    fun isGameDashboardAutoConfirmEnabled(): Boolean {
        return fixGameDashboardRecord && autoConfirmGameDashboardRecord
    }

    fun isVerboseEnabled(): Boolean {
        return verboseLogging
    }
}
