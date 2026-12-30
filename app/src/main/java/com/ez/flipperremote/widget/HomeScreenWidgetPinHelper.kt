package com.ez.flipperremote.widget

import android.app.AppOpsManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import com.ez.flipperremote.MainActivity
import com.ez.flipperremote.monotonicDeadlineNs
import com.ez.flipperremote.remainingMonotonicMs
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.storage.ItemImageStore
import com.ez.flipperremote.ui.drawableRes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class HomeLauncherFamily {
    HYPEROS_MIUI,
    RESTRICTED_OEM,
    STANDARD,
}

enum class MiuiShortcutPermissionState {
    ALLOWED,
    DENIED,
    ASK,
    UNKNOWN,
}

enum class WidgetPinOutcome {
    CONFIRMED,
    LAUNCHED,
    PERMISSION_REQUIRED,
    UNSUPPORTED,
}

data class WidgetPinConfirmation(
    val token: String?,
    val widgetId: Int,
)

private data class PendingProviderPin(
    val token: String,
    val existingWidgetIds: Set<Int>,
    val expiresAtNs: Long,
)

object HomeScreenWidgetPinHelper {
    const val ACTION_WIDGET_PIN_CONFIRMED = "com.ez.flipperremote.ACTION_WIDGET_PIN_CONFIRMED"
    const val EXTRA_PIN_TOKEN = "extra_widget_pin_token"

    // Xiaomi HyperOS / MIUI AppOpsManager.OP_INSTALL_SHORTCUT ("Home screen shortcuts").
    internal const val MIUI_OP_INSTALL_SHORTCUT = 10017
    internal const val MIUI_MODE_ASK = 5
    internal const val ACTION_MIUI_APP_PERM_EDITOR = "miui.intent.action.APP_PERM_EDITOR"
    internal const val ACTION_CONFIRM_PIN_APPWIDGET = "android.content.pm.action.CONFIRM_PIN_APPWIDGET"
    internal const val EXTRA_MIUI_PKGNAME = "extra_pkgname"
    internal const val REQUEST_CODE_GENERIC_PIN_BASE = 0x2E0000
    internal const val MIN_VISIBLE_DIALOG_FOCUS_LOSS_MS = 300L

    private const val CONFIRM_TIMEOUT_MS = 1800L
    private const val CONFIRM_POLL_STEP_MS = 150L
    private const val PROVIDER_PIN_TTL_MS = 90_000L

    private val HYPEROS_LAUNCHER_PACKAGES = setOf(
        "com.miui.home",
        "com.mi.android.globallauncher",
    )
    private val RESTRICTED_OEM_LAUNCHER_PACKAGES = setOf(
        "com.oppo.launcher",
        "com.oneplus.launcher",
        "com.oplus.launcher",
        "com.bbk.launcher2",
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
    )
    private val COLOR_OS_BRANDS = setOf("oppo", "oneplus", "realme")
    private val RESTRICTED_OEM_BRANDS = setOf("oppo", "oneplus", "realme", "vivo", "iqoo", "huawei", "honor")
    private val HYPEROS_BRANDS = setOf("xiaomi", "redmi", "poco")

    private val pendingConfirmations = ConcurrentHashMap<String, CompletableDeferred<Int>>()
    private val pendingProviderPins = ConcurrentHashMap<ComponentName, PendingProviderPin>()
    private val _lateConfirmations = MutableSharedFlow<WidgetPinConfirmation>(extraBufferCapacity = 8)
    val lateConfirmations: SharedFlow<WidgetPinConfirmation> = _lateConfirmations.asSharedFlow()

    @Volatile
    private var appHasWindowFocus: Boolean = true

    @Volatile
    private var focusLostAtElapsedMs: Long = 0L

    @Volatile
    private var activeAttemptMaxFocusLossMs: Long = 0L

