package com.ez.flipperremote

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.ez.flipperremote.ir.IrSignal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class HapticCue {
    /** Light detent for IR hold repeats and AC temperature steps. */
    TICK,

    /** Crisp click for standard IR/AC key transmissions. */
    KEY_TAP,

    /** Slightly fuller click for primary hardware executions (Power, NFC broadcast/stop, Flipper handoff). */
    PRIMARY_KEY,
    ;

    companion object {
        fun forSignal(signal: IrSignal?): HapticCue {
            val raw = signal?.name?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (raw.isEmpty()) return KEY_TAP
            val normalized = raw.replace('-', '_').replace(' ', '_')
            val isPower = normalized == "power" ||
                normalized == "pwr" ||
                normalized == "on" ||
                normalized == "off" ||
                normalized.startsWith("power_") ||
                normalized.endsWith("_power") ||
                normalized == "poweroff" ||
                normalized == "poweron"
            return if (isPower) PRIMARY_KEY else KEY_TAP
        }
    }
}

enum class VibrationStyle(
    val key: String,
    val label: String,
    val presetDurationMs: Int = 0,
    val presetAmplitude: Int = 0,
) {
    OFF("off", "Off"),
    LIGHT("light", "Light", presetDurationMs = 10, presetAmplitude = 70),
    MEDIUM("medium", "Medium", presetDurationMs = 18, presetAmplitude = 145),
    STRONG("strong", "Strong", presetDurationMs = 30, presetAmplitude = 230),
    CUSTOM("custom", "Custom"),
    ;

    companion object {
        fun fromStored(key: String?): VibrationStyle = when (key) {
            "off" -> OFF
            "light", "tick" -> LIGHT
            "medium", "click" -> MEDIUM
            "strong", "heavy" -> STRONG
            "custom" -> CUSTOM
            else -> LIGHT
        }

        fun availableEntries(): List<VibrationStyle> = entries

        fun activeEntries(): List<VibrationStyle> = listOf(LIGHT, MEDIUM, STRONG, CUSTOM)

        fun resolveRestoredStyle(storedKey: String?): VibrationStyle =
            when (val parsed = fromStored(storedKey)) {
                OFF -> LIGHT
                else -> parsed
            }
    }
}

data class VibrationConfig(
    val style: VibrationStyle = VibrationStyle.LIGHT,
    val durationMs: Int = DEFAULT_CUSTOM_DURATION_MS,
    val amplitude: Int = DEFAULT_CUSTOM_AMPLITUDE,
) {
    val isEnabled: Boolean
        get() = style != VibrationStyle.OFF

    fun baseDurationMs(): Int = when (style) {
        VibrationStyle.OFF -> 0
        VibrationStyle.CUSTOM -> clampDuration(durationMs)
        VibrationStyle.LIGHT, VibrationStyle.MEDIUM, VibrationStyle.STRONG -> style.presetDurationMs
    }

    fun baseAmplitude(): Int = when (style) {
        VibrationStyle.OFF -> 0
        VibrationStyle.CUSTOM -> clampAmplitude(amplitude)
        VibrationStyle.LIGHT, VibrationStyle.MEDIUM, VibrationStyle.STRONG -> style.presetAmplitude
    }

    fun summaryLabel(): String = when (style) {
        VibrationStyle.OFF -> "Off"
        VibrationStyle.LIGHT -> "Light · ${style.presetDurationMs} ms"
        VibrationStyle.MEDIUM -> "Medium · ${style.presetDurationMs} ms"
        VibrationStyle.STRONG -> "Strong · ${style.presetDurationMs} ms"
        VibrationStyle.CUSTOM -> "${durationMs} ms · $amplitude"
    }

    companion object {
        const val MIN_DURATION_MS = 5
        const val SLIDER_MAX_DURATION_MS = 100
        const val MAX_DURATION_MS = 500
        const val DEFAULT_CUSTOM_DURATION_MS = 14

        const val MIN_AMPLITUDE = 1
        const val MAX_AMPLITUDE = 255
        const val DEFAULT_CUSTOM_AMPLITUDE = 110

        fun clampDuration(ms: Int): Int = ms.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
        fun clampAmplitude(value: Int): Int = value.coerceIn(MIN_AMPLITUDE, MAX_AMPLITUDE)
    }
}

