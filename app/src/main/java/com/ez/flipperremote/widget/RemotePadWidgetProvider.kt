package com.ez.flipperremote.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.HapticCue
import com.ez.flipperremote.MainActivity
import com.ez.flipperremote.R
import com.ez.flipperremote.ac.AcFanSpeed
import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrPrimarySignalSelector
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.nfc.NfcBroadcastService
import com.ez.flipperremote.nfc.PhoneNfcState
import com.ez.flipperremote.storage.ItemImageStore
import com.ez.flipperremote.storage.reportingStorageFailures
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteGroup
import com.ez.flipperremote.ui.RemoteDisplayFormat
import com.ez.flipperremote.ui.drawableRes
import com.ez.flipperremote.ui.formatRemoteKeyLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class RemotePadWidgetConfig(
    val itemId: String = "",
    val buttons: List<String> = emptyList(),
    val fobKey: String? = null,
) {
    val isFob: Boolean get() = !fobKey.isNullOrBlank()
}

@Serializable
data class PendingPinWidgetRequest(
    val token: String,
    val itemId: String = "",
    val fobKey: String? = null,
    val existingWidgetIds: List<Int> = emptyList(),
    val createdAtMs: Long = 0L,
)

data class RemotePadGrid(
    val columns: Int,
    val rows: Int,
) {
    val maxButtons: Int get() = columns * rows
}

enum class AcWidgetAction(val id: String, val label: String) {
    POWER("AC:POWER", "Power"),
    TEMP_DOWN("AC:TEMP_DOWN", "Temp −"),
    TEMP_UP("AC:TEMP_UP", "Temp +"),
    MODE("AC:MODE", "Mode"),
    FAN("AC:FAN", "Fan"),
    SWING_V("AC:SWING_V", "Swing"),
    TURBO("AC:TURBO", "Turbo"),
    ECO("AC:ECO", "Eco"),
    ;

    fun isSupported(family: AcProtocolFamily): Boolean = when (this) {
        POWER, TEMP_DOWN, TEMP_UP, MODE -> true
        FAN -> family.capabilities.fanSpeed
        SWING_V -> family.capabilities.swingV
        TURBO -> family.capabilities.powerful
        ECO -> family.capabilities.eco
    }

    fun apply(state: AcState, family: AcProtocolFamily): AcState = when (this) {
        POWER -> state.withPowerToggled().clampedFor(family)
        TEMP_DOWN -> state.stepTemp(-1, family.minTempC, family.maxTempC, family.capabilities.halfDegree)
        TEMP_UP -> state.stepTemp(1, family.minTempC, family.maxTempC, family.capabilities.halfDegree)
        MODE -> {
            val order = listOf(AcMode.AUTO, AcMode.COOL, AcMode.DRY, AcMode.FAN, AcMode.HEAT)
            val next = order[(order.indexOf(state.mode) + 1) % order.size]
            state.copy(power = true, mode = next)
        }
        FAN -> {
            val order = listOf(AcFanSpeed.AUTO, AcFanSpeed.LOW, AcFanSpeed.MEDIUM, AcFanSpeed.HIGH)
            val next = order.getOrElse(order.indexOf(state.fan) + 1) { order.first() }
            state.copy(power = true, fan = next)
        }
        SWING_V -> state.copy(power = true, swing = !state.swing)
        TURBO -> if (state.powerful) {
            state.copy(power = true, powerful = false)
        } else {
            state.copy(power = true, powerful = true, eco = false, quiet = false)
        }
        ECO -> if (state.eco) {
            state.copy(power = true, eco = false)
        } else {
            state.copy(power = true, eco = true, powerful = false)
        }
    }

    companion object {
        fun fromId(id: String): AcWidgetAction? = entries.firstOrNull { it.id == id }
    }
}

object RemotePadWidgetLogic {
    const val MAX_BUTTONS = 8
    const val PENDING_PIN_TTL_MS = 90_000L
    const val RECENT_AUTO_PIN_TTL_MS = 15_000L

    fun shouldAutoCompletePinnedWidgetConfig(
        explicitReconfigure: Boolean,
        hasResolvedPendingPin: Boolean,
        hasSavedConfig: Boolean,
        wasRecentlyAutoPinned: Boolean,
    ): Boolean {
        if (explicitReconfigure) return false
        return hasResolvedPendingPin || (hasSavedConfig && wasRecentlyAutoPinned)
    }

