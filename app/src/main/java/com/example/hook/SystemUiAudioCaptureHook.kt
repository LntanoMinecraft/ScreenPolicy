package com.example.hook

import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import com.example.data.PolicyConstants
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Lightweight SystemUI hook (mounted inside the existing 12s deferred worker) adapting
 * AudioPlaybackCaptureConfiguration.Builder.build() for native screen recording when
 * allowAudioCapture packages are configured.
 *
 * Behavior:
 * - Immediate O(1) short-circuit when PolicyCache.audioPkgs is empty.
 * - Ensures USAGE_MEDIA, USAGE_GAME, and USAGE_UNKNOWN are matched via public SDK APIs.
 * - Best-effort compatibility for multiplayer voice-chat streams (USAGE_VOICE_COMMUNICATION)
 *   using pre-cached reflection handles without mutating or breaking native configuration if
 *   restricted by Android 17 framework validation.
 * - Zero deoptimize(), zero reflection lookups inside intercept, full isolated try-catch fallback.
 */
object SystemUiAudioCaptureHook {
    private const val TAG = "SystemUiAudioCfg"
    private const val CLASS_CAPTURE_CONFIG_BUILDER =
        "android.media.AudioPlaybackCaptureConfiguration\$Builder"
    private const val RULE_MATCH_ATTRIBUTE_USAGE = 0x1 // AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE

    @Volatile
    private var cachedMixingRuleBuilderField: Field? = null

    @Volatile
    private var cachedAddRuleMethod: Method? = null

    private val commAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .build()
    }

    fun install(module: XposedModule, classLoader: ClassLoader): Pair<Boolean, String> {
        return try {
            val builderClass = HookReflect.findClassOrNull(CLASS_CAPTURE_CONFIG_BUILDER, classLoader)
                ?: HookReflect.findClassOrNull(CLASS_CAPTURE_CONFIG_BUILDER, null)
                ?: return false to "CaptureCfgBuilder:ClassNotFound"

            val buildMethod = HookReflect.findMethodExactOrNull(builderClass, "build")
                ?: return false to "CaptureCfgBuilder.build() not found"

            preCacheMixingRuleHandles(builderClass)

            module.hook(buildMethod).intercept { chain ->
                if (PolicyCache.audioPkgs.isEmpty()) {
                    return@intercept chain.proceed()
                }
                try {
                    val builder = chain.thisObject as? AudioPlaybackCaptureConfiguration.Builder
                    if (builder != null) {
                        val addedComm = enhanceBuilderForAllowlist(builder)
                        DualTrackLogger.logHit(
                            scope = PolicyConstants.SCOPE_SYSTEMUI,
                            tag = TAG,
                            packageName = PolicyConstants.SCOPE_SYSTEMUI,
                            action = "AudioPlaybackCaptureConfiguration.build() enriched (commCompat=$addedComm)",
                        )
                    }
                } catch (_: Throwable) {
                    // Silent fallback: preserve native screen recorder configuration untouched
                }
                chain.proceed()
            }

            true to "AudioCaptureCfg=1"
        } catch (t: Throwable) {
            DualTrackLogger.logError(PolicyConstants.SCOPE_SYSTEMUI, TAG, "install", t)
            false to "AudioCaptureCfg:${t.javaClass.simpleName}"
        }
    }

    private fun preCacheMixingRuleHandles(builderClass: Class<*>) {
        try {
            val mixingField = HookReflect.findFieldOrNull(builderClass, "mAudioMixingRuleBuilder")
                ?: builderClass.declaredFields.firstOrNull { field ->
                    field.type.name.contains("AudioMixingRule\$Builder")
                }?.apply { isAccessible = true }
            cachedMixingRuleBuilderField = mixingField

            val mixingBuilderClass = mixingField?.type
            if (mixingBuilderClass != null) {
                cachedAddRuleMethod = HookReflect.findMethodExactOrNull(
                    mixingBuilderClass,
                    "addRule",
                    AudioAttributes::class.java,
                    Int::class.javaPrimitiveType!!,
                )
            }
        } catch (_: Throwable) {
            // Optional compatibility path; silently ignored if unavailable
        }
    }

    /**
     * Enriches a native AudioPlaybackCaptureConfiguration.Builder with USAGE_MEDIA, USAGE_GAME,
     * and USAGE_UNKNOWN (each isolated so exclusive-mode native configs are never broken), and
     * attempts optional USAGE_VOICE_COMMUNICATION rule compatibility via pre-cached handles.
     *
     * @return true if communication-usage compatibility rule was accepted by the mixing rule builder.
     */
    internal fun enhanceBuilderForAllowlist(
        builder: AudioPlaybackCaptureConfiguration.Builder,
    ): Boolean {
        safeAddMatchingUsage(builder, AudioAttributes.USAGE_MEDIA)
        safeAddMatchingUsage(builder, AudioAttributes.USAGE_GAME)
        safeAddMatchingUsage(builder, AudioAttributes.USAGE_UNKNOWN)
        return tryAddCommunicationUsageCompat(builder)
    }

    private fun safeAddMatchingUsage(
        builder: AudioPlaybackCaptureConfiguration.Builder,
        usage: Int,
    ) {
        try {
            builder.addMatchingUsage(usage)
        } catch (_: Throwable) {
            // Silently ignore (e.g., if builder was configured with excludeUsage)
        }
    }

    private fun tryAddCommunicationUsageCompat(
        builder: AudioPlaybackCaptureConfiguration.Builder,
    ): Boolean {
        val field = cachedMixingRuleBuilderField ?: return false
        val addRule = cachedAddRuleMethod ?: return false
        return try {
            val mixingRuleBuilder = field.get(builder) ?: return false
            addRule.invoke(mixingRuleBuilder, commAudioAttributes, RULE_MATCH_ATTRIBUTE_USAGE)
            true
        } catch (_: Throwable) {
            // Framework may reject USAGE_VOICE_COMMUNICATION; keep native config intact
            false
        }
    }
}
