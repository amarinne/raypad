package com.ez.flipperremote.widget

import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.model.DeviceCategory
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePadWidgetLogicTest {
    private fun sig(name: String) = IrSignal.Parsed(name, "NEC", "00 00 00 00", "01 00 00 00")

    @Test
    fun fanDefaultsPutPowerAndSpeedFirst() {
        val signals = listOf("Power", "Mode", "Timer", "Speed", "Cool", "Swing", "Ion").map(::sig)
        val picked = RemotePadWidgetLogic.defaultButtonsForIr(signals, DeviceCategory.FAN, maxCount = 6)
        assertEquals(listOf("Power", "Speed", "Swing", "Mode", "Cool", "Timer"), picked)
    }

    @Test
    fun tvDefaultsPrioritizePowerMuteVolumeAndChannel() {
        val signals = listOf("Menu", "Info", "POWER", "VOL+", "VOL-", "CH+", "CH-", "MUTE", "Source").map(::sig)
        val picked = RemotePadWidgetLogic.defaultButtonsForIr(signals, DeviceCategory.TV, maxCount = 6)
        assertEquals(listOf("POWER", "MUTE", "VOL+", "VOL-", "CH+", "CH-"), picked)
    }

    @Test
    fun resolvesAdaptiveButtonGridsForWidgetSizes() {
        assertEquals(RemotePadGrid(2, 1), RemotePadWidgetLogic.resolveGrid(120, 56, 6))
        assertEquals(RemotePadGrid(4, 1), RemotePadWidgetLogic.resolveGrid(250, 56, 6))
        assertEquals(RemotePadGrid(2, 2), RemotePadWidgetLogic.resolveGrid(150, 90, 6))
        assertEquals(RemotePadGrid(3, 2), RemotePadWidgetLogic.resolveGrid(200, 95, 6))
        assertEquals(RemotePadGrid(4, 2), RemotePadWidgetLogic.resolveGrid(260, 120, 8))
    }

    @Test
    fun acWidgetActionsStepHalfDegreeAndRespectCapabilities() {
        val base = AcState(power = true, mode = AcMode.COOL, tempC = 24, tempHalf = false)
        val warmer = AcWidgetAction.TEMP_UP.apply(base, AcProtocolFamily.DAIKIN)
        assertEquals(24, warmer.tempC)
        assertTrue(warmer.tempHalf)

        val toggledOff = AcWidgetAction.POWER.apply(warmer, AcProtocolFamily.DAIKIN)
        assertFalse(toggledOff.power)

        val daikinDefaults = RemotePadWidgetLogic.defaultAcActions(AcProtocolFamily.DAIKIN, 6)
        assertEquals(
            listOf("AC:POWER", "AC:TEMP_DOWN", "AC:TEMP_UP", "AC:MODE", "AC:FAN", "AC:SWING_V"),
            daikinDefaults,
        )
        assertFalse(AcWidgetAction.SWING_V.isSupported(AcProtocolFamily.SAMSUNG))
    }

    @Test
    fun pendingPinResolvesOnlyForFreshNewWidgetId() {
        val pendingItem = PendingPinWidgetRequest(
            token = "tok-1",
            itemId = "infrared/TCL_TV.ir",
            existingWidgetIds = listOf(10, 12),
            createdAtMs = 1_000L,
        )
        val resolved = RemotePadWidgetLogic.resolvePendingPinForNewWidget(
            pending = pendingItem,
            widgetId = 15,
            nowMs = 5_000L,
        )
        assertEquals(RemotePadWidgetConfig(itemId = "infrared/TCL_TV.ir", buttons = emptyList(), fobKey = null), resolved)

        assertNull(
            RemotePadWidgetLogic.resolvePendingPinForNewWidget(
                pending = pendingItem,
                widgetId = 10,
                nowMs = 5_000L,
            ),
        )
        assertNull(
            RemotePadWidgetLogic.resolvePendingPinForNewWidget(
                pending = pendingItem,
                widgetId = 15,
                nowMs = 1_000L + RemotePadWidgetLogic.PENDING_PIN_TTL_MS + 1L,
            ),
        )
        assertNull(
            RemotePadWidgetLogic.resolvePendingPinForNewWidget(
                pending = pendingItem,
                widgetId = 15,
                nowMs = 500L,
            ),
        )

        val pendingFob = PendingPinWidgetRequest(
            token = "tok-2",
            itemId = "",
            fobKey = "subghz:garage",
            existingWidgetIds = listOf(10),
            createdAtMs = 2_000L,
        )
        val resolvedFob = RemotePadWidgetLogic.resolvePendingPinForNewWidget(
            pending = pendingFob,
            widgetId = 16,
            nowMs = 3_000L,
        )
        assertEquals(RemotePadWidgetConfig(itemId = "", buttons = emptyList(), fobKey = "subghz:garage"), resolvedFob)
        assertTrue(resolvedFob!!.isFob)
    }

    @Test
    fun remotePadConfigJsonRemainsBackwardCompatible() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacy = json.decodeFromString(
            RemotePadWidgetConfig.serializer(),
            """{"itemId":"infrared/TCL.ir","buttons":["Power","Mute"]}""",
        )
        assertEquals("infrared/TCL.ir", legacy.itemId)
        assertEquals(listOf("Power", "Mute"), legacy.buttons)
        assertFalse(legacy.isFob)

        val fobCfg = RemotePadWidgetConfig(itemId = "", buttons = listOf("SUB:subghz/a.sub"), fobKey = "garage")
        val decoded = json.decodeFromString(
            RemotePadWidgetConfig.serializer(),
            json.encodeToString(RemotePadWidgetConfig.serializer(), fobCfg),
        )
        assertEquals(fobCfg, decoded)
        assertTrue(decoded.isFob)
    }

    @Test
    fun resolveAcActionsFiltersUnsupportedAndInvalidIdsBeforeDefaultsFallback() {
        // Samsung does not support SWING_V; invalid + unsupported configured list must fall back to defaults.
        val fallback = RemotePadWidgetLogic.resolveAcActions(
            configured = listOf("AC:BOGUS", AcWidgetAction.SWING_V.id),
            family = AcProtocolFamily.SAMSUNG,
            maxCount = 4,
        )
        assertEquals(
            listOf(AcWidgetAction.POWER, AcWidgetAction.TEMP_DOWN, AcWidgetAction.TEMP_UP, AcWidgetAction.MODE),
            fallback,
        )

        // Valid subset preserves order, drops unsupported/invalid/duplicates.
        val filtered = RemotePadWidgetLogic.resolveAcActions(
            configured = listOf(AcWidgetAction.MODE.id, "AC:INVALID", AcWidgetAction.SWING_V.id, AcWidgetAction.POWER.id, AcWidgetAction.MODE.id),
            family = AcProtocolFamily.SAMSUNG,
            maxCount = 6,
        )
        assertEquals(listOf(AcWidgetAction.MODE, AcWidgetAction.POWER), filtered)
    }

    @Test
    fun autoCompletesConfigOnlyForFreshProgrammaticPin() {
        // Explicit gear-button reconfigure always opens picker UI.
        assertFalse(
            RemotePadWidgetLogic.shouldAutoCompletePinnedWidgetConfig(
                explicitReconfigure = true,
                hasResolvedPendingPin = true,
                hasSavedConfig = true,
                wasRecentlyAutoPinned = true,
            ),
        )
        // Launcher opens configure before ACTION_WIDGET_PINNED finishes.
        assertTrue(
            RemotePadWidgetLogic.shouldAutoCompletePinnedWidgetConfig(
                explicitReconfigure = false,
                hasResolvedPendingPin = true,
                hasSavedConfig = false,
                wasRecentlyAutoPinned = false,
            ),
        )
        // Launcher opens configure right after ACTION_WIDGET_PINNED already saved config.
        assertTrue(
            RemotePadWidgetLogic.shouldAutoCompletePinnedWidgetConfig(
                explicitReconfigure = false,
                hasResolvedPendingPin = false,
                hasSavedConfig = true,
                wasRecentlyAutoPinned = true,
            ),
        )
        // Manual widget picker add or later launcher "Widget settings" opens picker UI.
        assertFalse(
            RemotePadWidgetLogic.shouldAutoCompletePinnedWidgetConfig(
                explicitReconfigure = false,
                hasResolvedPendingPin = false,
                hasSavedConfig = false,
                wasRecentlyAutoPinned = false,
            ),
        )
        assertFalse(
            RemotePadWidgetLogic.shouldAutoCompletePinnedWidgetConfig(
                explicitReconfigure = false,
                hasResolvedPendingPin = false,
                hasSavedConfig = true,
                wasRecentlyAutoPinned = false,
            ),
        )
    }
}