    fun resolvePendingPinForNewWidget(
        pending: PendingPinWidgetRequest?,
        widgetId: Int,
        nowMs: Long,
        ttlMs: Long = PENDING_PIN_TTL_MS,
    ): RemotePadWidgetConfig? {
        if (pending == null || widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return null
        if (pending.itemId.isBlank() && pending.fobKey.isNullOrBlank()) return null
        val ageMs = nowMs - pending.createdAtMs
        if (ageMs < 0L || ageMs > ttlMs) return null
        if (widgetId in pending.existingWidgetIds) return null
        return RemotePadWidgetConfig(
            itemId = pending.itemId,
            buttons = emptyList(),
            fobKey = pending.fobKey,
        )
    }

    fun resolveGrid(minWidthDp: Int, minHeightDp: Int, buttonCount: Int): RemotePadGrid {
        val w = if (minWidthDp > 0) minWidthDp else 220
        val h = if (minHeightDp > 0) minHeightDp else 100
        val count = buttonCount.coerceIn(1, MAX_BUTTONS)
        val rows = if (h >= 78 && count > 2) 2 else 1
        val cols = when {
            rows == 1 -> when {
                w < 160 -> count.coerceIn(1, 2)
                w < 220 -> count.coerceIn(2, 3)
                else -> count.coerceIn(2, 4)
            }
            w < 170 -> 2
            w < 250 || count <= 6 -> 3
            else -> 4
        }
        return RemotePadGrid(columns = cols, rows = rows)
    }

    fun defaultAcActions(family: AcProtocolFamily, maxCount: Int = 6): List<String> =
        AcWidgetAction.entries
            .filter { it.isSupported(family) }
            .take(maxCount)
            .map { it.id }

    fun resolveAcActions(
        configured: List<String>,
        family: AcProtocolFamily,
        maxCount: Int = 6,
    ): List<AcWidgetAction> {
        val valid = configured
            .mapNotNull { id -> AcWidgetAction.fromId(id)?.takeIf { it.isSupported(family) } }
            .distinct()
        return valid.ifEmpty {
            AcWidgetAction.entries.filter { it.isSupported(family) }.take(maxCount)
        }
    }

    fun defaultButtonsForIr(
        signals: List<IrSignal>,
        category: DeviceCategory,
        maxCount: Int = 6,
    ): List<String> {
        if (signals.isEmpty() || maxCount <= 0) return emptyList()
        val scored = signals.mapIndexed { idx, sig ->
            val key = IrPrimarySignalSelector.normalizeKey(sig.name)
            val rank = priorityForCategory(key, category)
            Triple(sig.name, rank, idx)
        }
        return scored
            .sortedWith(compareBy<Triple<String, Int, Int>> { it.second }.thenBy { it.third })
            .map { it.first }
            .distinct()
            .take(maxCount)
    }

    fun isPrimaryPowerButton(rawNameOrActionId: String): Boolean {
        if (rawNameOrActionId == AcWidgetAction.POWER.id) return true
        val k = IrPrimarySignalSelector.normalizeKey(rawNameOrActionId)
        return k in setOf("power", "pwr", "on_off", "power_toggle", "power_on", "pwr_on", "on")
    }

    private fun priorityForCategory(key: String, category: DeviceCategory): Int {
        if (key in setOf("power", "pwr", "on_off", "power_toggle", "power_on", "pwr_on", "on")) return 0
        return when (category) {
            DeviceCategory.FAN -> when {
                key.contains("speed") || key.contains("fan") -> 1
                key.contains("swing") || key.contains("osc") -> 2
                key.contains("mode") || key.contains("breeze") -> 3
                key.contains("cool") || key.contains("mist") -> 4
                key.contains("timer") -> 5
                key.contains("ion") -> 6
                key.contains("sleep") -> 7
                key.contains("light") -> 8
                else -> 20
            }
            DeviceCategory.TV -> when {
                key == "mute" -> 1
                key in setOf("vol_up", "vol_plus", "volume_up") -> 2
                key in setOf("vol_dn", "vol_down", "vol_minus", "volume_down") -> 3
                key in setOf("ch_up", "ch_plus", "ch_next") -> 4
                key in setOf("ch_dn", "ch_down", "ch_minus", "ch_prev") -> 5
                key in setOf("source", "input") -> 6
                key in setOf("home", "smarthub", "menu") -> 7
                else -> 20
            }
            DeviceCategory.AUDIO -> when {
                key == "mute" -> 1
                key in setOf("vol_up", "vol_plus", "volume_up") -> 2
                key in setOf("vol_dn", "vol_down", "vol_minus", "volume_down") -> 3
                key in setOf("play_pause", "play", "pause") -> 4
                key in setOf("source", "input", "bt", "bluetooth") -> 5
                key.contains("next") -> 6
                key.contains("prev") -> 7
                else -> 20
            }
            DeviceCategory.LIGHT -> when {
                key in setOf("power_off", "pwr_off", "off") -> 1
                key.contains("bright") && (key.contains("up") || key.contains("plus")) -> 2
                key.contains("bright") && (key.contains("dn") || key.contains("down") || key.contains("minus")) -> 3
                key.contains("warm") -> 4
                key.contains("cool") || key.contains("white") -> 5
                key.contains("night") || key.contains("timer") -> 6
                else -> 20
            }
            else -> when {
                key in setOf("power_off", "pwr_off", "off") -> 1
                key == "mute" -> 2
                key.contains("mode") || key.contains("source") -> 3
                else -> 20
            }
        }
    }
}

object RemotePadWidgetStore {
    private const val PREFS_NAME = "remote_pad_widget_prefs"
    private const val KEY_PREFIX = "pad_cfg_"
    private const val KEY_PENDING_PIN = "pending_pin_request"
    private const val KEY_AUTO_PIN_PREFIX = "auto_pin_ts_"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun save(context: Context, appWidgetId: Int, config: RemotePadWidgetConfig) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("$KEY_PREFIX$appWidgetId", json.encodeToString(RemotePadWidgetConfig.serializer(), config))
            .apply()
    }

    fun load(context: Context, appWidgetId: Int): RemotePadWidgetConfig? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString("$KEY_PREFIX$appWidgetId", null) ?: return null
        return runCatching { json.decodeFromString(RemotePadWidgetConfig.serializer(), raw) }.getOrNull()
    }

    fun delete(context: Context, appWidgetId: Int) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove("$KEY_PREFIX$appWidgetId")
            .remove("$KEY_AUTO_PIN_PREFIX$appWidgetId")
            .apply()
    }

    fun markRecentAutoPin(
        context: Context,
        appWidgetId: Int,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong("$KEY_AUTO_PIN_PREFIX$appWidgetId", nowMs).apply()
    }

    fun consumeRecentAutoPin(
        context: Context,
        appWidgetId: Int,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = RemotePadWidgetLogic.RECENT_AUTO_PIN_TTL_MS,
    ): Boolean {
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = "$KEY_AUTO_PIN_PREFIX$appWidgetId"
        val ts = prefs.getLong(key, -1L)
        if (ts < 0L) return false
        prefs.edit().remove(key).apply()
        val age = nowMs - ts
        return age in 0L..ttlMs
    }

    fun savePendingPin(context: Context, request: PendingPinWidgetRequest) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_PENDING_PIN, json.encodeToString(PendingPinWidgetRequest.serializer(), request))
            .apply()
    }

    fun loadPendingPin(context: Context): PendingPinWidgetRequest? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_PIN, null) ?: return null
        return runCatching { json.decodeFromString(PendingPinWidgetRequest.serializer(), raw) }.getOrNull()
    }

    fun clearPendingPin(context: Context, expectedToken: String? = null) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (expectedToken != null) {
            val current = loadPendingPin(context)
            if (current != null && current.token != expectedToken) return
        }
        prefs.edit().remove(KEY_PENDING_PIN).apply()
    }

    fun consumePendingPinForNewWidget(
        context: Context,
        appWidgetId: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): RemotePadWidgetConfig? {
        val pending = loadPendingPin(context) ?: return null
        val resolved = RemotePadWidgetLogic.resolvePendingPinForNewWidget(pending, appWidgetId, nowMs)
        if (resolved != null) {
            save(context, appWidgetId, resolved)
            markRecentAutoPin(context, appWidgetId, nowMs)
            clearPendingPin(context, expectedToken = pending.token)
            HomeScreenWidgetPinHelper.notifyPinConfirmed(pending.token, appWidgetId)
        } else if (nowMs - pending.createdAtMs > RemotePadWidgetLogic.PENDING_PIN_TTL_MS) {
            clearPendingPin(context, expectedToken = pending.token)
        }
        return resolved
    }
}

