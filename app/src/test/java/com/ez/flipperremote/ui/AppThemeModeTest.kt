package com.ez.flipperremote.ui

import androidx.compose.ui.graphics.Color
import com.ez.flipperremote.ui.theme.AppThemeMode
import com.ez.flipperremote.ui.theme.LightColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class AppThemeModeTest {
    private fun relativeLuminance(color: Color): Double {
        fun linear(c: Float): Double =
            if (c <= 0.03928f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        return 0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    @Test
    fun resolveDarkThemeHonorsOverrideAndSystemFallback() {
        assertFalse(AppThemeMode.SYSTEM.resolveDarkTheme(systemDarkTheme = false))
        assertTrue(AppThemeMode.SYSTEM.resolveDarkTheme(systemDarkTheme = true))

        assertFalse(AppThemeMode.LIGHT.resolveDarkTheme(systemDarkTheme = false))
        assertFalse(AppThemeMode.LIGHT.resolveDarkTheme(systemDarkTheme = true))

        assertTrue(AppThemeMode.DARK.resolveDarkTheme(systemDarkTheme = false))
        assertTrue(AppThemeMode.DARK.resolveDarkTheme(systemDarkTheme = true))
    }

    @Test
    fun fromStoredParsesValidValuesAndDefaultsToSystem() {
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStored(null))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStored(""))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStored("SYSTEM"))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStored("unknown"))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromStored("LIGHT"))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromStored(" light "))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromStored("DARK"))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromStored("dark"))
    }

    @Test
    fun entriesOrderAndLabelsMatchSettingsSegmentedControl() {
        assertEquals(
            listOf("System", "Light", "Dark"),
            AppThemeMode.entries.map { it.label },
        )
    }

    @Test
    fun lightSecondaryStatusColorMeetsWcagAaContrastOnLightSurfaces() {
        val secondary = LightColors.secondary
        val surfaces = mapOf(
            "surfaceContainerLow" to LightColors.surfaceContainerLow,
            "surfaceContainer" to LightColors.surfaceContainer,
            "surfaceContainerHigh" to LightColors.surfaceContainerHigh,
            "onSecondary" to LightColors.onSecondary,
        )
        for ((name, surface) in surfaces) {
            val ratio = contrastRatio(secondary, surface)
            assertTrue("Expected LightColors.secondary vs $name contrast >= 4.5:1, got $ratio", ratio >= 4.5)
        }
    }
}