    fun onAppWindowFocusChanged(hasFocus: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!hasFocus) {
            if (appHasWindowFocus) {
                focusLostAtElapsedMs = now
            }
            appHasWindowFocus = false
        } else {
            if (!appHasWindowFocus && focusLostAtElapsedMs > 0L) {
                val duration = (now - focusLostAtElapsedMs).coerceAtLeast(0L)
                if (duration > activeAttemptMaxFocusLossMs) {
                    activeAttemptMaxFocusLossMs = duration
                }
            }
            focusLostAtElapsedMs = 0L
            appHasWindowFocus = true
        }
    }

    internal fun mapMiuiAppOpMode(mode: Int): MiuiShortcutPermissionState = when (mode) {
        AppOpsManager.MODE_ALLOWED -> MiuiShortcutPermissionState.ALLOWED
        AppOpsManager.MODE_IGNORED,
        AppOpsManager.MODE_ERRORED,
        -> MiuiShortcutPermissionState.DENIED
        MIUI_MODE_ASK -> MiuiShortcutPermissionState.ASK
        else -> MiuiShortcutPermissionState.UNKNOWN
    }

    internal fun classifyLauncherFamily(
        manufacturer: String,
        brand: String,
        homePackage: String?,
        pinHandlerPackage: String?,
        hasMiuiPermEditor: Boolean,
    ): HomeLauncherFamily {
        val mfg = manufacturer.trim().lowercase()
        val br = brand.trim().lowercase()
        val activePkg = pinHandlerPackage?.takeIf { it.isNotBlank() && it != "android" }
            ?: homePackage?.takeIf { it.isNotBlank() && it != "android" }

        if (activePkg != null) {
            return when {
                activePkg in HYPEROS_LAUNCHER_PACKAGES -> HomeLauncherFamily.HYPEROS_MIUI
                activePkg in RESTRICTED_OEM_LAUNCHER_PACKAGES -> HomeLauncherFamily.RESTRICTED_OEM
                activePkg == "com.android.launcher" && (mfg in COLOR_OS_BRANDS || br in COLOR_OS_BRANDS) ->
                    HomeLauncherFamily.RESTRICTED_OEM
                // A third-party launcher (Nova, Lawnchair, Niagara, Smart Launcher, etc.) or
                // standard OEM launcher (Pixel, Samsung One UI) is active, even on a Xiaomi ROM.
                else -> HomeLauncherFamily.STANDARD
            }
        }

        return when {
            hasMiuiPermEditor || mfg in HYPEROS_BRANDS || br in HYPEROS_BRANDS ->
                HomeLauncherFamily.HYPEROS_MIUI
            mfg in RESTRICTED_OEM_BRANDS || br in RESTRICTED_OEM_BRANDS ->
                HomeLauncherFamily.RESTRICTED_OEM
            else -> HomeLauncherFamily.STANDARD
        }
    }

    internal fun resolvePostLaunchOutcome(
        confirmed: Boolean,
        launcherFamily: HomeLauncherFamily,
        permissionAfter: MiuiShortcutPermissionState,
        appStillFocusedNow: Boolean,
        maxFocusLossMs: Long,
    ): WidgetPinOutcome {
        if (confirmed) return WidgetPinOutcome.CONFIRMED
        if (launcherFamily == HomeLauncherFamily.HYPEROS_MIUI &&
            permissionAfter == MiuiShortcutPermissionState.DENIED
        ) {
            return WidgetPinOutcome.PERMISSION_REQUIRED
        }
        // Launcher dialog is still on screen or stayed visible long enough for the user to cancel.
        if (!appStillFocusedNow || maxFocusLossMs >= MIN_VISIBLE_DIALOG_FOCUS_LOSS_MS) {
            return WidgetPinOutcome.LAUNCHED
        }
        // App never meaningfully lost focus and nothing was added -> launcher silently dropped it.
        return when (launcherFamily) {
            HomeLauncherFamily.HYPEROS_MIUI ->
                if (permissionAfter == MiuiShortcutPermissionState.ASK) {
                    WidgetPinOutcome.LAUNCHED
                } else {
                    WidgetPinOutcome.PERMISSION_REQUIRED
                }
            HomeLauncherFamily.RESTRICTED_OEM -> WidgetPinOutcome.PERMISSION_REQUIRED
            HomeLauncherFamily.STANDARD -> WidgetPinOutcome.UNSUPPORTED
        }
    }

    internal fun genericPinCallbackRequestCode(token: String): Int =
        REQUEST_CODE_GENERIC_PIN_BASE + (token.hashCode() and 0xFFFF)

    fun detectLauncherFamily(context: Context): HomeLauncherFamily {
        val pm = context.packageManager
        val permIntent = Intent(ACTION_MIUI_APP_PERM_EDITOR).putExtra(EXTRA_MIUI_PKGNAME, context.packageName)
        val hasPermEditor = runCatching {
            resolveActivityCompat(pm, permIntent) != null
        }.getOrDefault(false)
        val homePackage = runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            resolveActivityCompat(pm, homeIntent)?.activityInfo?.packageName
        }.getOrNull()
        val pinHandlerPackage = runCatching {
            val pinIntent = Intent(ACTION_CONFIRM_PIN_APPWIDGET)
            resolveActivityCompat(pm, pinIntent)?.activityInfo?.packageName
        }.getOrNull()
        return classifyLauncherFamily(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            homePackage = homePackage,
            pinHandlerPackage = pinHandlerPackage,
            hasMiuiPermEditor = hasPermEditor,
        )
    }

    fun checkMiuiShortcutPermission(context: Context): MiuiShortcutPermissionState {
        if (detectLauncherFamily(context) != HomeLauncherFamily.HYPEROS_MIUI) {
            return MiuiShortcutPermissionState.UNKNOWN
        }
        val appOps = context.applicationContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return MiuiShortcutPermissionState.UNKNOWN
        val mode = runCatching {
            val method = AppOpsManager::class.java.getMethod(
                "checkOpNoThrow",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            method.invoke(appOps, MIUI_OP_INSTALL_SHORTCUT, Process.myUid(), context.packageName) as? Int
        }.getOrNull() ?: return MiuiShortcutPermissionState.UNKNOWN
        return mapMiuiAppOpMode(mode)
    }

    fun buildShortcutPermissionIntent(context: Context): Intent {
        if (detectLauncherFamily(context) == HomeLauncherFamily.HYPEROS_MIUI) {
            val miuiIntent = Intent(ACTION_MIUI_APP_PERM_EDITOR).apply {
                putExtra(EXTRA_MIUI_PKGNAME, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val canOpenMiui = runCatching {
                resolveActivityCompat(context.packageManager, miuiIntent) != null
            }.getOrDefault(false)
            if (canOpenMiui) return miuiIntent
        }

        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun notifyPinConfirmed(token: String?, widgetId: Int) {
        val waiter = token?.let { pendingConfirmations.remove(it) }
        if (waiter != null) {
            waiter.complete(widgetId)
        } else if (!token.isNullOrBlank()) {
            _lateConfirmations.tryEmit(WidgetPinConfirmation(token = token, widgetId = widgetId))
        }
    }

    fun onProviderWidgetsUpdated(provider: ComponentName, appWidgetIds: IntArray) {
        val pending = pendingProviderPins[provider] ?: return
        if (remainingMonotonicMs(pending.expiresAtNs) <= 0L) {
            pendingProviderPins.remove(provider, pending)
            return
        }
        val newId = appWidgetIds.firstOrNull { it !in pending.existingWidgetIds } ?: return
        if (pendingProviderPins.remove(provider, pending)) {
            notifyPinConfirmed(pending.token, newId)
        }
    }

    suspend fun requestPinWidget(
        context: Context,
        provider: ComponentName,
        previewExtras: Bundle? = null,
        buildCallbackIntent: (token: String) -> Intent = { token ->
            Intent(context.applicationContext, WidgetActionReceiver::class.java).apply {
                action = ACTION_WIDGET_PIN_CONFIRMED
                putExtra(EXTRA_PIN_TOKEN, token)
            }
        },
        requestCodeForToken: (token: String) -> Int = ::genericPinCallbackRequestCode,
        onBeforeLaunch: ((token: String, existingWidgetIds: List<Int>) -> Unit)? = null,
        onCleanup: ((token: String) -> Unit)? = null,
        onTokenIssued: ((token: String) -> Unit)? = null,
    ): WidgetPinOutcome {
        val appCtx = context.applicationContext
        val manager = AppWidgetManager.getInstance(appCtx)
        if (!manager.isRequestPinAppWidgetSupported) {
            return WidgetPinOutcome.UNSUPPORTED
        }

        val launcherFamily = detectLauncherFamily(appCtx)
        if (launcherFamily == HomeLauncherFamily.HYPEROS_MIUI &&
            checkMiuiShortcutPermission(appCtx) == MiuiShortcutPermissionState.DENIED
        ) {
            return WidgetPinOutcome.PERMISSION_REQUIRED
        }

        val token = UUID.randomUUID().toString()
        val existingIds = manager.getAppWidgetIds(provider).toList()
        val existingSet = existingIds.toSet()
        val deferred = CompletableDeferred<Int>()
        pendingConfirmations[token] = deferred
        val providerPin = PendingProviderPin(
            token = token,
            existingWidgetIds = existingSet,
            expiresAtNs = monotonicDeadlineNs(PROVIDER_PIN_TTL_MS),
        )
        pendingProviderPins[provider] = providerPin
        onTokenIssued?.invoke(token)
        onBeforeLaunch?.invoke(token, existingIds)

        val callbackFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val successCallback = PendingIntent.getBroadcast(
            appCtx,
            requestCodeForToken(token),
            buildCallbackIntent(token),
            callbackFlags,
        )

        activeAttemptMaxFocusLossMs = 0L
        val launched = withContext(Dispatchers.Main) {
            val firstTry = runCatching {
                manager.requestPinAppWidget(provider, previewExtras, successCallback)
            }.getOrDefault(false)
            if (firstTry || previewExtras == null) {
                firstTry
            } else {
                // Fallback without preview Bundle if launcher rejects RemoteViews extras.
                runCatching {
                    manager.requestPinAppWidget(provider, null, successCallback)
                }.getOrDefault(false)
            }
        }
        if (!launched) {
            pendingConfirmations.remove(token)
            pendingProviderPins.remove(provider, providerPin)
            onCleanup?.invoke(token)
            return WidgetPinOutcome.UNSUPPORTED
        }

        var confirmed = false
        val deadlineNs = monotonicDeadlineNs(CONFIRM_TIMEOUT_MS)
        while (true) {
            if (deferred.isCompleted) {
                confirmed = true
                break
            }
            val currentIds = manager.getAppWidgetIds(provider)
            if (currentIds.any { it !in existingSet }) {
                confirmed = true
                break
            }
            val remainingMs = remainingMonotonicMs(deadlineNs)
            if (remainingMs <= 0L) break
            if (withTimeoutOrNull(minOf(CONFIRM_POLL_STEP_MS, remainingMs)) { deferred.await() } != null) {
                confirmed = true
                break
            }
        }
        pendingConfirmations.remove(token)
        if (confirmed) {
            pendingProviderPins.remove(provider, providerPin)
        }

        val permAfter = if (!confirmed && launcherFamily == HomeLauncherFamily.HYPEROS_MIUI) {
            checkMiuiShortcutPermission(appCtx)
        } else {
            MiuiShortcutPermissionState.UNKNOWN
        }
        val outcome = resolvePostLaunchOutcome(
            confirmed = confirmed,
            launcherFamily = launcherFamily,
            permissionAfter = permAfter,
            appStillFocusedNow = appHasWindowFocus,
            maxFocusLossMs = currentMaxFocusLossMs(),
        )
        if (outcome == WidgetPinOutcome.PERMISSION_REQUIRED || outcome == WidgetPinOutcome.UNSUPPORTED) {
            pendingProviderPins.remove(provider, providerPin)
            onCleanup?.invoke(token)
        }
        return outcome
    }

    /**
     * Fallback for launchers that do not support [AppWidgetManager.requestPinAppWidget]
     * (e.g., Niagara and minimalist launchers) but support standard Android 8+ pinned shortcuts.
     */
    suspend fun requestPinShortcutFallback(
        context: Context,
        stableTargetKey: String,
        label: String,
        category: DeviceCategory,
        imagePath: String?,
        itemId: String? = null,
        fobKey: String? = null,
        onTokenIssued: ((String) -> Unit)? = null,
    ): WidgetPinOutcome {
        val appCtx = context.applicationContext
        val shortcutManager = appCtx.getSystemService(ShortcutManager::class.java)
            ?: return WidgetPinOutcome.UNSUPPORTED
        if (!shortcutManager.isRequestPinShortcutSupported) {
            return WidgetPinOutcome.UNSUPPORTED
        }

        val launcherFamily = detectLauncherFamily(appCtx)
        if (launcherFamily == HomeLauncherFamily.HYPEROS_MIUI &&
            checkMiuiShortcutPermission(appCtx) == MiuiShortcutPermissionState.DENIED
        ) {
            return WidgetPinOutcome.PERMISSION_REQUIRED
        }

        val existingIds = runCatching {
            shortcutManager.pinnedShortcuts.map { it.id }.toSet()
        }.getOrDefault(emptySet())
        val baseId = "raypad_${stableTargetKey.hashCode().toUInt().toString(16)}"
        val shortcutId = if (baseId !in existingIds) baseId else "${baseId}_${System.currentTimeMillis()}"

        val icon = withContext(Dispatchers.IO) {
            val bmp = imagePath?.let {
                ItemImageStore.decodeRoundedSquareBitmap(it, sizePx = 192, cornerRadiusPx = 36f)
            }
            if (bmp != null) {
                Icon.createWithBitmap(bmp)
            } else {
                Icon.createWithResource(appCtx, category.drawableRes())
            }
        }

        val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
            action = QuickIrWidgetProvider.ACTION_OPEN_FROM_WIDGET
            if (!itemId.isNullOrBlank()) putExtra(QuickIrWidgetProvider.EXTRA_OPEN_ITEM_ID, itemId)
            if (!fobKey.isNullOrBlank()) putExtra(QuickIrWidgetProvider.EXTRA_OPEN_FOB_KEY, fobKey)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        val cleanLabel = label.trim().ifEmpty { "RayPad" }
        val shortcutInfo = ShortcutInfo.Builder(appCtx, shortcutId)
            .setShortLabel(cleanLabel.take(25))
            .setLongLabel(cleanLabel.take(40))
            .setIcon(icon)
            .setIntent(launchIntent)
            .build()

        val token = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Int>()
        pendingConfirmations[token] = deferred
        onTokenIssued?.invoke(token)

        val callbackIntent = Intent(appCtx, WidgetActionReceiver::class.java).apply {
            action = ACTION_WIDGET_PIN_CONFIRMED
            putExtra(EXTRA_PIN_TOKEN, token)
        }
        val callbackFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val successCallback = PendingIntent.getBroadcast(
            appCtx,
            genericPinCallbackRequestCode(token),
            callbackIntent,
            callbackFlags,
        )

        activeAttemptMaxFocusLossMs = 0L
        val launched = withContext(Dispatchers.Main) {
            runCatching {
                shortcutManager.requestPinShortcut(shortcutInfo, successCallback.intentSender)
            }.getOrDefault(false)
        }
        if (!launched) {
            pendingConfirmations.remove(token)
            return WidgetPinOutcome.UNSUPPORTED
        }

        var confirmed = false
        val deadlineNs = monotonicDeadlineNs(CONFIRM_TIMEOUT_MS)
        while (true) {
            if (deferred.isCompleted) {
                confirmed = true
                break
            }
            val nowPinned = runCatching {
                shortcutManager.pinnedShortcuts.any { it.id == shortcutId }
            }.getOrDefault(false)
            if (nowPinned) {
                confirmed = true
                break
            }
            val remainingMs = remainingMonotonicMs(deadlineNs)
            if (remainingMs <= 0L) break
            if (withTimeoutOrNull(minOf(CONFIRM_POLL_STEP_MS, remainingMs)) { deferred.await() } != null) {
                confirmed = true
                break
            }
        }
        pendingConfirmations.remove(token)

        val permAfter = if (!confirmed && launcherFamily == HomeLauncherFamily.HYPEROS_MIUI) {
            checkMiuiShortcutPermission(appCtx)
        } else {
            MiuiShortcutPermissionState.UNKNOWN
        }
        return resolvePostLaunchOutcome(
            confirmed = confirmed,
            launcherFamily = launcherFamily,
            permissionAfter = permAfter,
            appStillFocusedNow = appHasWindowFocus,
            maxFocusLossMs = currentMaxFocusLossMs(),
        )
    }

    private fun currentMaxFocusLossMs(): Long {
        val currentLoss = if (!appHasWindowFocus && focusLostAtElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - focusLostAtElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        return maxOf(activeAttemptMaxFocusLossMs, currentLoss)
    }

    @Suppress("DEPRECATION")
    private fun resolveActivityCompat(pm: PackageManager, intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.resolveActivity(intent, 0)
        }
}