class RemotePadWidgetProvider : AppWidgetProvider() {

    private data class PadSlotViews(
        val containerId: Int,
        val iconId: Int,
        val labelId: Int,
    )

    private data class PadButtonSpec(
        val key: String,
        val label: String,
        val iconRes: Int,
        val bgRes: Int,
        val labelColor: Int,
        val openFobKey: String? = null,
        val handoffItemId: String? = null,
    )

    private val row1Slots = listOf(
        PadSlotViews(R.id.pad_btn_0, R.id.pad_icon_0, R.id.pad_label_0),
        PadSlotViews(R.id.pad_btn_1, R.id.pad_icon_1, R.id.pad_label_1),
        PadSlotViews(R.id.pad_btn_2, R.id.pad_icon_2, R.id.pad_label_2),
        PadSlotViews(R.id.pad_btn_3, R.id.pad_icon_3, R.id.pad_label_3),
    )
    private val row1Gaps = listOf(R.id.pad_gap_01, R.id.pad_gap_12, R.id.pad_gap_23)
    private val row2Slots = listOf(
        PadSlotViews(R.id.pad_btn_4, R.id.pad_icon_4, R.id.pad_label_4),
        PadSlotViews(R.id.pad_btn_5, R.id.pad_icon_5, R.id.pad_label_5),
        PadSlotViews(R.id.pad_btn_6, R.id.pad_icon_6, R.id.pad_label_6),
        PadSlotViews(R.id.pad_btn_7, R.id.pad_icon_7, R.id.pad_label_7),
    )
    private val row2Gaps = listOf(R.id.pad_gap_45, R.id.pad_gap_56, R.id.pad_gap_67)

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        HomeScreenWidgetPinHelper.onProviderWidgetsUpdated(
            ComponentName(context.applicationContext, RemotePadWidgetProvider::class.java),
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

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        for (id in appWidgetIds) {
            RemotePadWidgetStore.delete(context, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        // Only standard AppWidgetProvider lifecycle broadcasts are handled on this exported receiver.
        // Interactive button taps and pin-completion callbacks route through the non-exported WidgetActionReceiver.
        super.onReceive(context, intent)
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
        val itemsById = allItems.associateBy { it.id }
        val shells = app.libraryRepository.subGhzShells.value
        val customTemplates = app.libraryRepository.subGhzTemplates.value.filterNot { it.builtIn }
        val (groups, _) = SubGhzGroupEngine.buildGroups(allItems, shells, customTemplates)
        val groupsByKey = groups.associateBy { it.groupKey }
        val nfcState = app.nfcController.state.value

        for (widgetId in appWidgetIds) {
            val cfg = RemotePadWidgetStore.load(context, widgetId)
                ?: RemotePadWidgetStore.consumePendingPinForNewWidget(context, widgetId)
            val opts = appWidgetManager.getAppWidgetOptions(widgetId)
            val minWidthDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 220)
            val minHeightDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 100)

            val views = buildWidgetViews(
                context = context,
                app = app,
                widgetId = widgetId,
                cfg = cfg,
                itemsById = itemsById,
                groupsByKey = groupsByKey,
                nfcState = nfcState,
                minWidthDp = minWidthDp,
                minHeightDp = minHeightDp,
                attachClickHandlers = true,
            )
            appWidgetManager.updateAppWidget(widgetId, views)
        }
    }

    private suspend fun buildWidgetViews(
        context: Context,
        app: FlipperRemoteApp,
        widgetId: Int,
        cfg: RemotePadWidgetConfig?,
        itemsById: Map<String, SavedItem>,
        groupsByKey: Map<String, SubGhzRemoteGroup>,
        nfcState: PhoneNfcState,
        minWidthDp: Int,
        minHeightDp: Int,
        attachClickHandlers: Boolean,
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_remote_pad)
        val configPi = if (attachClickHandlers) buildConfigurePendingIntent(context, widgetId) else null
        if (configPi != null) {
            views.setOnClickPendingIntent(R.id.pad_config_btn, configPi)
        }

        if (cfg != null && cfg.isFob) {
            val group = groupsByKey[cfg.fobKey]
            if (group == null) {
                return bindUnconfigured(context, views, configPi)
            }
            return bindSubGhzFobViews(
                context = context,
                views = views,
                widgetId = widgetId,
                group = group,
                configuredButtons = cfg.buttons,
                minWidthDp = minWidthDp,
                minHeightDp = minHeightDp,
                attachClickHandlers = attachClickHandlers,
            )
        }

        val item = cfg?.itemId?.takeIf { it.isNotBlank() }?.let { itemsById[it] }
            ?: return bindUnconfigured(context, views, configPi)

        val badgeBitmap = item.imagePath?.let {
            ItemImageStore.decodeRoundedSquareBitmap(it, sizePx = 88, cornerRadiusPx = 18f)
        }
        if (badgeBitmap != null) {
            views.setImageViewBitmap(R.id.pad_badge, badgeBitmap)
        } else {
            views.setImageViewResource(R.id.pad_badge, item.category.drawableRes())
        }
        views.setTextViewText(R.id.pad_title, RemoteDisplayFormat.displayTitle(item.title, item.category))
        if (attachClickHandlers) {
            views.setOnClickPendingIntent(
                R.id.pad_header_open,
                buildOpenItemPendingIntent(context, widgetId, item.id),
            )
        }

