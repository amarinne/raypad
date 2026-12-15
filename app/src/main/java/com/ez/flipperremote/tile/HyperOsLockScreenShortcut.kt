package com.ez.flipperremote.tile

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Immutable
import com.ez.flipperremote.nfc.RootNfcUidController
import com.ez.flipperremote.ui.AppIconOption
import java.util.concurrent.TimeUnit

@Immutable
data class LockScreenShortcutStatus(
    val supported: Boolean = false,
    val isPinned: Boolean = false,
    val hasRoot: Boolean = false,
    val activeEntry: String? = null,
)

/**
 * Manages the HyperOS / MIUI lock screen swipe-from-left shortcut list
 * (`Settings.System.lockscreen_side_apps`, read by `MiuiKeyguardMoveLeftControlCenterView`).
 *
 * Reads are non-root; writes are strictly opt-in via `su` with 1-tap rollback.
 */
object HyperOsLockScreenShortcut {
    const val SETTING_KEY = "lockscreen_side_apps"
    private const val SU_TIMEOUT_SEC = 10L
    private val SAFE_ENTRY_REGEX = Regex("^[A-Za-z0-9._$]+/[A-Za-z0-9._$]+$")

    fun parseEntries(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /**
     * Formats an entry using the full class name (`pkg/full.class.Name`) because
     * `MiuiKeyguardMoveLeftControlCenterView` splits on `/` and passes parts directly
     * to `new ComponentName(pkg, cls)` without expanding leading-dot shorthand.
     */
    fun formatEntry(packageName: String, className: String): String {
        val fullClass = if (className.startsWith(".")) "$packageName$className" else className
        return "$packageName/$fullClass"
    }

    fun findPackageEntry(raw: String?, packageName: String): String? {
        val prefix = "$packageName/"
        return parseEntries(raw).firstOrNull { it.startsWith(prefix) }
    }

    fun isPackagePinned(raw: String?, packageName: String): Boolean =
        findPackageEntry(raw, packageName) != null

    fun upsertPackageEntry(
        raw: String?,
        packageName: String,
        className: String,
        prependIfAbsent: Boolean = true,
    ): String {
        val entry = formatEntry(packageName, className)
        val prefix = "$packageName/"
        val existing = parseEntries(raw)
        val firstIndex = existing.indexOfFirst { it.startsWith(prefix) }
        val filtered = existing.filterNot { it.startsWith(prefix) }.toMutableList()
        if (firstIndex >= 0) {
            filtered.add(firstIndex.coerceAtMost(filtered.size), entry)
        } else if (prependIfAbsent) {
            filtered.add(0, entry)
        } else {
            filtered.add(entry)
        }
        return filtered.joinToString(",")
    }

    fun removePackageEntry(raw: String?, packageName: String): String {
        val prefix = "$packageName/"
        return parseEntries(raw)
            .filterNot { it.startsWith(prefix) }
            .joinToString(",")
    }

    internal fun buildSetSettingShellCommand(updated: String): String =
        "settings put system $SETTING_KEY '$updated'"

    fun buildAdbCommand(raw: String?, packageName: String, className: String): String {
        val updated = upsertPackageEntry(raw, packageName, className, prependIfAbsent = true)
        return "adb shell settings put system $SETTING_KEY '$updated'"
    }

    fun buildAdbRemoveCommand(raw: String?, packageName: String): String {
        val updated = removePackageEntry(raw, packageName)
        return "adb shell settings put system $SETTING_KEY '$updated'"
    }

    fun readStatus(context: Context, hasRoot: Boolean): LockScreenShortcutStatus {
        val raw = runCatching {
            Settings.System.getString(context.contentResolver, SETTING_KEY)
        }.getOrNull()
        val entry = findPackageEntry(raw, context.packageName)
        return LockScreenShortcutStatus(
            supported = raw != null,
            isPinned = entry != null,
            hasRoot = hasRoot,
            activeEntry = entry,
        )
    }

    fun setPinnedRoot(
        context: Context,
        pin: Boolean,
        activeIcon: AppIconOption,
    ): Result<LockScreenShortcutStatus> = runCatching {
        val current = Settings.System.getString(context.contentResolver, SETTING_KEY)
            ?: error("HyperOS lockscreen_side_apps setting not found on this device")
        val updated = if (pin) {
            upsertPackageEntry(current, context.packageName, activeIcon.aliasClassName, prependIfAbsent = true)
        } else {
            removePackageEntry(current, context.packageName)
        }
        val entries = parseEntries(updated)
        require(entries.all { SAFE_ENTRY_REGEX.matches(it) }) {
            "Refusing to write unexpected component entry to $SETTING_KEY"
        }

        val shellCmd = buildSetSettingShellCommand(updated)
        runSuCommand(shellCmd).getOrThrow()

        val verified = readStatus(context, hasRoot = true)
        if (verified.isPinned != pin) {
            error("Setting update did not persist")
        }
        verified
    }

    /**
     * Keeps an already-pinned lock screen entry pointing at the newly enabled launcher alias
     * after the user switches the app icon. Does nothing (and never invokes `su`) when unpinned.
     */
    fun syncActiveIconIfPinnedRoot(
        context: Context,
        activeIcon: AppIconOption,
        hasRoot: Boolean,
    ): LockScreenShortcutStatus {
        val status = readStatus(context, hasRoot = hasRoot)
        if (!status.isPinned || !hasRoot) return status
        val desired = formatEntry(context.packageName, activeIcon.aliasClassName)
        if (status.activeEntry == desired) return status
        return setPinnedRoot(context, pin = true, activeIcon = activeIcon).getOrDefault(status)
    }

    private fun runSuCommand(command: String): Result<String> =
        RootNfcUidController.executeSuCommandBlocking(
            command = command,
            timeoutSec = SU_TIMEOUT_SEC,
            failurePrefix = "Root command failed",
            timeoutMessage = "Root command timed out",
        )
}
