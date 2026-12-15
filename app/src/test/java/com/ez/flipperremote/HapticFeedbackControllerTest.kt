package com.ez.flipperremote

import com.ez.flipperremote.ir.IrSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HapticFeedbackControllerTest {

    private fun parsed(name: String) = IrSignal.Parsed(
        name = name,
        protocol = "NEC",
        address = "00 00 00 00",
        command = "01 00 00 00",
    )

    @Test
    fun powerSignalsMapToPrimaryKeyAndRegularKeysMapToKeyTap() {
        val primaryNames = listOf("Power", "PWR", "power_off", "Power-On", "PowerOff", "OFF", "On", "Main_Power")
        primaryNames.forEach { name ->
            assertEquals("Expected PRIMARY_KEY for $name", HapticCue.PRIMARY_KEY, HapticCue.forSignal(parsed(name)))
        }

        val tapNames = listOf("Vol_up", "Ch_dn", "Mute", "Speed", "Swing", "Ok", "Menu", "Timer")
        tapNames.forEach { name ->
            assertEquals("Expected KEY_TAP for $name", HapticCue.KEY_TAP, HapticCue.forSignal(parsed(name)))
        }
        assertEquals(HapticCue.KEY_TAP, HapticCue.forSignal(null))
    }

    @Test
    fun shouldVibrateRequiresBothSettingEnabledAndCueRequested() {
        assertTrue(HapticFeedbackController.shouldVibrate(settingEnabled = true, cueRequested = true))
        assertFalse(HapticFeedbackController.shouldVibrate(settingEnabled = false, cueRequested = true))
        assertFalse(HapticFeedbackController.shouldVibrate(settingEnabled = true, cueRequested = false))
        assertFalse(HapticFeedbackController.shouldVibrate(settingEnabled = false, cueRequested = false))
    }

    @Test
    fun vibrationStyleAvailabilityAndLegacyStoredParsing() {
        assertEquals(VibrationStyle.entries, VibrationStyle.availableEntries())
        assertEquals(
            listOf(VibrationStyle.LIGHT, VibrationStyle.MEDIUM, VibrationStyle.STRONG, VibrationStyle.CUSTOM),
            VibrationStyle.activeEntries(),
        )
        assertEquals(VibrationStyle.OFF, VibrationStyle.fromStored("off"))
        assertEquals(VibrationStyle.LIGHT, VibrationStyle.fromStored("light"))
        assertEquals(VibrationStyle.LIGHT, VibrationStyle.fromStored("tick"))
        assertEquals(VibrationStyle.MEDIUM, VibrationStyle.fromStored("medium"))
        assertEquals(VibrationStyle.MEDIUM, VibrationStyle.fromStored("click"))
        assertEquals(VibrationStyle.STRONG, VibrationStyle.fromStored("strong"))
        assertEquals(VibrationStyle.STRONG, VibrationStyle.fromStored("heavy"))
        assertEquals(VibrationStyle.CUSTOM, VibrationStyle.fromStored("custom"))
        assertEquals(VibrationStyle.LIGHT, VibrationStyle.fromStored("unknown"))
        assertEquals(VibrationStyle.LIGHT, VibrationStyle.fromStored(null))

        assertEquals(VibrationStyle.LIGHT, VibrationStyle.resolveRestoredStyle(null))
        assertEquals(VibrationStyle.LIGHT, VibrationStyle.resolveRestoredStyle("off"))
        assertEquals(VibrationStyle.MEDIUM, VibrationStyle.resolveRestoredStyle("medium"))
        assertEquals(VibrationStyle.STRONG, VibrationStyle.resolveRestoredStyle("strong"))
        assertEquals(VibrationStyle.CUSTOM, VibrationStyle.resolveRestoredStyle("custom"))
    }

    @Test
    fun vibrationConfigClampingAndSummary() {
        assertEquals(VibrationConfig.MIN_DURATION_MS, VibrationConfig.clampDuration(1))
        assertEquals(VibrationConfig.MAX_DURATION_MS, VibrationConfig.clampDuration(999))
        assertEquals(VibrationConfig.MIN_AMPLITUDE, VibrationConfig.clampAmplitude(0))
        assertEquals(VibrationConfig.MAX_AMPLITUDE, VibrationConfig.clampAmplitude(400))

        assertFalse(VibrationConfig(style = VibrationStyle.OFF).isEnabled)
        assertTrue(VibrationConfig(style = VibrationStyle.LIGHT).isEnabled)
        assertEquals("Off", VibrationConfig(style = VibrationStyle.OFF).summaryLabel())
        assertEquals("Light · 10 ms", VibrationConfig(style = VibrationStyle.LIGHT).summaryLabel())
        assertEquals("Medium · 18 ms", VibrationConfig(style = VibrationStyle.MEDIUM).summaryLabel())
        assertEquals("Strong · 30 ms", VibrationConfig(style = VibrationStyle.STRONG).summaryLabel())
        assertEquals("14 ms · 110", VibrationConfig(style = VibrationStyle.CUSTOM, durationMs = 14, amplitude = 110).summaryLabel())
    }

    @Test
    fun presetsAreStrictlyMonotonicAcrossEveryCue() {
        for (cue in HapticCue.entries) {
            val (lightMs, lightAmp) = HapticFeedbackController.computeEffectiveParams(VibrationConfig(VibrationStyle.LIGHT), cue)
            val (medMs, medAmp) = HapticFeedbackController.computeEffectiveParams(VibrationConfig(VibrationStyle.MEDIUM), cue)
            val (strongMs, strongAmp) = HapticFeedbackController.computeEffectiveParams(VibrationConfig(VibrationStyle.STRONG), cue)
            assertTrue("Duration must be strictly increasing for $cue", lightMs < medMs && medMs < strongMs)
            assertTrue("Amplitude must be strictly increasing for $cue", lightAmp < medAmp && medAmp < strongAmp)
        }
    }

    @Test
    fun customParamsScaleLightTicksDownAndPrimaryKeysSlightlyUp() {
        val (tickMs, tickAmp) = HapticFeedbackController.computeScaledParams(20, 100, HapticCue.TICK)
        val (tapMs, tapAmp) = HapticFeedbackController.computeScaledParams(20, 100, HapticCue.KEY_TAP)
        val (primaryMs, primaryAmp) = HapticFeedbackController.computeScaledParams(20, 100, HapticCue.PRIMARY_KEY)

        assertTrue(tickMs < tapMs && tapMs < primaryMs)
        assertTrue(tickAmp < tapAmp && tapAmp < primaryAmp)
    }
}
