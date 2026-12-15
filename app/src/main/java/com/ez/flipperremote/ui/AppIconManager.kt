package com.ez.flipperremote.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes
import com.ez.flipperremote.R

enum class AppIconOption(
    val label: String,
    val aliasClassName: String,
    @DrawableRes val previewDrawableRes: Int,
    val isDefault: Boolean = false,
) {
    REMOTE("Remote", ".LauncherRemote", R.drawable.ic_cat_remote, isDefault = true),
    TV("TV", ".LauncherTv", R.drawable.ic_cat_tv),
    AC("AC", ".LauncherAc", R.drawable.ic_cat_ac),
    FAN("Fan", ".LauncherFan", R.drawable.ic_cat_fan),
    AUDIO("Audio", ".LauncherAudio", R.drawable.ic_cat_audio),
    LIGHT("Light", ".LauncherLight", R.drawable.ic_cat_light),
    NFC("NFC Card", ".LauncherNfc", R.drawable.ic_cat_nfc),
    FLIPPER("Flipper", ".LauncherFlipper", R.drawable.ic_cat_flipper),
    RAYGUN("Raygun", ".LauncherRaygun", R.drawable.ic_cat_raygun),
    APPROVE("Approve", ".LauncherApprove", R.drawable.ic_dolphin_fingerguns),
    REJECT("Reject", ".LauncherReject", R.drawable.ic_dolphin_reject),
    ;

    fun componentName(packageName: String): ComponentName =
        ComponentName(packageName, "$packageName$aliasClassName")
}

object AppIconManager {
    private val lock = Any()

    fun getActiveIcon(context: Context): AppIconOption = synchronized(lock) {
        val pm = context.packageManager
        val pkg = context.packageName
        for (option in AppIconOption.entries) {
            val state = pm.getComponentEnabledSetting(option.componentName(pkg))
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return option
            }
        }
        return AppIconOption.entries.firstOrNull { option ->
            option.isDefault &&
                pm.getComponentEnabledSetting(option.componentName(pkg)) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } ?: AppIconOption.REMOTE
    }

    fun setActiveIcon(context: Context, target: AppIconOption): Result<AppIconOption> {
        val pm = context.packageManager
        val pkg = context.packageName
        return applyActiveIcon(target) { option, enabled ->
            pm.setComponentEnabledSetting(
                option.componentName(pkg),
                if (enabled) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                },
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    internal fun applyActiveIcon(
        target: AppIconOption,
        setComponentEnabled: (AppIconOption, Boolean) -> Unit,
    ): Result<AppIconOption> = synchronized(lock) {
        runCatching {
            // Enable target alias first so there is never a gap with zero launcher aliases.
            setComponentEnabled(target, true)

            // Disable every other alias after target is active.
            for (option in AppIconOption.entries) {
                if (option == target) continue
                setComponentEnabled(option, false)
            }
            target
        }
    }
}