        val resolvedButtons: List<PadButtonSpec> = when (item.kind) {
            ItemKind.IR -> {
                val content = app.libraryRepository.readContent(item).orEmpty()
                val acFamily = item.acFamily ?: StatefulAcEncoder.parseStatefulFamily(content)
                if (acFamily != null) {
                    val st = item.lastAcState
                    val statusText = when {
                        st == null -> acFamily.displayName
                        st.power -> {
                            val modeLabel = AcMode.entries.firstOrNull { it.name == st.mode }?.label ?: "Cool"
                            val tempText = if (st.tempHalf) "${st.tempC}.5°" else "${st.tempC}°"
                            "$modeLabel $tempText"
                        }
                        else -> "Off"
                    }
                    views.setTextViewText(R.id.pad_status, statusText)
                    views.setTextColor(R.id.pad_status, COLOR_ACCENT_AMBER)
                    views.setViewVisibility(R.id.pad_status, View.VISIBLE)
                    RemotePadWidgetLogic.resolveAcActions(cfg.buttons, acFamily, 6)
                        .map { specForIrButton(it.id, it.label) }
                } else {
                    views.setViewVisibility(R.id.pad_status, View.GONE)
                    val signals = IrFileCodec.parse(content)
                    val availableNames = signals.map { it.name }.toSet()
                    val chosen = cfg.buttons.filter { it in availableNames }
                        .ifEmpty { RemotePadWidgetLogic.defaultButtonsForIr(signals, item.category, 6) }
                    chosen.map { name -> specForIrButton(name, formatRemoteKeyLabel(name)) }
                }
            }

            ItemKind.NFC -> {
                val isActiveRoot =
                    (nfcState is PhoneNfcState.EmulatingRootUid && nfcState.card.id == item.id) ||
                        app.nfcController.activeRootOverrideCardId() == item.id
                val isActiveHce = nfcState is PhoneNfcState.EmulatingHce && nfcState.card.id == item.id
                when {
                    isActiveRoot -> {
                        views.setTextViewText(R.id.pad_status, "Root UID")
                        views.setTextColor(R.id.pad_status, COLOR_ACCENT_AMBER)
                        views.setViewVisibility(R.id.pad_status, View.VISIBLE)
                        listOf(
                            PadButtonSpec(
                                key = ACTION_KEY_NFC_TOGGLE,
                                label = "Stop",
                                iconRes = R.drawable.ic_widget_nfc_root,
                                bgRes = R.drawable.widget_pad_btn_primary,
                                labelColor = COLOR_ACCENT_AMBER,
                            ),
                        )
                    }
                    isActiveHce -> {
                        views.setTextViewText(R.id.pad_status, "Broadcasting")
                        views.setTextColor(R.id.pad_status, COLOR_ACCENT_TEAL)
                        views.setViewVisibility(R.id.pad_status, View.VISIBLE)
                        listOf(
                            PadButtonSpec(
                                key = ACTION_KEY_NFC_TOGGLE,
                                label = "Stop",
                                iconRes = R.drawable.ic_widget_nfc_active,
                                bgRes = R.drawable.widget_pad_btn_active,
                                labelColor = COLOR_ACCENT_TEAL,
                            ),
                        )
                    }
                    else -> {
                        views.setViewVisibility(R.id.pad_status, View.GONE)
                        listOf(
                            PadButtonSpec(
                                key = ACTION_KEY_NFC_TOGGLE,
                                label = "Broadcast",
                                iconRes = R.drawable.ic_widget_nfc,
                                bgRes = R.drawable.widget_pad_btn,
                                labelColor = COLOR_LABEL_LIGHT,
                            ),
                        )
                    }
                }
            }

            ItemKind.RFID, ItemKind.SUB_GHZ, ItemKind.I_BUTTON -> {
                views.setViewVisibility(R.id.pad_status, View.GONE)
                listOf(
                    PadButtonSpec(
                        key = ACTION_KEY_FLIPPER_HANDOFF,
                        label = "Open in Flipper",
                        iconRes = if (item.kind == ItemKind.RFID) R.drawable.ic_widget_nfc else R.drawable.ic_widget_btn,
                        bgRes = R.drawable.widget_pad_btn_primary,
                        labelColor = COLOR_ACCENT_AMBER,
                        handoffItemId = item.id,
                    ),
                )
            }
        }

        if (resolvedButtons.isEmpty()) {
            views.setViewVisibility(R.id.pad_empty, View.VISIBLE)
            views.setViewVisibility(R.id.pad_row_1, View.GONE)
            views.setViewVisibility(R.id.pad_row_2, View.GONE)
            if (configPi != null) {
                views.setOnClickPendingIntent(R.id.pad_empty, configPi)
            }
            return views
        }