/**
 * Single owner for all app, remote, and widget tactile execution feedback.
 * Uses explicit duration and amplitude pulses (rather than OEM-dependent prebaked effects)
 * so Light / Medium / Strong stay strictly ordered across different phone motors,
 * and routes with Android 13+ USAGE_ALARM attributes so in-app vibration works even when
 * global system touch haptics are disabled.
 */
class HapticFeedbackController(context: Context) {
    private val appContext = context.applicationContext
    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val vibrator: Vibrator? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private val _config = MutableStateFlow(loadInitialConfig())
    val config: StateFlow<VibrationConfig> = _config.asStateFlow()

    val isEnabled: Boolean
        get() = _config.value.isEnabled

    private fun loadInitialConfig(): VibrationConfig {
        val storedKey = prefs.getString(KEY_VIBRATION_STYLE, null)
        val style = if (storedKey != null) {
            VibrationStyle.fromStored(storedKey)
        } else if (prefs.contains(KEY_HAPTICS_ENABLED) && !prefs.getBoolean(KEY_HAPTICS_ENABLED, true)) {
            VibrationStyle.OFF
        } else {
            VibrationStyle.LIGHT
        }
        val durationMs = VibrationConfig.clampDuration(
            prefs.getInt(KEY_VIBRATION_DURATION_MS, VibrationConfig.DEFAULT_CUSTOM_DURATION_MS),
        )
        val amplitude = VibrationConfig.clampAmplitude(
            prefs.getInt(KEY_VIBRATION_AMPLITUDE, VibrationConfig.DEFAULT_CUSTOM_AMPLITUDE),
        )
        return VibrationConfig(style = style, durationMs = durationMs, amplitude = amplitude)
    }

    fun setStyle(style: VibrationStyle, preview: Boolean = true) {
        val prev = _config.value.style
        val next = _config.value.copy(style = style)
        _config.value = next
        val editor = prefs.edit()
            .putString(KEY_VIBRATION_STYLE, style.key)
            .putBoolean(KEY_HAPTICS_ENABLED, style != VibrationStyle.OFF)
        if (style != VibrationStyle.OFF) {
            editor.putString(KEY_VIBRATION_LAST_ACTIVE_STYLE, style.key)
        } else if (prev != VibrationStyle.OFF) {
            editor.putString(KEY_VIBRATION_LAST_ACTIVE_STYLE, prev.key)
        }
        editor.apply()
        if (preview && style != VibrationStyle.OFF) {
            perform(HapticCue.KEY_TAP)
        }
    }

    fun setEnabled(enabled: Boolean, preview: Boolean = true) {
        val current = _config.value.style
        if (!enabled) {
            if (current != VibrationStyle.OFF) {
                setStyle(VibrationStyle.OFF, preview = false)
            }
            return
        }
        if (current == VibrationStyle.OFF) {
            val restored = VibrationStyle.resolveRestoredStyle(
                prefs.getString(KEY_VIBRATION_LAST_ACTIVE_STYLE, null),
            )
            setStyle(restored, preview = preview)
        }
    }

    fun setCustomDurationMs(durationMs: Int, preview: Boolean = false) {
        val clamped = VibrationConfig.clampDuration(durationMs)
        val next = _config.value.copy(style = VibrationStyle.CUSTOM, durationMs = clamped)
        _config.value = next
        prefs.edit()
            .putString(KEY_VIBRATION_STYLE, VibrationStyle.CUSTOM.key)
            .putString(KEY_VIBRATION_LAST_ACTIVE_STYLE, VibrationStyle.CUSTOM.key)
            .putBoolean(KEY_HAPTICS_ENABLED, true)
            .putInt(KEY_VIBRATION_DURATION_MS, clamped)
            .apply()
        if (preview) perform(HapticCue.KEY_TAP)
    }

