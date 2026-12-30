package com.ez.flipperremote.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.HapticCue
import com.ez.flipperremote.MainActivity
import com.ez.flipperremote.R
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.FlipperNfcCardParser
import com.ez.flipperremote.nfc.NfcBroadcastService
import com.ez.flipperremote.nfc.PhoneNfcState
import com.ez.flipperremote.storage.ItemImageStore
import com.ez.flipperremote.storage.reportingStorageFailures
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteGroup
import com.ez.flipperremote.subghz.SubGhzRemoteShell
import com.ez.flipperremote.subghz.SubGhzRemoteTemplate
import com.ez.flipperremote.ui.RemoteDisplayFormat
import com.ez.flipperremote.ui.drawableRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class WidgetLayoutMode(
    val columns: Int,
    val rows: Int,
) {
    val maxSlots: Int get() = columns * rows
}

sealed interface QuickWidgetTarget {
    val sortTitle: String

    data class Item(val item: SavedItem) : QuickWidgetTarget {
        override val sortTitle: String
            get() = RemoteDisplayFormat.displayTitle(item.title, item.category)
    }

    data class SubGhzFob(val group: SubGhzRemoteGroup) : QuickWidgetTarget {
        override val sortTitle: String
            get() = RemoteDisplayFormat.displayTitle(group.displayName, group.category)
    }
}

object QuickWidgetSelector {
    fun resolveLayoutMode(minWidthDp: Int, minHeightDp: Int): WidgetLayoutMode {
        val w = if (minWidthDp > 0) minWidthDp else 250
        val h = if (minHeightDp > 0) minHeightDp else 56
        val cols = if (w >= 210) 2 else 1
        val rows = when {
            h >= 168 -> 3
            h >= 104 -> 2
            else -> 1
        }
        return WidgetLayoutMode(columns = cols, rows = rows)
    }

    fun selectPinnedTargets(items: List<SavedItem>, maxCount: Int): List<SavedItem> {
        if (maxCount <= 0) return emptyList()
        return items
            .asSequence()
            .filter { it.isPinned && (it.kind == ItemKind.IR || it.kind == ItemKind.NFC || it.kind == ItemKind.RFID) }
            .sortedBy { RemoteDisplayFormat.displayTitle(it.title, it.category).lowercase() }
            .take(maxCount)
            .toList()
    }

    fun selectPinnedWidgetTargets(
        items: List<SavedItem>,
        shells: List<SubGhzRemoteShell> = emptyList(),
        customTemplates: List<SubGhzRemoteTemplate> = emptyList(),
        maxCount: Int,
    ): List<QuickWidgetTarget> {
        if (maxCount <= 0) return emptyList()
        val (groups, standaloneSubs) = SubGhzGroupEngine.buildGroups(items, shells, customTemplates)
        val nonSub = items
            .filter { it.isPinned && (it.kind == ItemKind.IR || it.kind == ItemKind.NFC || it.kind == ItemKind.RFID) }
            .map { QuickWidgetTarget.Item(it) }
        val pinnedFobs = groups
            .filter { it.isPinned }
            .map { QuickWidgetTarget.SubGhzFob(it) }
        val pinnedStandaloneSubs = standaloneSubs
            .filter { it.isPinned }
            .map { QuickWidgetTarget.Item(it) }
        return (nonSub + pinnedFobs + pinnedStandaloneSubs)
            .sortedBy { it.sortTitle.lowercase() }
            .take(maxCount)
    }
}

class QuickIrWidgetProvider : AppWidgetProvider() {

    private data class SlotViews(
        val tileId: Int,
        val badgeId: Int,
        val titleId: Int,
        val actionId: Int,
    )

