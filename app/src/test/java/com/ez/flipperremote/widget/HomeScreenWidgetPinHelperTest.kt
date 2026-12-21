package com.ez.flipperremote.widget

import android.app.AppOpsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeScreenWidgetPinHelperTest {

    @Test
    fun mapsMiuiAppOpModesAccurately() {
        assertEquals(
            MiuiShortcutPermissionState.ALLOWED,
            HomeScreenWidgetPinHelper.mapMiuiAppOpMode(AppOpsManager.MODE_ALLOWED),
        )
        assertEquals(
            MiuiShortcutPermissionState.DENIED,
            HomeScreenWidgetPinHelper.mapMiuiAppOpMode(AppOpsManager.MODE_IGNORED),
        )
        assertEquals(
            MiuiShortcutPermissionState.DENIED,
            HomeScreenWidgetPinHelper.mapMiuiAppOpMode(AppOpsManager.MODE_ERRORED),
        )
        assertEquals(
            MiuiShortcutPermissionState.ASK,
            HomeScreenWidgetPinHelper.mapMiuiAppOpMode(HomeScreenWidgetPinHelper.MIUI_MODE_ASK),
        )
        assertEquals(
            MiuiShortcutPermissionState.UNKNOWN,
            HomeScreenWidgetPinHelper.mapMiuiAppOpMode(99),
        )
    }

    @Test
    fun classifiesActiveLaunchersAcrossOemsAndThirdPartyLaunchers() {
        assertEquals(
            HomeLauncherFamily.HYPEROS_MIUI,
            HomeScreenWidgetPinHelper.classifyLauncherFamily(
                manufacturer = "Xiaomi",
                brand = "Xiaomi",
                homePackage = "com.miui.home",
                pinHandlerPackage = "com.miui.home",
                hasMiuiPermEditor = true,
            ),
        )
        // Third-party launcher running on a Xiaomi ROM must NOT be gated by MIUIOP(10017).
        assertEquals(
            HomeLauncherFamily.STANDARD,
            HomeScreenWidgetPinHelper.classifyLauncherFamily(
                manufacturer = "Xiaomi",
                brand = "Xiaomi",
                homePackage = "com.teslacoilsw.launcher",
                pinHandlerPackage = "com.teslacoilsw.launcher",
                hasMiuiPermEditor = true,
            ),
        )
        assertEquals(
            HomeLauncherFamily.STANDARD,
            HomeScreenWidgetPinHelper.classifyLauncherFamily(
                manufacturer = "Xiaomi",
                brand = "POCO",
                homePackage = "bitpit.launcher",
                pinHandlerPackage = null,
                hasMiuiPermEditor = true,
            ),
        )
        assertEquals(
            HomeLauncherFamily.STANDARD,
            HomeScreenWidgetPinHelper.classifyLauncherFamily(
                manufacturer = "samsung",
                brand = "samsung",
                homePackage = "com.sec.android.app.launcher",
                pinHandlerPackage = "com.sec.android.app.launcher",
                hasMiuiPermEditor = false,
            ),
        )
        assertEquals(
            HomeLauncherFamily.STANDARD,
            HomeScreenWidgetPinHelper.classifyLauncherFamily(
                manufacturer = "Google",
                brand = "google",
                homePackage = "com.google.android.apps.nexuslauncher",
                pinHandlerPackage = "com.google.android.apps.nexuslauncher",
                hasMiuiPermEditor = false,
            ),
        )
        assertEquals(
            HomeLauncherFamily.RESTRICTED_OEM,
            HomeScreenWidgetPinHelper.classifyLauncherFamily(
                manufacturer = "OnePlus",
                brand = "OnePlus",
                homePackage = "com.android.launcher",
                pinHandlerPackage = "com.android.launcher",
                hasMiuiPermEditor = false,
            ),
        )
        assertEquals(
            HomeLauncherFamily.RESTRICTED_OEM,
            HomeScreenWidgetPinHelper.classifyLauncherFamily(
                manufacturer = "vivo",
                brand = "vivo",
                homePackage = "com.bbk.launcher2",
                pinHandlerPackage = "com.bbk.launcher2",
                hasMiuiPermEditor = false,
            ),
        )
        assertEquals(
            HomeLauncherFamily.RESTRICTED_OEM,
            HomeScreenWidgetPinHelper.classifyLauncherFamily(
                manufacturer = "HONOR",
                brand = "HONOR",
                homePackage = "com.hihonor.android.launcher",
                pinHandlerPackage = "com.hihonor.android.launcher",
                hasMiuiPermEditor = false,
            ),
        )
    }

    @Test
    fun resolvesPostLaunchOutcomesUsingFocusAndLauncherFamily() {
        assertEquals(
            WidgetPinOutcome.CONFIRMED,
            HomeScreenWidgetPinHelper.resolvePostLaunchOutcome(
                confirmed = true,
                launcherFamily = HomeLauncherFamily.HYPEROS_MIUI,
                permissionAfter = MiuiShortcutPermissionState.DENIED,
                appStillFocusedNow = true,
                maxFocusLossMs = 0L,
            ),
        )
        assertEquals(
            WidgetPinOutcome.PERMISSION_REQUIRED,
            HomeScreenWidgetPinHelper.resolvePostLaunchOutcome(
                confirmed = false,
                launcherFamily = HomeLauncherFamily.HYPEROS_MIUI,
                permissionAfter = MiuiShortcutPermissionState.DENIED,
                appStillFocusedNow = true,
                maxFocusLossMs = 60L,
            ),
        )
        // Restricted OEM silently dropped pin without showing any confirmation sheet.
        assertEquals(
            WidgetPinOutcome.PERMISSION_REQUIRED,
            HomeScreenWidgetPinHelper.resolvePostLaunchOutcome(
                confirmed = false,
                launcherFamily = HomeLauncherFamily.RESTRICTED_OEM,
                permissionAfter = MiuiShortcutPermissionState.UNKNOWN,
                appStillFocusedNow = true,
                maxFocusLossMs = 40L,
            ),
        )
        // Standard launcher (Pixel / Samsung / Nova) still showing its confirmation dialog.
        assertEquals(
            WidgetPinOutcome.LAUNCHED,
            HomeScreenWidgetPinHelper.resolvePostLaunchOutcome(
                confirmed = false,
                launcherFamily = HomeLauncherFamily.STANDARD,
                permissionAfter = MiuiShortcutPermissionState.UNKNOWN,
                appStillFocusedNow = false,
                maxFocusLossMs = 900L,
            ),
        )
        // Standard launcher dialog was visible long enough for the user to cancel it.
        assertEquals(
            WidgetPinOutcome.LAUNCHED,
            HomeScreenWidgetPinHelper.resolvePostLaunchOutcome(
                confirmed = false,
                launcherFamily = HomeLauncherFamily.STANDARD,
                permissionAfter = MiuiShortcutPermissionState.UNKNOWN,
                appStillFocusedNow = true,
                maxFocusLossMs = HomeScreenWidgetPinHelper.MIN_VISIBLE_DIALOG_FOCUS_LOSS_MS,
            ),
        )
        // Standard launcher silently ignored requestPinAppWidget -> trigger shortcut fallback.
        assertEquals(
            WidgetPinOutcome.UNSUPPORTED,
            HomeScreenWidgetPinHelper.resolvePostLaunchOutcome(
                confirmed = false,
                launcherFamily = HomeLauncherFamily.STANDARD,
                permissionAfter = MiuiShortcutPermissionState.UNKNOWN,
                appStillFocusedNow = true,
                maxFocusLossMs = 0L,
            ),
        )
    }

    @Test
    fun genericPinRequestCodesStayWithinDedicatedRange() {
        val codeA = HomeScreenWidgetPinHelper.genericPinCallbackRequestCode("token-a")
        val codeB = HomeScreenWidgetPinHelper.genericPinCallbackRequestCode("token-b")
        assertTrue(codeA >= HomeScreenWidgetPinHelper.REQUEST_CODE_GENERIC_PIN_BASE)
        assertTrue(codeB >= HomeScreenWidgetPinHelper.REQUEST_CODE_GENERIC_PIN_BASE)
        assertTrue(codeA != codeB)
    }
}