    fun setCustomAmplitude(amplitude: Int, preview: Boolean = false) {
        val clamped = VibrationConfig.clampAmplitude(amplitude)
        val next = _config.value.copy(style = VibrationStyle.CUSTOM, amplitude = clamped)
        _config.value = next
        prefs.edit()
            .putString(KEY_VIBRATION_STYLE, VibrationStyle.CUSTOM.key)
            .putString(KEY_VIBRATION_LAST_ACTIVE_STYLE, VibrationStyle.CUSTOM.key)
            .putBoolean(KEY_HAPTICS_ENABLED, true)
            .putInt(KEY_VIBRATION_AMPLITUDE, clamped)
            .apply()
        if (preview) perform(HapticCue.KEY_TAP)
    }

    fun testCurrent() {
        perform(HapticCue.KEY_TAP)
    }

    fun perform(cue: HapticCue, requested: Boolean = true) {
        val cfg = _config.value
        if (!shouldVibrate(cfg.isEnabled, requested)) return
        val vib = vibrator ?: return
        runCatching {
            if (!vib.hasVibrator()) return
            val (durationMs, amplitude) = computeEffectiveParams(cfg, cue)
            val effectiveAmplitude = if (vib.hasAmplitudeControl()) amplitude else VibrationEffect.DEFAULT_AMPLITUDE
            val effect = VibrationEffect.createOneShot(durationMs, effectiveAmplitude)
            vibrateWithAttributes(vib, effect)
        }
    }

    private fun vibrateWithAttributes(vib: Vibrator, effect: VibrationEffect) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Use USAGE_ALARM so app-controlled execution feedback still fires when the
            // user disables global system touch haptics (which zeroes USAGE_TOUCH/UNKNOWN).
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            runCatching { vib.vibrate(effect, attrs) }
                .onFailure { vib.vibrate(effect) }
        } else {
            @Suppress("DEPRECATION")
            vib.vibrate(effect)
        }
    }

    companion object {
        const val PREFS_NAME = "flipper_remote_ui_prefs"
        const val KEY_HAPTICS_ENABLED = "haptics_enabled"
        const val KEY_VIBRATION_STYLE = "vibration_style"
        const val KEY_VIBRATION_LAST_ACTIVE_STYLE = "vibration_last_active_style"
        const val KEY_VIBRATION_DURATION_MS = "vibration_duration_ms"
        const val KEY_VIBRATION_AMPLITUDE = "vibration_amplitude"

        fun shouldVibrate(settingEnabled: Boolean, cueRequested: Boolean): Boolean =
            settingEnabled && cueRequested

        fun computeEffectiveParams(config: VibrationConfig, cue: HapticCue): Pair<Long, Int> =
            computeScaledParams(config.baseDurationMs(), config.baseAmplitude(), cue)

        fun computeScaledParams(baseDurationMs: Int, baseAmplitude: Int, cue: HapticCue): Pair<Long, Int> {
            val clampedMs = VibrationConfig.clampDuration(baseDurationMs)
            val clampedAmp = VibrationConfig.clampAmplitude(baseAmplitude)
            return when (cue) {
                HapticCue.TICK -> {
                    val ms = (clampedMs * 0.7f).toInt().coerceAtLeast(VibrationConfig.MIN_DURATION_MS).toLong()
                    val amp = (clampedAmp * 0.7f).toInt().coerceAtLeast(VibrationConfig.MIN_AMPLITUDE)
                    ms to amp
                }
                HapticCue.KEY_TAP -> clampedMs.toLong() to clampedAmp
                HapticCue.PRIMARY_KEY -> {
                    val ms = (clampedMs * 1.2f).toInt().coerceAtMost(VibrationConfig.MAX_DURATION_MS).toLong()
                    val amp = (clampedAmp * 1.15f).toInt().coerceAtMost(VibrationConfig.MAX_AMPLITUDE)
                    ms to amp
                }
            }
        }
    }
}