    private val slotViews = listOf(
        SlotViews(R.id.widget_tile_0, R.id.widget_badge_0, R.id.widget_title_0, R.id.widget_pwr_0),
        SlotViews(R.id.widget_tile_1, R.id.widget_badge_1, R.id.widget_title_1, R.id.widget_pwr_1),
        SlotViews(R.id.widget_tile_2, R.id.widget_badge_2, R.id.widget_title_2, R.id.widget_pwr_2),
        SlotViews(R.id.widget_tile_3, R.id.widget_badge_3, R.id.widget_title_3, R.id.widget_pwr_3),
        SlotViews(R.id.widget_tile_4, R.id.widget_badge_4, R.id.widget_title_4, R.id.widget_pwr_4),
        SlotViews(R.id.widget_tile_5, R.id.widget_badge_5, R.id.widget_title_5, R.id.widget_pwr_5),
    )

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        HomeScreenWidgetPinHelper.onProviderWidgetsUpdated(
            ComponentName(context.applicationContext, QuickIrWidgetProvider::class.java),
            appWidgetIds,
        )
        val pending = goAsync()
        scope.launch {
            try {
                renderWidgets(context, appWidgetManager, appWidgetIds)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        val pending = goAsync()
        scope.launch {
            try {
                renderWidgets(context, appWidgetManager, intArrayOf(appWidgetId))
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        // Only standard AppWidgetProvider lifecycle broadcasts are handled on this exported receiver.
        // Interactive button taps route through the non-exported WidgetActionReceiver.
        super.onReceive(context, intent)
    }

    private suspend fun handleNfcWidgetAction(
        context: Context,
        app: FlipperRemoteApp,
        target: SavedItem,
        content: String,
    ) {
        executeNfcWidgetAction(context, app, target, content)
    }

    private suspend fun handleFlipperHandoffWidgetAction(
        context: Context,
        app: FlipperRemoteApp,
        target: SavedItem,
    ) {
        executeFlipperHandoffWidgetAction(context, app, target)
    }

    private suspend fun handleIrWidgetAction(
        context: Context,
        app: FlipperRemoteApp,
        target: SavedItem,
        content: String,
    ) {
        val acFamily = target.acFamily ?: StatefulAcEncoder.parseStatefulFamily(content)
        if (acFamily != null) {
            widgetAcBlastMutex.withLock {
                val latest = app.libraryRepository.items.value.firstOrNull { it.id == target.id } ?: target
                val prev = latest.lastAcState?.toAcState() ?: AcState(power = false)
                val next = prev.withPowerToggled().clampedFor(acFamily)
                val burst = StatefulAcEncoder.encodeTransition(acFamily, prev, next)
                app.irTransmitter.transmitBurstDirect(burst, haptic = true, cue = HapticCue.PRIMARY_KEY).fold(
                    onSuccess = {
                        app.libraryRepository.setLastAcState(latest.id, PersistedAcState.from(next))
                        refreshAllWidgets(context)
                        RemotePadWidgetProvider.updateAllWidgetsNow(context)
                    },
                    onFailure = { err ->
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context.applicationContext,
                                err.message ?: "IR transmit failed",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
            }
            return
        }

        val primary = IrPrimarySignalSelector.selectPrimary(IrFileCodec.parse(content)) ?: return
        app.irTransmitter.transmitOnce(primary, haptic = true).onFailure { err ->
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    context.applicationContext,
                    err.message ?: "IR transmit failed",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private suspend fun refreshAllWidgets(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, QuickIrWidgetProvider::class.java))
        if (ids.isNotEmpty()) {
            renderWidgets(context, manager, ids)
        }
    }

    private suspend fun renderWidgets(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val app = context.applicationContext as? FlipperRemoteApp ?: return
        if (app.libraryRepository.items.value.isEmpty()) {
            app.libraryRepository.reload()
        }
        val allItems = app.libraryRepository.items.value
        val shells = app.libraryRepository.subGhzShells.value
        val customTemplates = app.libraryRepository.subGhzTemplates.value.filterNot { it.builtIn }
        val nfcState = app.nfcController.state.value
        val persistedRootCardId = app.nfcController.activeRootOverrideCardId()
        val openAppPi = buildOpenAppPendingIntent(context, requestCode = OPEN_APP_EMPTY_REQUEST_CODE, itemId = null)

        for (id in appWidgetIds) {
            val opts = appWidgetManager.getAppWidgetOptions(id)
            val mode = QuickWidgetSelector.resolveLayoutMode(
                minWidthDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250),
                minHeightDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 56),
            )
            val targets = QuickWidgetSelector.selectPinnedWidgetTargets(
                items = allItems,
                shells = shells,
                customTemplates = customTemplates,
                maxCount = mode.maxSlots,
            )
            val views = RemoteViews(context.packageName, R.layout.widget_quick_ir)

            if (targets.isEmpty()) {
                views.setViewVisibility(R.id.widget_empty, View.VISIBLE)
                views.setViewVisibility(R.id.widget_row_1, View.GONE)
                views.setViewVisibility(R.id.widget_row_2, View.GONE)
                views.setViewVisibility(R.id.widget_row_3, View.GONE)
                views.setOnClickPendingIntent(R.id.widget_empty, openAppPi)
            } else {
                views.setViewVisibility(R.id.widget_empty, View.GONE)
                views.setViewVisibility(R.id.widget_row_1, View.VISIBLE)

                // Map targets into up to 2x3 grid positions:
                // - 2 columns: row1=(0,1), row2=(2,3), row3=(4,5)
                // - 1 column:  row1=(0),   row2=(2),   row3=(4)
                val slotTargets: Array<QuickWidgetTarget?> = arrayOfNulls(6)
                if (mode.columns == 2) {
                    targets.forEachIndexed { idx, target -> if (idx < 6) slotTargets[idx] = target }
                } else {
                    slotTargets[0] = targets.getOrNull(0)
                    if (mode.rows >= 2) slotTargets[2] = targets.getOrNull(1)
                    if (mode.rows >= 3) slotTargets[4] = targets.getOrNull(2)
                }

                val hasRow1Col2 = slotTargets[1] != null
                val hasRow2 = slotTargets[2] != null || slotTargets[3] != null
                val hasRow2Col2 = slotTargets[3] != null
                val hasRow3 = slotTargets[4] != null || slotTargets[5] != null
                val hasRow3Col2 = slotTargets[5] != null

                views.setViewVisibility(R.id.widget_gap_1, if (hasRow1Col2) View.VISIBLE else View.GONE)
                views.setViewVisibility(R.id.widget_row_2, if (hasRow2) View.VISIBLE else View.GONE)
                views.setViewVisibility(R.id.widget_gap_2, if (hasRow2Col2) View.VISIBLE else View.GONE)
                views.setViewVisibility(R.id.widget_row_3, if (hasRow3) View.VISIBLE else View.GONE)
                views.setViewVisibility(R.id.widget_gap_3, if (hasRow3Col2) View.VISIBLE else View.GONE)

                slotViews.forEachIndexed { idx, slot ->
                    val target = slotTargets[idx]
                    if (target == null) {
                        views.setViewVisibility(slot.tileId, View.GONE)
                    } else {
                        views.setViewVisibility(slot.tileId, View.VISIBLE)
                        when (target) {
                            is QuickWidgetTarget.SubGhzFob -> {
                                val group = target.group
                                val badgeBitmap = group.imagePath?.let {
                                    ItemImageStore.decodeRoundedSquareBitmap(it, sizePx = 88, cornerRadiusPx = 18f)
                                }
                                if (badgeBitmap != null) {
                                    views.setImageViewBitmap(slot.badgeId, badgeBitmap)
                                } else {
                                    views.setImageViewResource(slot.badgeId, DeviceCategory.FLIPPER_KEYS.drawableRes())
                                }
                                views.setTextViewText(slot.titleId, target.sortTitle)
                                views.setImageViewResource(slot.actionId, R.drawable.ic_widget_btn)
                                views.setInt(slot.actionId, "setBackgroundResource", R.drawable.widget_power_btn)
                                views.setContentDescription(slot.actionId, "Open ${target.sortTitle}")

                                val openFobPi = buildOpenAppPendingIntent(
                                    context = context,
                                    requestCode = openSlotRequestCode(id, idx),
                                    fobKey = group.groupKey,
                                )
                                views.setOnClickPendingIntent(slot.tileId, openFobPi)
                                views.setOnClickPendingIntent(slot.actionId, openFobPi)
                            }

                            is QuickWidgetTarget.Item -> {
                                val item = target.item
                                val badgeBitmap = item.imagePath?.let {
                                    ItemImageStore.decodeRoundedSquareBitmap(it, sizePx = 88, cornerRadiusPx = 18f)
                                }
                                if (badgeBitmap != null) {
                                    views.setImageViewBitmap(slot.badgeId, badgeBitmap)
                                } else {
                                    views.setImageViewResource(slot.badgeId, item.category.drawableRes())
                                }
                                views.setTextViewText(slot.titleId, target.sortTitle)

                                when (item.kind) {
                                    ItemKind.NFC -> {
                                        val isActiveHce = nfcState is PhoneNfcState.EmulatingHce && nfcState.card.id == item.id
                                        val isActiveRoot =
                                            (nfcState is PhoneNfcState.EmulatingRootUid && nfcState.card.id == item.id) ||
                                                persistedRootCardId == item.id
                                        val (iconRes, bgRes, desc) = when {
                                            isActiveRoot -> Triple(R.drawable.ic_widget_nfc_root, R.drawable.widget_nfc_root_btn, "Stop broadcasting")
                                            isActiveHce -> Triple(R.drawable.ic_widget_nfc_active, R.drawable.widget_nfc_active_btn, "Stop broadcasting")
                                            else -> Triple(R.drawable.ic_widget_nfc, R.drawable.widget_power_btn, "Broadcast card")
                                        }
                                        views.setImageViewResource(slot.actionId, iconRes)
                                        views.setInt(slot.actionId, "setBackgroundResource", bgRes)
                                        views.setContentDescription(slot.actionId, desc)
                                    }

                                    ItemKind.RFID, ItemKind.SUB_GHZ, ItemKind.I_BUTTON -> {
                                        views.setImageViewResource(slot.actionId, R.drawable.ic_widget_nfc)
                                        views.setInt(slot.actionId, "setBackgroundResource", R.drawable.widget_power_btn)
                                        views.setContentDescription(slot.actionId, "Open in Flipper")
                                    }

                                    ItemKind.IR -> {
                                        val isAcOn = item.acFamily != null && item.lastAcState?.power == true
                                        views.setImageViewResource(
                                            slot.actionId,
                                            if (isAcOn) R.drawable.ic_widget_power_on else R.drawable.ic_widget_power,
                                        )
                                        views.setInt(slot.actionId, "setBackgroundResource", R.drawable.widget_power_btn)
                                        views.setContentDescription(slot.actionId, "Power")
                                    }
                                }

                                val openItemPi = buildOpenAppPendingIntent(
                                    context = context,
                                    requestCode = openSlotRequestCode(id, idx),
                                    itemId = item.id,
                                )
                                views.setOnClickPendingIntent(slot.tileId, openItemPi)

                                val actionPi = when (item.kind) {
                                    ItemKind.RFID, ItemKind.SUB_GHZ, ItemKind.I_BUTTON ->
                                        buildHandoffPendingIntent(
                                            context = context,
                                            requestCode = blastSlotRequestCode(id, idx),
                                            itemId = item.id,
                                        )

                                    ItemKind.IR, ItemKind.NFC -> {
                                        val blastIntent = Intent(context, WidgetActionReceiver::class.java).apply {
                                            action = ACTION_WIDGET_BLAST
                                            putExtra(EXTRA_ITEM_ID, item.id)
                                            putExtra(EXTRA_ITEM_KIND, item.kind.name)
                                        }
                                        PendingIntent.getBroadcast(
                                            context,
                                            blastSlotRequestCode(id, idx),
                                            blastIntent,
                                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                                        )
                                    }
                                }
                                views.setOnClickPendingIntent(slot.actionId, actionPi)
                            }
                        }
                    }
                }
            }

            appWidgetManager.updateAppWidget(id, views)
        }
    }

    private fun buildOpenAppPendingIntent(
        context: Context,
        requestCode: Int,
        itemId: String? = null,
        fobKey: String? = null,
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = if (itemId != null || fobKey != null) ACTION_OPEN_FROM_WIDGET else Intent.ACTION_MAIN
            if (itemId != null) putExtra(EXTRA_OPEN_ITEM_ID, itemId)
            if (fobKey != null) putExtra(EXTRA_OPEN_FOB_KEY, fobKey)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildHandoffPendingIntent(
        context: Context,
        requestCode: Int,
        itemId: String,
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_HANDOFF_FROM_WIDGET
            putExtra(EXTRA_HANDOFF_ITEM_ID, itemId)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val ACTION_WIDGET_BLAST = "com.ez.flipperremote.ACTION_WIDGET_BLAST"
        const val ACTION_OPEN_FROM_WIDGET = "com.ez.flipperremote.ACTION_OPEN_FROM_WIDGET"
        const val ACTION_HANDOFF_FROM_WIDGET = "com.ez.flipperremote.ACTION_HANDOFF_FROM_WIDGET"
        const val EXTRA_ITEM_ID = "extra_widget_item_id"
        const val EXTRA_ITEM_KIND = "extra_widget_item_kind"
        const val EXTRA_OPEN_ITEM_ID = "extra_open_item_id"
        const val EXTRA_OPEN_FOB_KEY = "extra_open_fob_key"
        const val EXTRA_HANDOFF_ITEM_ID = "extra_handoff_item_id"
        internal const val UI_PREFS_NAME = "flipper_remote_ui_prefs"
        internal const val KEY_NFC_KEEP_ISO_DEP_SAK = "nfc_keep_iso_dep_sak"
        internal const val REQUEST_CODE_OPEN_BASE = 0x100000
        internal const val REQUEST_CODE_BLAST_BASE = 0x180000
        private const val OPEN_APP_EMPTY_REQUEST_CODE = REQUEST_CODE_OPEN_BASE
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            .reportingStorageFailures { Log.w("QuickIrWidget", "Could not save widget state", it) }
        internal val widgetAcBlastMutex = Mutex()

        internal fun openSlotRequestCode(widgetId: Int, slotIndex: Int): Int =
            REQUEST_CODE_OPEN_BASE + widgetId * 16 + slotIndex + 1

        internal fun blastSlotRequestCode(widgetId: Int, slotIndex: Int): Int =
            REQUEST_CODE_BLAST_BASE + widgetId * 16 + slotIndex + 1

        internal fun readKeepIsoDepSak(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_NFC_KEEP_ISO_DEP_SAK, false)

        fun handleBlastAction(
            context: Context,
            itemId: String,
            onComplete: () -> Unit,
        ) {
            if (itemId.isBlank()) {
                onComplete()
                return
            }
            scope.launch {
                try {
                    val app = context.applicationContext as? FlipperRemoteApp ?: return@launch
                    if (app.libraryRepository.items.value.isEmpty()) {
                        app.libraryRepository.reload()
                    }
                    val target = app.libraryRepository.items.value
                        .firstOrNull { it.id == itemId && it.isPinned }
                        ?: return@launch
                    val provider = QuickIrWidgetProvider()
                    when (target.kind) {
                        ItemKind.NFC -> NfcBroadcastService.startWidgetNfcToggle(context, target.id)
                        ItemKind.IR -> {
                            val content = app.libraryRepository.readContent(target) ?: return@launch
                            provider.handleIrWidgetAction(context, app, target, content)
                        }
                        ItemKind.RFID, ItemKind.SUB_GHZ, ItemKind.I_BUTTON ->
                            provider.handleFlipperHandoffWidgetAction(context, app, target)
                    }
                } finally {
                    onComplete()
                }
            }
        }

        internal suspend fun executeNfcWidgetAction(
            context: Context,
            app: FlipperRemoteApp,
            target: SavedItem,
            content: String,
        ) {
            val active = app.nfcController.state.value
            val isThisCardActive =
                (active is PhoneNfcState.EmulatingHce && active.card.id == target.id) ||
                    (active is PhoneNfcState.EmulatingRootUid && active.card.id == target.id) ||
                    app.nfcController.activeRootOverrideCardId() == target.id
            val hasSu = app.nfcController.capabilities.value.hasSuBinary || app.officialFlipperBridge.hasSuBinary()
            val successMsg: String
            val result = if (isThisCardActive) {
                successMsg = "Stopped broadcasting"
                app.nfcController.stopEmulation()
            } else {
                val card = FlipperNfcCardParser.parse(target.id, target.title, content)
                if (card == null) {
                    successMsg = ""
                    Result.failure(IllegalStateException("Could not parse NFC card"))
                } else if (hasSu) {
                    successMsg = "Broadcasting ${card.title}"
                    app.nfcController.startRootUidEmulation(card, keepIsoDepSak = readKeepIsoDepSak(context))
                } else {
                    successMsg = "Broadcasting ${card.title}"
                    app.nfcController.startHceEmulation(card)
                }
            }
            result.fold(
                onSuccess = {
                    app.haptics.perform(HapticCue.PRIMARY_KEY)
                    if (successMsg.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context.applicationContext, successMsg, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onFailure = { err ->
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context.applicationContext,
                            err.message ?: "NFC unavailable",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
            updateAllWidgetsNow(context)
            RemotePadWidgetProvider.updateAllWidgetsNow(context)
        }

        internal suspend fun executeFlipperHandoffWidgetAction(
            context: Context,
            app: FlipperRemoteApp,
            target: SavedItem,
        ) {
            val file = app.libraryRepository.getFile(target)
            app.officialFlipperBridge.sendFileToOfficialFlipper(file).fold(
                onSuccess = { app.haptics.perform(HapticCue.PRIMARY_KEY) },
                onFailure = { err ->
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context.applicationContext,
                            err.message ?: "Flipper app unavailable",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }

        suspend fun updateAllWidgetsNow(context: Context) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            val ids = manager.getAppWidgetIds(ComponentName(appCtx, QuickIrWidgetProvider::class.java))
            if (ids.isEmpty()) return
            QuickIrWidgetProvider().renderWidgets(appCtx, manager, ids)
        }

        fun requestUpdate(context: Context) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            val ids = manager.getAppWidgetIds(ComponentName(appCtx, QuickIrWidgetProvider::class.java))
            if (ids.isEmpty()) return
            scope.launch {
                QuickIrWidgetProvider().renderWidgets(appCtx, manager, ids)
            }
        }

        suspend fun requestPinWidget(
            context: Context,
            onTokenIssued: ((String) -> Unit)? = null,
        ): WidgetPinOutcome {
            val provider = ComponentName(context.applicationContext, QuickIrWidgetProvider::class.java)
            return HomeScreenWidgetPinHelper.requestPinWidget(
                context = context,
                provider = provider,
                onTokenIssued = onTokenIssued,
            )
        }
    }
}
