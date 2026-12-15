package com.ez.flipperremote.tile

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.ez.flipperremote.MainActivity
import com.ez.flipperremote.R

/**
 * Quick Settings / Control Center shortcut tile that launches RayPad.
 */
class FlipperRemoteTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        syncTileAppearance()
    }

    override fun onStartListening() {
        super.onStartListening()
        syncTileAppearance()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { launchAppAndCollapse() }
        } else {
            launchAppAndCollapse()
        }
    }

    private fun syncTileAppearance() {
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = getString(R.string.qs_tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_flipper_remote)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(R.string.qs_tile_subtitle)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = getString(R.string.qs_tile_state_desc)
        }
        tile.updateTile()
    }

    private fun launchAppAndCollapse() {
        val intent = buildLaunchIntent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_OPEN_APP,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            startActivityAndCollapseLegacy(intent)
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    companion object {
        const val ACTION_LAUNCH_FROM_QS_TILE = "com.ez.flipperremote.ACTION_LAUNCH_FROM_QS_TILE"
        private const val REQUEST_CODE_OPEN_APP = 0x5153

        fun componentName(packageName: String): ComponentName =
            ComponentName(packageName, FlipperRemoteTileService::class.java.name)

        fun buildLaunchIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java).apply {
                action = ACTION_LAUNCH_FROM_QS_TILE
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }
    }
}

enum class QuickTileAddOutcome(val message: String, val isSuccess: Boolean) {
    ADDED("Added RayPad tile to Quick Settings", true),
    ALREADY_ADDED("RayPad tile is already in Quick Settings", true),
    NOT_ADDED("Tile not added", true),
    MANUAL_ONLY("Add from Quick Settings", true),
    ERROR("Could not open tile prompt", false),
}

object QuickSettingsTileHelper {

    fun mapAddResult(resultCode: Int): QuickTileAddOutcome = when (resultCode) {
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> QuickTileAddOutcome.ADDED
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> QuickTileAddOutcome.ALREADY_ADDED
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> QuickTileAddOutcome.NOT_ADDED
        else -> QuickTileAddOutcome.ERROR
    }

    fun requestAddTile(context: Context, onOutcome: (QuickTileAddOutcome) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onOutcome(QuickTileAddOutcome.MANUAL_ONLY)
            return
        }
        val statusBarManager = context.getSystemService(StatusBarManager::class.java)
        if (statusBarManager == null) {
            onOutcome(QuickTileAddOutcome.MANUAL_ONLY)
            return
        }
        runCatching {
            statusBarManager.requestAddTileService(
                FlipperRemoteTileService.componentName(context.packageName),
                context.getString(R.string.qs_tile_label),
                Icon.createWithResource(context, R.drawable.ic_qs_flipper_remote),
                ContextCompat.getMainExecutor(context),
            ) { resultCode ->
                onOutcome(mapAddResult(resultCode))
            }
        }.onFailure {
            onOutcome(QuickTileAddOutcome.ERROR)
        }
    }
}
