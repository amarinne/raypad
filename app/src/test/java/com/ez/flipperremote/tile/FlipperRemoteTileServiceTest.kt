package com.ez.flipperremote.tile

import android.app.StatusBarManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlipperRemoteTileServiceTest {
    @Test
    fun mapsStatusBarAddTileResultCodes() {
        assertEquals(
            QuickTileAddOutcome.ADDED,
            QuickSettingsTileHelper.mapAddResult(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED),
        )
        assertEquals(
            QuickTileAddOutcome.ALREADY_ADDED,
            QuickSettingsTileHelper.mapAddResult(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED),
        )
        assertEquals(
            QuickTileAddOutcome.NOT_ADDED,
            QuickSettingsTileHelper.mapAddResult(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED),
        )
        val unknown = QuickSettingsTileHelper.mapAddResult(StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS)
        assertEquals(QuickTileAddOutcome.ERROR, unknown)
        assertFalse(unknown.isSuccess)
        assertTrue(QuickTileAddOutcome.ADDED.isSuccess)
    }

    @Test
    fun launchActionConstantIsPackageScoped() {
        assertTrue(FlipperRemoteTileService.ACTION_LAUNCH_FROM_QS_TILE.startsWith("com.ez.flipperremote."))
    }
}