        applyButtonGrid(
            context = context,
            views = views,
            widgetId = widgetId,
            targetItemId = item.id,
            targetFobKey = null,
            resolvedButtons = resolvedButtons,
            minWidthDp = minWidthDp,
            minHeightDp = minHeightDp,
            attachClickHandlers = attachClickHandlers,
        )
        return views
    }

    private fun bindSubGhzFobViews(
        context: Context,
        views: RemoteViews,
        widgetId: Int,
        group: SubGhzRemoteGroup,
        configuredButtons: List<String>,
        minWidthDp: Int,
        minHeightDp: Int,
        attachClickHandlers: Boolean,
    ): RemoteViews {
        val badgeBitmap = group.imagePath?.let {
            ItemImageStore.decodeRoundedSquareBitmap(it, sizePx = 88, cornerRadiusPx = 18f)
        }
        if (badgeBitmap != null) {
            views.setImageViewBitmap(R.id.pad_badge, badgeBitmap)
        } else {
            views.setImageViewResource(R.id.pad_badge, DeviceCategory.FLIPPER_KEYS.drawableRes())
        }
        views.setTextViewText(R.id.pad_title, RemoteDisplayFormat.displayTitle(group.displayName, group.category))
        views.setViewVisibility(R.id.pad_status, View.GONE)
        if (attachClickHandlers) {
            views.setOnClickPendingIntent(
                R.id.pad_header_open,
                buildOpenFobPendingIntent(context, widgetId, group.groupKey),
            )
        }

        val resolvedButtons: List<PadButtonSpec> = if (group.buttons.isEmpty()) {
            listOf(
                PadButtonSpec(
                    key = ACTION_KEY_OPEN_FOB,
                    label = "Open fob",
                    iconRes = R.drawable.ic_widget_btn,
                    bgRes = R.drawable.widget_pad_btn_primary,
                    labelColor = COLOR_ACCENT_AMBER,
                    openFobKey = group.groupKey,
                ),
            )
        } else {
            val byId = group.buttons.associateBy { it.item.id }
            val chosen = configuredButtons
                .mapNotNull { key -> byId[key.removePrefix(SUB_ITEM_KEY_PREFIX)] }
                .ifEmpty { group.buttons.take(6) }
            chosen.mapIndexed { index, btn ->
                val isFirst = index == 0
                PadButtonSpec(
                    key = "$SUB_ITEM_KEY_PREFIX${btn.item.id}",
                    label = btn.label,
                    iconRes = iconDrawableForKey(btn.label),
                    bgRes = if (isFirst) R.drawable.widget_pad_btn_primary else R.drawable.widget_pad_btn,
                    labelColor = if (isFirst) COLOR_ACCENT_AMBER else COLOR_LABEL_MUTED,
                    handoffItemId = btn.item.id,
                )
            }
        }

        applyButtonGrid(
            context = context,
            views = views,
            widgetId = widgetId,
            targetItemId = "",
            targetFobKey = group.groupKey,
            resolvedButtons = resolvedButtons,
            minWidthDp = minWidthDp,
            minHeightDp = minHeightDp,
            attachClickHandlers = attachClickHandlers,
        )
        return views
    }

    private fun bindUnconfigured(
        context: Context,
        views: RemoteViews,
        configPi: PendingIntent?,
    ): RemoteViews {
        views.setImageViewResource(R.id.pad_badge, R.drawable.ic_cat_remote)
        views.setTextViewText(R.id.pad_title, context.getString(R.string.widget_remote_pad_name))
        views.setViewVisibility(R.id.pad_status, View.GONE)
        views.setViewVisibility(R.id.pad_empty, View.VISIBLE)
        views.setViewVisibility(R.id.pad_row_1, View.GONE)
        views.setViewVisibility(R.id.pad_row_2, View.GONE)
        if (configPi != null) {
            views.setOnClickPendingIntent(R.id.pad_header_open, configPi)
            views.setOnClickPendingIntent(R.id.pad_empty, configPi)
        }
        return views
    }

    private fun specForIrButton(key: String, label: String): PadButtonSpec {
        val isPower = RemotePadWidgetLogic.isPrimaryPowerButton(key)
        return PadButtonSpec(
            key = key,
            label = label,
            iconRes = iconDrawableForKey(key),
            bgRes = if (isPower) R.drawable.widget_pad_btn_primary else R.drawable.widget_pad_btn,
            labelColor = if (isPower) COLOR_ACCENT_AMBER else COLOR_LABEL_MUTED,
        )
    }

    private fun applyButtonGrid(
        context: Context,
        views: RemoteViews,
        widgetId: Int,
        targetItemId: String,
        targetFobKey: String?,
        resolvedButtons: List<PadButtonSpec>,
        minWidthDp: Int,
        minHeightDp: Int,
        attachClickHandlers: Boolean,
    ) {
        val grid = RemotePadWidgetLogic.resolveGrid(
            minWidthDp = minWidthDp,
            minHeightDp = minHeightDp,
            buttonCount = resolvedButtons.size,
        )
        val effectiveHeightDp = if (minHeightDp > 0) minHeightDp else 100
        val showLabels = effectiveHeightDp >= 64
        val shown = resolvedButtons.take(grid.maxButtons)
        val row1 = shown.take(grid.columns)
        val row2 = if (grid.rows >= 2) shown.drop(grid.columns).take(grid.columns) else emptyList()

        views.setViewVisibility(R.id.pad_empty, View.GONE)
        views.setViewVisibility(R.id.pad_row_1, View.VISIBLE)
        views.setViewVisibility(R.id.pad_row_2, if (row2.isNotEmpty()) View.VISIBLE else View.GONE)

        bindButtonRow(
            context = context,
            views = views,
            widgetId = widgetId,
            targetItemId = targetItemId,
            targetFobKey = targetFobKey,
            slots = row1Slots,
            gapIds = row1Gaps,
            entries = row1,
            showLabels = showLabels,
            slotOffset = 0,
            attachClickHandlers = attachClickHandlers,
        )
        bindButtonRow(
            context = context,
            views = views,
            widgetId = widgetId,
            targetItemId = targetItemId,
            targetFobKey = targetFobKey,
            slots = row2Slots,
            gapIds = row2Gaps,
            entries = row2,
            showLabels = showLabels,
            slotOffset = 4,
            attachClickHandlers = attachClickHandlers,
        )
    }

    private fun bindButtonRow(
        context: Context,
        views: RemoteViews,
        widgetId: Int,
        targetItemId: String,
        targetFobKey: String?,
        slots: List<PadSlotViews>,
        gapIds: List<Int>,
        entries: List<PadButtonSpec>,
        showLabels: Boolean,
        slotOffset: Int,
        attachClickHandlers: Boolean,
    ) {
        slots.forEachIndexed { idx, slot ->
            val entry = entries.getOrNull(idx)
            if (entry == null) {
                views.setViewVisibility(slot.containerId, View.GONE)
            } else {
                views.setViewVisibility(slot.containerId, View.VISIBLE)
                views.setInt(slot.containerId, "setBackgroundResource", entry.bgRes)
                views.setImageViewResource(slot.iconId, entry.iconRes)
                views.setTextViewText(slot.labelId, entry.label)
                views.setTextColor(slot.labelId, entry.labelColor)
                views.setViewVisibility(slot.labelId, if (showLabels) View.VISIBLE else View.GONE)
                views.setContentDescription(slot.containerId, entry.label)

                if (attachClickHandlers) {
                    val pi = when {
                        !entry.openFobKey.isNullOrBlank() ->
                            buildOpenFobPendingIntent(context, widgetId, entry.openFobKey)
                        !entry.handoffItemId.isNullOrBlank() ->
                            buildHandoffItemPendingIntent(
                                context = context,
                                requestCode = padButtonRequestCode(widgetId, slotOffset, idx),
                                itemId = entry.handoffItemId,
                            )
                        else -> {
                            val clickIntent = Intent(context, WidgetActionReceiver::class.java).apply {
                                action = ACTION_PAD_BUTTON
                                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                                putExtra(EXTRA_ITEM_ID, targetItemId)
                                if (!targetFobKey.isNullOrBlank()) {
                                    putExtra(EXTRA_FOB_KEY, targetFobKey)
                                }
                                putExtra(EXTRA_BUTTON_KEY, entry.key)
                            }
                            PendingIntent.getBroadcast(
                                context,
                                padButtonRequestCode(widgetId, slotOffset, idx),
                                clickIntent,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                            )
                        }
                    }
                    views.setOnClickPendingIntent(slot.containerId, pi)
                }
            }
        }
        gapIds.forEachIndexed { idx, gapId ->
            views.setViewVisibility(gapId, if (idx + 1 < entries.size) View.VISIBLE else View.GONE)
        }
    }

    private fun iconDrawableForKey(rawNameOrActionId: String): Int {
        when (AcWidgetAction.fromId(rawNameOrActionId)) {
            AcWidgetAction.POWER -> return R.drawable.ic_widget_power_on
            AcWidgetAction.TEMP_DOWN -> return R.drawable.ic_widget_minus
            AcWidgetAction.TEMP_UP -> return R.drawable.ic_widget_plus
            AcWidgetAction.MODE -> return R.drawable.ic_widget_mode
            AcWidgetAction.FAN -> return R.drawable.ic_widget_fan
            AcWidgetAction.SWING_V -> return R.drawable.ic_widget_swing
            AcWidgetAction.TURBO -> return R.drawable.ic_widget_turbo
            AcWidgetAction.ECO -> return R.drawable.ic_widget_eco
            null -> Unit
        }
        val k = IrPrimarySignalSelector.normalizeKey(rawNameOrActionId)
        return when {
            k in setOf("power", "pwr", "on_off", "power_toggle", "power_on", "pwr_on", "on") -> R.drawable.ic_widget_power_on
            k in setOf("power_off", "pwr_off", "off") -> R.drawable.ic_widget_power
            k.contains("speed") -> R.drawable.ic_widget_speed
            k.contains("swing") || k.contains("osc") -> R.drawable.ic_widget_swing
            k.contains("cool") || k.contains("cold") || k.contains("ice") -> R.drawable.ic_widget_cool
            k.contains("ion") || k.contains("anion") || k.contains("plasma") -> R.drawable.ic_widget_ion
            k.contains("mode") || k.contains("breeze") || k.contains("natural") -> R.drawable.ic_widget_mode
            k.contains("fan") || k.contains("wind") || k.contains("air") -> R.drawable.ic_widget_fan
            k.contains("timer") || k.contains("clock") -> R.drawable.ic_widget_timer
            k.contains("sleep") || k.contains("night") -> R.drawable.ic_widget_sleep
            k.contains("light") || k.contains("led") || k.contains("lamp") || k.contains("bright") -> R.drawable.ic_widget_light
            k.contains("eco") -> R.drawable.ic_widget_eco
            k.contains("turbo") || k.contains("boost") -> R.drawable.ic_widget_turbo
            k.contains("mute") || k.contains("silent") -> R.drawable.ic_widget_mute
            k.contains("vol") && (k.contains("up") || k.contains("plus")) -> R.drawable.ic_widget_plus
            k.contains("vol") && (k.contains("dn") || k.contains("down") || k.contains("minus")) -> R.drawable.ic_widget_minus
            k.contains("ch") && (k.contains("up") || k.contains("plus") || k.contains("next")) -> R.drawable.ic_widget_up
            k.contains("ch") && (k.contains("dn") || k.contains("down") || k.contains("minus") || k.contains("prev")) -> R.drawable.ic_widget_down
            k.contains("source") || k.contains("input") || k.contains("hdmi") || k.contains("aux") -> R.drawable.ic_widget_source
            k.contains("home") || k.contains("smart") -> R.drawable.ic_widget_home
            k.contains("play") || k.contains("pause") -> R.drawable.ic_widget_play
            else -> R.drawable.ic_widget_btn
        }
    }

    private fun buildOpenItemPendingIntent(context: Context, widgetId: Int, itemId: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = QuickIrWidgetProvider.ACTION_OPEN_FROM_WIDGET
            putExtra(QuickIrWidgetProvider.EXTRA_OPEN_ITEM_ID, itemId)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        return PendingIntent.getActivity(
            context,
            openRemoteRequestCode(widgetId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildOpenFobPendingIntent(context: Context, widgetId: Int, fobKey: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = QuickIrWidgetProvider.ACTION_OPEN_FROM_WIDGET
            putExtra(QuickIrWidgetProvider.EXTRA_OPEN_FOB_KEY, fobKey)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        return PendingIntent.getActivity(
            context,
            openRemoteRequestCode(widgetId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildHandoffItemPendingIntent(
        context: Context,
        requestCode: Int,
        itemId: String,
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = QuickIrWidgetProvider.ACTION_HANDOFF_FROM_WIDGET
            putExtra(QuickIrWidgetProvider.EXTRA_HANDOFF_ITEM_ID, itemId)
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

    private fun buildConfigurePendingIntent(context: Context, widgetId: Int): PendingIntent {
        val intent = Intent(context, RemotePadWidgetConfigActivity::class.java).apply {
            action = AppWidgetManager.ACTION_APPWIDGET_CONFIGURE
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            putExtra(EXTRA_EXPLICIT_RECONFIGURE, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return PendingIntent.getActivity(
            context,
            configureRequestCode(widgetId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val ACTION_PAD_BUTTON = "com.ez.flipperremote.ACTION_PAD_BUTTON"
        const val ACTION_WIDGET_PINNED = "com.ez.flipperremote.ACTION_WIDGET_PINNED"
        const val EXTRA_ITEM_ID = "extra_pad_item_id"
        const val EXTRA_FOB_KEY = "extra_pad_fob_key"
        const val EXTRA_BUTTON_KEY = "extra_pad_button_key"
        const val EXTRA_PIN_TOKEN = "extra_pad_pin_token"
        const val EXTRA_EXPLICIT_RECONFIGURE = "extra_pad_explicit_reconfigure"
        const val ACTION_KEY_NFC_TOGGLE = "ITEM:NFC_TOGGLE"
        const val ACTION_KEY_FLIPPER_HANDOFF = "ITEM:FLIPPER_HANDOFF"
        const val ACTION_KEY_OPEN_FOB = "FOB:OPEN"
        const val SUB_ITEM_KEY_PREFIX = "SUB:"
        internal const val REQUEST_CODE_OPEN_BASE = 0x200000
        internal const val REQUEST_CODE_BUTTON_BASE = 0x280000
        internal const val REQUEST_CODE_PIN_CALLBACK_BASE = 0x2C0000
        private const val COLOR_ACCENT_AMBER = 0xFFFFA547.toInt()
        private const val COLOR_ACCENT_TEAL = 0xFF4DD6C5.toInt()
        private const val COLOR_LABEL_LIGHT = 0xFFECEFF4.toInt()
        private const val COLOR_LABEL_MUTED = 0xFFC2CBD6.toInt()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            .reportingStorageFailures { Log.w("RemotePadWidget", "Could not save widget state", it) }

        internal fun openRemoteRequestCode(widgetId: Int): Int =
            REQUEST_CODE_OPEN_BASE + widgetId * 32 + 1

        internal fun configureRequestCode(widgetId: Int): Int =
            REQUEST_CODE_OPEN_BASE + widgetId * 32 + 2

        internal fun padButtonRequestCode(widgetId: Int, slotOffset: Int, idx: Int): Int =
            REQUEST_CODE_BUTTON_BASE + widgetId * 32 + slotOffset + idx + 1

        internal fun pinCallbackRequestCode(token: String): Int =
            REQUEST_CODE_PIN_CALLBACK_BASE + (token.hashCode() and 0xFFFF)

        fun handleWidgetPinned(
            context: Context,
            widgetId: Int,
            itemId: String,
            fobKey: String?,
            token: String?,
            onComplete: () -> Unit,
        ) {
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID ||
                (itemId.isBlank() && fobKey.isNullOrBlank())
            ) {
                onComplete()
                return
            }
            val appCtx = context.applicationContext
            val config = RemotePadWidgetConfig(
                itemId = itemId,
                buttons = emptyList(),
                fobKey = fobKey?.takeIf { it.isNotBlank() },
            )
            scope.launch {
                try {
                    RemotePadWidgetStore.save(appCtx, widgetId, config)
                    RemotePadWidgetStore.markRecentAutoPin(appCtx, widgetId)
                    RemotePadWidgetStore.clearPendingPin(appCtx, expectedToken = token)
                    val manager = AppWidgetManager.getInstance(appCtx)
                    RemotePadWidgetProvider().renderWidgets(appCtx, manager, intArrayOf(widgetId))
                    HomeScreenWidgetPinHelper.notifyPinConfirmed(token, widgetId)
                } finally {
                    onComplete()
                }
            }
        }

        fun handlePadAction(
            context: Context,
            widgetId: Int,
            itemId: String,
            fobKey: String?,
            buttonKey: String,
            onComplete: () -> Unit,
        ) {
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID || buttonKey.isBlank()) {
                onComplete()
                return
            }
            scope.launch {
                try {
                    val cfg = RemotePadWidgetStore.load(context, widgetId) ?: return@launch
                    val app = context.applicationContext as? FlipperRemoteApp ?: return@launch
                    if (cfg.isFob) {
                        if (cfg.fobKey != fobKey || !buttonKey.startsWith(SUB_ITEM_KEY_PREFIX)) {
                            return@launch
                        }
                        val memberItemId = buttonKey.removePrefix(SUB_ITEM_KEY_PREFIX)
                        if (app.libraryRepository.items.value.isEmpty()) {
                            app.libraryRepository.reload()
                        }
                        val target = app.libraryRepository.items.value.firstOrNull { it.id == memberItemId }
                            ?: return@launch
                        QuickIrWidgetProvider.executeFlipperHandoffWidgetAction(context, app, target)
                        return@launch
                    }

                    if (itemId.isBlank() || cfg.itemId != itemId) return@launch
                    if (app.libraryRepository.items.value.isEmpty()) {
                        app.libraryRepository.reload()
                    }
                    val item = app.libraryRepository.items.value.firstOrNull { it.id == itemId } ?: return@launch
                    when (buttonKey) {
                        ACTION_KEY_NFC_TOGGLE -> {
                            NfcBroadcastService.startWidgetNfcToggle(context, item.id)
                            return@launch
                        }
                        ACTION_KEY_FLIPPER_HANDOFF -> {
                            QuickIrWidgetProvider.executeFlipperHandoffWidgetAction(context, app, item)
                            return@launch
                        }
                    }

                    val content = app.libraryRepository.readContent(item) ?: return@launch
                    val acFamily = item.acFamily ?: StatefulAcEncoder.parseStatefulFamily(content)

                    val acAction = AcWidgetAction.fromId(buttonKey)
                    if (acFamily != null && acAction != null) {
                        if (!acAction.isSupported(acFamily)) return@launch
                        QuickIrWidgetProvider.widgetAcBlastMutex.withLock {
                            val latest = app.libraryRepository.items.value.firstOrNull { it.id == itemId } ?: item
                            val prev = latest.lastAcState?.toAcState() ?: AcState(power = false)
                            val next = acAction.apply(prev, acFamily).clampedFor(acFamily)
                            val burst = StatefulAcEncoder.encodeTransition(acFamily, prev, next)
                            val cue = when (acAction) {
                                AcWidgetAction.POWER -> HapticCue.PRIMARY_KEY
                                AcWidgetAction.TEMP_DOWN, AcWidgetAction.TEMP_UP -> HapticCue.TICK
                                else -> HapticCue.KEY_TAP
                            }
                            app.irTransmitter.transmitBurstDirect(burst, haptic = true, cue = cue).fold(
                                onSuccess = {
                                    app.libraryRepository.setLastAcState(latest.id, PersistedAcState.from(next))
                                    updateAllWidgetsNow(context)
                                    QuickIrWidgetProvider.updateAllWidgetsNow(context)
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
                        return@launch
                    }

                    val signals = IrFileCodec.parse(content)
                    val sig = signals.firstOrNull { it.name == buttonKey }
                        ?: signals.firstOrNull { it.name.equals(buttonKey, ignoreCase = true) }
                        ?: return@launch
                    app.irTransmitter.transmitOnce(sig, haptic = true).onFailure { err ->
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context.applicationContext,
                                err.message ?: "IR transmit failed",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                } finally {
                    onComplete()
                }
            }
        }

        suspend fun updateAllWidgetsNow(context: Context, widgetId: Int? = null) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            val ids = if (widgetId != null) {
                intArrayOf(widgetId)
            } else {
                manager.getAppWidgetIds(ComponentName(appCtx, RemotePadWidgetProvider::class.java))
            }
            if (ids.isEmpty()) return
            RemotePadWidgetProvider().renderWidgets(appCtx, manager, ids)
        }

        fun requestUpdate(context: Context, widgetId: Int? = null) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            val ids = if (widgetId != null) {
                intArrayOf(widgetId)
            } else {
                manager.getAppWidgetIds(ComponentName(appCtx, RemotePadWidgetProvider::class.java))
            }
            if (ids.isEmpty()) return
            scope.launch {
                RemotePadWidgetProvider().renderWidgets(appCtx, manager, ids)
            }
        }

        suspend fun requestPinWidget(
            context: Context,
            onTokenIssued: ((String) -> Unit)? = null,
        ): WidgetPinOutcome {
            val appCtx = context.applicationContext
            val provider = ComponentName(appCtx, RemotePadWidgetProvider::class.java)
            return HomeScreenWidgetPinHelper.requestPinWidget(
                context = appCtx,
                provider = provider,
                onBeforeLaunch = { _, _ -> RemotePadWidgetStore.clearPendingPin(appCtx) },
                onTokenIssued = onTokenIssued,
            )
        }

        suspend fun requestPinWidgetForItem(
            context: Context,
            item: SavedItem,
            onTokenIssued: ((String) -> Unit)? = null,
        ): WidgetPinOutcome {
            val widgetOutcome = requestPinWidgetForTarget(
                context = context,
                itemId = item.id,
                fobKey = null,
                onTokenIssued = onTokenIssued,
            )
            if (widgetOutcome != WidgetPinOutcome.UNSUPPORTED) return widgetOutcome
            return HomeScreenWidgetPinHelper.requestPinShortcutFallback(
                context = context,
                stableTargetKey = "item:${item.id}",
                label = RemoteDisplayFormat.displayTitle(item.title, item.category),
                category = item.category,
                imagePath = item.imagePath,
                itemId = item.id,
                onTokenIssued = onTokenIssued,
            )
        }

        suspend fun requestPinWidgetForSubGhzGroup(
            context: Context,
            group: SubGhzRemoteGroup,
            onTokenIssued: ((String) -> Unit)? = null,
        ): WidgetPinOutcome {
            val widgetOutcome = requestPinWidgetForTarget(
                context = context,
                itemId = "",
                fobKey = group.groupKey,
                onTokenIssued = onTokenIssued,
            )
            if (widgetOutcome != WidgetPinOutcome.UNSUPPORTED) return widgetOutcome
            return HomeScreenWidgetPinHelper.requestPinShortcutFallback(
                context = context,
                stableTargetKey = "fob:${group.groupKey}",
                label = RemoteDisplayFormat.displayTitle(group.displayName, group.category),
                category = group.category,
                imagePath = group.imagePath,
                fobKey = group.groupKey,
                onTokenIssued = onTokenIssued,
            )
        }

        private suspend fun requestPinWidgetForTarget(
            context: Context,
            itemId: String,
            fobKey: String?,
            onTokenIssued: ((String) -> Unit)? = null,
        ): WidgetPinOutcome {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            if (!manager.isRequestPinAppWidgetSupported) return WidgetPinOutcome.UNSUPPORTED
            if (HomeScreenWidgetPinHelper.detectLauncherFamily(appCtx) == HomeLauncherFamily.HYPEROS_MIUI &&
                HomeScreenWidgetPinHelper.checkMiuiShortcutPermission(appCtx) == MiuiShortcutPermissionState.DENIED
            ) {
                return WidgetPinOutcome.PERMISSION_REQUIRED
            }
            val provider = ComponentName(appCtx, RemotePadWidgetProvider::class.java)

            val previewViews = withContext(Dispatchers.IO) {
                runCatching {
                    val app = appCtx as? FlipperRemoteApp ?: return@runCatching null
                    if (app.libraryRepository.items.value.isEmpty()) {
                        app.libraryRepository.reload()
                    }
                    val allItems = app.libraryRepository.items.value
                    val itemsById = allItems.associateBy { it.id }
                    val shells = app.libraryRepository.subGhzShells.value
                    val customTemplates = app.libraryRepository.subGhzTemplates.value.filterNot { it.builtIn }
                    val (groups, _) = SubGhzGroupEngine.buildGroups(allItems, shells, customTemplates)
                    val groupsByKey = groups.associateBy { it.groupKey }
                    RemotePadWidgetProvider().buildWidgetViews(
                        context = appCtx,
                        app = app,
                        widgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                        cfg = RemotePadWidgetConfig(itemId = itemId, buttons = emptyList(), fobKey = fobKey),
                        itemsById = itemsById,
                        groupsByKey = groupsByKey,
                        nfcState = app.nfcController.state.value,
                        minWidthDp = 220,
                        minHeightDp = 100,
                        attachClickHandlers = false,
                    )
                }.getOrNull()
            }

            val extras = previewViews?.let { preview ->
                Bundle().apply {
                    putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview)
                }
            }

            return HomeScreenWidgetPinHelper.requestPinWidget(
                context = appCtx,
                provider = provider,
                previewExtras = extras,
                buildCallbackIntent = { token ->
                    Intent(appCtx, WidgetActionReceiver::class.java).apply {
                        action = ACTION_WIDGET_PINNED
                        putExtra(EXTRA_ITEM_ID, itemId)
                        if (!fobKey.isNullOrBlank()) {
                            putExtra(EXTRA_FOB_KEY, fobKey)
                        }
                        putExtra(EXTRA_PIN_TOKEN, token)
                    }
                },
                requestCodeForToken = ::pinCallbackRequestCode,
                onBeforeLaunch = { token, existingIds ->
                    RemotePadWidgetStore.savePendingPin(
                        appCtx,
                        PendingPinWidgetRequest(
                            token = token,
                            itemId = itemId,
                            fobKey = fobKey,
                            existingWidgetIds = existingIds,
                            createdAtMs = System.currentTimeMillis(),
                        ),
                    )
                },
                onCleanup = { token ->
                    RemotePadWidgetStore.clearPendingPin(appCtx, expectedToken = token)
                },
                onTokenIssued = onTokenIssued,
            )
        }
    }
}
