package com.example

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.example.data.PolicyConstants
import com.example.data.PolicyJsonCodec
import com.example.hook.AudioCaptureHook
import com.example.hook.DualTrackLogger
import com.example.hook.PolicyCache
import com.example.model.AppPolicy
import com.example.model.GlobalPolicyConfig
import com.example.model.HookMountState
import com.example.model.HookStatusEntry
import com.example.model.LogLevel
import com.example.provider.TelemetryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `verify app name and modern libxposed API 102 single-scope system metadata resources`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertTrue(appName == "录屏策略" || appName == "ScreenPolicy")

        val classLoader = javaClass.classLoader!!
        val modulePropLines = classLoader.getResourceAsStream("META-INF/xposed/module.prop")
            ?.bufferedReader()?.readLines()?.filter { it.isNotEmpty() }.orEmpty()
        assertTrue(modulePropLines.contains("minApiVersion=102"))
        assertTrue(modulePropLines.contains("targetApiVersion=102"))
        assertTrue(modulePropLines.contains("staticScope=true"))
        val descLine = modulePropLines.firstOrNull { it.startsWith("description=") }
        assertTrue(descLine != null && descLine.length > "description=".length)
        assertFalse(descLine!!.contains("systemui", ignoreCase = true))
        assertFalse(descLine.contains("dashboard", ignoreCase = true))

        val javaInit = classLoader.getResourceAsStream("META-INF/xposed/java_init.list")
            ?.bufferedReader()?.readLines()?.filter { it.isNotEmpty() }.orEmpty()
        assertEquals(listOf("com.example.hook.PolicyModuleEntry"), javaInit)

        val scopes = classLoader.getResourceAsStream("META-INF/xposed/scope.list")
            ?.bufferedReader()?.readLines()?.filter { it.isNotEmpty() }.orEmpty()
        assertEquals(listOf("system"), scopes)
    }

    @Test
    fun `policy json codec round-trips 4 independent switches and defaults verboseLogging off`() {
        assertFalse(GlobalPolicyConfig().verboseLogging)

        val original = GlobalPolicyConfig(
            verboseLogging = true,
            appPolicies = mapOf(
                "com.demo.game" to AppPolicy(
                    allowScreenshot = true,
                    allowScreenRecord = false,
                    allowAudioCapture = true,
                    blockCaptureDetect = false,
                ),
                "com.demo.untouched" to AppPolicy(),
            ),
        )
        val encoded = PolicyJsonCodec.encode(original, prettyIndent = 2)
        assertFalse(encoded.contains("fixGameDashboardRecord"))
        assertFalse(encoded.contains("autoConfirmGameDashboardRecord"))

        val decoded = PolicyJsonCodec.decode(encoded)
        assertTrue(decoded.verboseLogging)
        assertEquals(1, decoded.appPolicies.size)
        assertEquals(
            AppPolicy(
                allowScreenshot = true,
                allowScreenRecord = false,
                allowAudioCapture = true,
                blockCaptureDetect = false,
            ),
            decoded.appPolicies["com.demo.game"],
        )
        assertFalse(decoded.appPolicies.containsKey("com.demo.untouched"))
    }

    @Test
    fun `legacy backup json with deprecated GameDashboard and disableSecure fields deserializes cleanly`() {
        val legacyV1Json = """
            {
              "version": 1,
              "fixGameDashboardRecord": true,
              "autoConfirmGameDashboardRecord": true,
              "verboseLogging": false,
              "unknownFutureKey": "ignored",
              "apps": {
                "com.legacy.app": {
                  "disableSecure": true,
                  "allowAudioCapture": false,
                  "blockCaptureDetect": true,
                  "legacyUnusedFlag": 123
                }
              }
            }
        """.trimIndent()

        val decoded = PolicyJsonCodec.decode(legacyV1Json)
        assertFalse(decoded.verboseLogging)
        assertEquals(
            AppPolicy(
                allowScreenshot = true,
                allowScreenRecord = true,
                allowAudioCapture = false,
                blockCaptureDetect = true,
            ),
            decoded.appPolicies["com.legacy.app"],
        )

        // Strict backup import must also ignore deprecated GameDashboard fields without throwing
        val legacyV2Backup = """
            {
              "version": 2,
              "fixGameDashboardRecord": true,
              "autoConfirmGameDashboardRecord": true,
              "verboseLogging": true,
              "apps": {
                "com.tencent.tmgp.dfm": {
                  "allowScreenshot": false,
                  "allowScreenRecord": true,
                  "allowAudioCapture": true,
                  "blockCaptureDetect": false
                }
              }
            }
        """.trimIndent()

        val imported = PolicyJsonCodec.decodeBackupStrict(legacyV2Backup)
        assertTrue(imported.verboseLogging)
        assertEquals(1, imported.appPolicies.size)
        assertEquals(
            AppPolicy(
                allowScreenshot = false,
                allowScreenRecord = true,
                allowAudioCapture = true,
                blockCaptureDetect = false,
            ),
            imported.appPolicies["com.tencent.tmgp.dfm"],
        )
    }

    @Test
    fun `backup codec generates dated filename and strictly validates active JSON schema fields`() {
        val fileName = PolicyJsonCodec.defaultBackupFileName()
        assertTrue(Regex("^ScreenPolicy-backup-\\d{8}\\.json$").matches(fileName))

        val original = GlobalPolicyConfig(
            verboseLogging = false,
            appPolicies = mapOf(
                "com.demo.bank" to AppPolicy(
                    allowScreenshot = true,
                    allowScreenRecord = true,
                    allowAudioCapture = false,
                    blockCaptureDetect = true,
                ),
            ),
        )
        val exported = PolicyJsonCodec.encode(original, prettyIndent = 2)
        val restored = PolicyJsonCodec.decodeBackupStrict(exported)
        assertEquals(original, restored)

        val invalidSamples = listOf(
            "",
            "not json at all",
            "{}",
            """{"hello":"world"}""",
            """{"version":99,"apps":{}}""",
            """{"version":2,"apps":[]}""",
            """{"version":2,"verboseLogging":"yes","apps":{}}""",
            """{"version":2,"apps":{"invalid_pkg_no_dot":{"allowScreenshot":true}}}""",
            """{"version":2,"apps":{"com.demo.app":"not_an_object"}}""",
            """{"version":2,"apps":{"com.demo.app":{"allowScreenshot":"true"}}}""",
        )
        for (sample in invalidSamples) {
            val failed = runCatching { PolicyJsonCodec.decodeBackupStrict(sample) }.isFailure
            assertTrue("Expected schema rejection for: $sample", failed)
        }
    }

    @Test
    fun `telemetry store caps ring buffer at 200 entries, tracks 4 system hooks, and checks boot session`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TelemetryStore.clearLogs(context)
        repeat(215) { idx ->
            TelemetryStore.appendLog(
                context = context,
                source = PolicyConstants.SCOPE_SYSTEM,
                level = LogLevel.INFO,
                tag = "Test",
                message = "entry-$idx",
            )
        }
        assertEquals(PolicyConstants.MAX_LOG_ENTRIES, TelemetryStore.logs.value.size)
        assertEquals("entry-214", TelemetryStore.logs.value.first().message)

        val defaultStatuses = TelemetryStore.defaultHookStatusMap()
        assertEquals(4, defaultStatuses.size)
        assertTrue(defaultStatuses.values.all { it.scope == PolicyConstants.SCOPE_SYSTEM })

        val currentBootEntry = HookStatusEntry(
            key = PolicyConstants.HOOK_SCREENSHOT,
            scope = PolicyConstants.SCOPE_SYSTEM,
            state = HookMountState.READY,
            updatedAtMs = System.currentTimeMillis(),
            bootCount = 12,
        )
        assertTrue(TelemetryStore.isEntryFromCurrentBoot(currentBootEntry, currentBootCount = 12))
        assertFalse(TelemetryStore.isEntryFromCurrentBoot(currentBootEntry, currentBootCount = 13))

        TelemetryStore.clearLogs(context)
    }

    @Test
    fun `hot-path hit counters are lock-free and verbose logging throttles at 10s per hook and package`() {
        DualTrackLogger.resetCountersForTest()
        assertTrue(DualTrackLogger.HIT_THROTTLE_MS >= 10_000L)
        assertTrue(DualTrackLogger.PERIODIC_FLUSH_INTERVAL_MS >= 30_000L)

        // Lock-free in-memory counting without IPC
        repeat(120) {
            DualTrackLogger.incrementHitCounter("ScreenRecord", "com.demo.game")
        }
        repeat(3) {
            DualTrackLogger.incrementHitCounter("AudioCapture", "com.demo.game")
        }
        val drained = DualTrackLogger.drainAggregatedHits()
        assertEquals(120L, drained["ScreenRecord/com.demo.game"])
        assertEquals(3L, drained["AudioCapture/com.demo.game"])
        assertTrue(DualTrackLogger.drainAggregatedHits().isEmpty())

        // >= 10s throttle window per (hookName, packageName)
        assertTrue(DualTrackLogger.tryAcquireHitLogSlot("ScreenRecord", "com.demo.game", nowElapsedMs = 1_000L))
        assertFalse(DualTrackLogger.tryAcquireHitLogSlot("ScreenRecord", "com.demo.game", nowElapsedMs = 5_000L))
        assertFalse(DualTrackLogger.tryAcquireHitLogSlot("ScreenRecord", "com.demo.game", nowElapsedMs = 10_999L))
        assertTrue(DualTrackLogger.tryAcquireHitLogSlot("ScreenRecord", "com.demo.game", nowElapsedMs = 11_000L))

        // Different package or different hook has an independent throttle window
        assertTrue(DualTrackLogger.tryAcquireHitLogSlot("ScreenRecord", "com.other.app", nowElapsedMs = 5_000L))
        assertTrue(DualTrackLogger.tryAcquireHitLogSlot("AudioCapture", "com.demo.game", nowElapsedMs = 5_000L))

        DualTrackLogger.resetCountersForTest()
    }

    @Test
    fun `seven accent palettes, google sans flex typography, and about links are valid`() {
        val palettes = com.example.model.AccentPalette.entries
        assertEquals(7, palettes.size)
        palettes.forEach { palette ->
            assertEquals(palette, com.example.model.AccentPalette.fromKey(palette.key))
            val light = com.example.ui.theme.colorSchemeForPalette(palette, darkTheme = false)
            val dark = com.example.ui.theme.colorSchemeForPalette(palette, darkTheme = true)
            assertTrue(light.primary != dark.primary)
            val preview = com.example.ui.theme.previewColorsForPalette(palette)
            assertEquals(light.primary, preview.primary)
        }

        val typo = com.example.ui.theme.ExpressiveTypography
        assertEquals(com.example.ui.theme.GoogleSansFlexFamily, typo.headlineSmall.fontFamily)
        assertEquals(com.example.ui.theme.GoogleSansFlexFamily, typo.titleMedium.fontFamily)
        assertEquals(com.example.ui.theme.TabularNumericFeature, typo.labelLarge.fontFeatureSettings)
        assertEquals(com.example.ui.theme.TabularNumericFeature, typo.labelMedium.fontFeatureSettings)

        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(
            "https://github.com/LntanoMinecraft/ScreenPolicy",
            com.example.ui.screens.AboutLinks.GITHUB_URL,
        )
        assertEquals(
            "https://www.coolapk.com/u/34054336",
            com.example.ui.screens.AboutLinks.COOLAPK_WEB_URL,
        )
        assertTrue(context.getString(R.string.about_github_subtitle).contains("LntanoMinecraft/ScreenPolicy"))
        assertTrue(context.getString(R.string.about_coolapk_subtitle).contains("34054336"))
        assertTrue(context.getString(R.string.about_tagline).isNotBlank())
        assertFalse(context.getString(R.string.about_scope_label).contains("systemui", ignoreCase = true))
    }

    @Test
    fun `policy cache applies remote preferences immediately and service state evaluates system scope`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_remote_prefs_mirror", Context.MODE_PRIVATE)
        val config = GlobalPolicyConfig(
            verboseLogging = false,
            appPolicies = mapOf(
                "com.example.protected" to AppPolicy(
                    allowScreenshot = true,
                    allowScreenRecord = false,
                    allowAudioCapture = true,
                    blockCaptureDetect = true,
                ),
            ),
        )
        prefs.edit()
            .putString(PolicyConstants.PREF_KEY_CONFIG_JSON, PolicyJsonCodec.encode(config))
            .putBoolean(PolicyConstants.PREF_KEY_VERBOSE_LOGGING, false)
            .commit()

        PolicyCache.applyFromPreferences(prefs)
        assertTrue(PolicyCache.isScreenshotAllowed("com.example.protected"))
        assertFalse(PolicyCache.isScreenRecordAllowed("com.example.protected"))
        assertTrue(PolicyCache.isAudioCaptureAllowed("com.example.protected"))
        assertTrue(PolicyCache.isBlockCaptureDetectEnabled("com.example.protected"))
        assertFalse(PolicyCache.isVerboseEnabled())

        val activeState = com.example.data.XposedServiceState(
            connected = true,
            frameworkName = "LSPosed",
            apiVersion = 102,
            scopes = setOf("system"),
        )
        assertTrue(activeState.hasSystemScope)

        val emptyScopeState = com.example.data.XposedServiceState(
            connected = true,
            frameworkName = "LSPosed",
            apiVersion = 102,
            scopes = emptySet(),
        )
        assertFalse(emptyScopeState.hasSystemScope)
    }

    @Suppress("unused")
    private class FakeAudioSystem {
        companion object {
            @JvmStatic
            var lastUid: Int = -1

            @JvmStatic
            var lastFlags: Int = -1

            @JvmStatic
            fun setAllowedCapturePolicy(uid: Int, flags: Int): Int {
                lastUid = uid
                lastFlags = flags
                return 0
            }

            @JvmStatic
            fun setAllowedCapturePolicy(uid: Int, flags: String): Int = -1
        }
    }

    @Suppress("unused")
    private class FakePlaybackActivityMonitor {
        var lastUid: Int = -1
        var lastPolicy: Int = -1

        fun setAllowedCapturePolicy(uid: Int, capturePolicy: Int): Int {
            lastUid = uid
            lastPolicy = capturePolicy
            return 0
        }
    }

    @Test
    fun `audio capture hook clears audioserver flags, flushes cache, and works independently of screenshot or record flags`() {
        // 1. Exact (int, int) method matching on AudioSystem
        val matched = AudioCaptureHook.selectAudioSystemSetPolicyMethod(
            FakeAudioSystem::class.java,
        )
        assertTrue(matched != null)
        assertEquals(2, matched!!.parameterCount)
        assertEquals(Int::class.javaPrimitiveType, matched.parameterTypes[0])
        assertEquals(Int::class.javaPrimitiveType, matched.parameterTypes[1])

        // 2. Clears AUDIO_FLAG_NO_MEDIA_PROJECTION (0x400) | AUDIO_FLAG_NO_SYSTEM_CAPTURE (0x800)
        assertEquals(
            0,
            AudioCaptureHook.computeEffectiveAudioSystemFlags(
                currentFlags = 0x400 or 0x800,
                isAllowlisted = true,
            ),
        )
        assertEquals(
            0x400,
            AudioCaptureHook.computeEffectiveAudioSystemFlags(
                currentFlags = 0x400,
                isAllowlisted = false,
            ),
        )

        // 3. Service policy forced to ALLOW_CAPTURE_BY_ALL (1) when allowlisted
        assertEquals(
            AudioCaptureHook.ALLOW_CAPTURE_BY_ALL,
            AudioCaptureHook.computeEffectiveServiceCapturePolicy(
                currentPolicy = 3,
                isAllowlisted = true,
            ),
        )
        assertEquals(
            3,
            AudioCaptureHook.computeEffectiveServiceCapturePolicy(
                currentPolicy = 3,
                isAllowlisted = false,
            ),
        )

        // 4. Active cache flush invokes AudioSystem(uid, 0) and PlaybackActivityMonitor(uid, 1)
        FakeAudioSystem.lastUid = -1
        FakeAudioSystem.lastFlags = -1
        val fakeMonitor = FakePlaybackActivityMonitor()
        val (audioSysOk, monitorOk) = AudioCaptureHook.flushPolicyForTarget(
            uid = 10288,
            audioSystemClass = FakeAudioSystem::class.java,
            playbackMonitorInstance = fakeMonitor,
        )
        assertTrue(audioSysOk)
        assertTrue(monitorOk)
        assertEquals(10288, FakeAudioSystem.lastUid)
        assertEquals(0, FakeAudioSystem.lastFlags)
        assertEquals(10288, fakeMonitor.lastUid)
        assertEquals(1, fakeMonitor.lastPolicy)

        // 5. Audio-only allowlist works independently of screenshot/screenRecord and notifies listeners
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_audio_only_prefs", Context.MODE_PRIVATE)
        val audioOnlyConfig = GlobalPolicyConfig(
            appPolicies = mapOf(
                "com.tencent.tmgp.dfm" to AppPolicy(
                    allowScreenshot = false,
                    allowScreenRecord = false,
                    allowAudioCapture = true,
                    blockCaptureDetect = false,
                ),
            ),
        )
        prefs.edit()
            .putString(PolicyConstants.PREF_KEY_CONFIG_JSON, PolicyJsonCodec.encode(audioOnlyConfig))
            .commit()

        var listenerTriggered = 0
        val listener: () -> Unit = { listenerTriggered++ }
        PolicyCache.addPolicyChangeListener(listener)
        try {
            PolicyCache.applyFromPreferences(prefs)
            assertEquals(1, listenerTriggered)
            assertTrue(PolicyCache.isAudioCaptureAllowed("com.tencent.tmgp.dfm"))
            assertFalse(PolicyCache.isScreenshotAllowed("com.tencent.tmgp.dfm"))
            assertFalse(PolicyCache.isScreenRecordAllowed("com.tencent.tmgp.dfm"))
            assertEquals(setOf("com.tencent.tmgp.dfm"), PolicyCache.audioPkgs)
            assertTrue(PolicyCache.screenshotPkgs.isEmpty())
            assertTrue(PolicyCache.screenRecordPkgs.isEmpty())
            assertTrue(PolicyCache.detectPkgs.isEmpty())

            // Pure in-memory O(1) UID lookup: miss immediately returns false without blocking
            assertFalse(PolicyCache.isAudioCaptureUidAllowed(10999))
            PolicyCache.registerAudioUidForTest(10288, "com.tencent.tmgp.dfm")
            assertTrue(PolicyCache.isAudioCaptureUidAllowed(10288))
            assertEquals("com.tencent.tmgp.dfm", PolicyCache.getAudioPackageNameForUid(10288))
        } finally {
            PolicyCache.removePolicyChangeListener(listener)
        }
    }

    @Test
    fun `audio service setMode observer enforces 5s cooldown and triggers only for communication or normal modes`() {
        assertTrue(AudioCaptureHook.SET_MODE_REFRESH_COOLDOWN_MS >= 5_000L)

        assertTrue(
            AudioCaptureHook.shouldTriggerSetModeRefresh(
                mode = AudioManager.MODE_IN_COMMUNICATION,
                hasAudioAllowlist = true,
                nowElapsedMs = 10_000L,
                lastFlushElapsedMs = 5_000L,
            )
        )
        assertFalse(
            AudioCaptureHook.shouldTriggerSetModeRefresh(
                mode = AudioManager.MODE_IN_COMMUNICATION,
                hasAudioAllowlist = true,
                nowElapsedMs = 9_999L,
                lastFlushElapsedMs = 5_000L,
            )
        )
        assertTrue(
            AudioCaptureHook.shouldTriggerSetModeRefresh(
                mode = AudioManager.MODE_NORMAL,
                hasAudioAllowlist = true,
                nowElapsedMs = 20_000L,
                lastFlushElapsedMs = 10_000L,
            )
        )
        assertFalse(
            AudioCaptureHook.shouldTriggerSetModeRefresh(
                mode = AudioManager.MODE_IN_COMMUNICATION,
                hasAudioAllowlist = false,
                nowElapsedMs = 20_000L,
                lastFlushElapsedMs = 0L,
            )
        )
        assertFalse(
            AudioCaptureHook.shouldTriggerSetModeRefresh(
                mode = AudioManager.MODE_IN_CALL,
                hasAudioAllowlist = true,
                nowElapsedMs = 20_000L,
                lastFlushElapsedMs = 0L,
            )
        )
        assertFalse(
            AudioCaptureHook.shouldTriggerSetModeRefresh(
                mode = AudioManager.MODE_RINGTONE,
                hasAudioAllowlist = true,
                nowElapsedMs = 20_000L,
                lastFlushElapsedMs = 0L,
            )
        )

        @Suppress("unused")
        class FakeAudioServiceMode {
            fun setMode(mode: Int, cb: Any?, callingPkg: String) = Unit
            fun setMode(invalid: String) = Unit
        }
        val modeMethods = AudioCaptureHook.selectAudioServiceSetModeMethods(
            FakeAudioServiceMode::class.java,
        )
        assertEquals(1, modeMethods.size)
        assertEquals(Int::class.javaPrimitiveType, modeMethods.first().parameterTypes[0])
    }
}
