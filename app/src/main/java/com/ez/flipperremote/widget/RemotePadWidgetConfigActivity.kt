package com.ez.flipperremote.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.FlipperRemoteApp
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.StatefulAcEncoder
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.SavedItem
import com.ez.flipperremote.subghz.SubGhzGroupEngine
import com.ez.flipperremote.subghz.SubGhzRemoteGroup
import com.ez.flipperremote.ui.AppChip
import com.ez.flipperremote.ui.AppIcons
import com.ez.flipperremote.ui.AppTopBar
import com.ez.flipperremote.ui.HeroPanel
import com.ez.flipperremote.ui.ItemAvatarBadge
import com.ez.flipperremote.ui.RemoteDisplayFormat
import com.ez.flipperremote.ui.SectionHeading
import com.ez.flipperremote.ui.SegmentedRowSurface
import com.ez.flipperremote.ui.formatRemoteKeyLabel
import com.ez.flipperremote.ui.theme.FlipperRemoteTheme
import com.ez.flipperremote.ui.theme.applyEdgeToEdgeTheme
import com.ez.flipperremote.ui.theme.isSystemDarkConfiguration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class RemotePadWidgetConfigActivity : ComponentActivity() {
    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as FlipperRemoteApp
        applyEdgeToEdgeTheme(
            darkTheme = app.themePreferences.mode.value.resolveDarkTheme(isSystemDarkConfiguration()),
        )
        setResult(RESULT_CANCELED)

        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        val isExplicitReconfigure =
            intent?.getBooleanExtra(RemotePadWidgetProvider.EXTRA_EXPLICIT_RECONFIGURE, false) == true
        val savedConfig = RemotePadWidgetStore.load(this, appWidgetId)
        val pendingPin = if (savedConfig == null) RemotePadWidgetStore.loadPendingPin(this) else null
        val resolvedPending = RemotePadWidgetLogic.resolvePendingPinForNewWidget(
            pending = pendingPin,
            widgetId = appWidgetId,
            nowMs = System.currentTimeMillis(),
        )
        val wasRecentlyAutoPinned = if (!isExplicitReconfigure && savedConfig != null) {
            RemotePadWidgetStore.consumeRecentAutoPin(this, appWidgetId)
        } else {
            false
        }
        val autoCompleteConfig = when {
            !RemotePadWidgetLogic.shouldAutoCompletePinnedWidgetConfig(
                explicitReconfigure = isExplicitReconfigure,
                hasResolvedPendingPin = resolvedPending != null,
                hasSavedConfig = savedConfig != null,
                wasRecentlyAutoPinned = wasRecentlyAutoPinned,
            ) -> null
            resolvedPending != null -> resolvedPending
            else -> savedConfig
        }
        if (autoCompleteConfig != null) {
            RemotePadWidgetStore.save(this, appWidgetId, autoCompleteConfig)
            if (pendingPin != null && resolvedPending != null) {
                RemotePadWidgetStore.clearPendingPin(this, expectedToken = pendingPin.token)
                HomeScreenWidgetPinHelper.notifyPinConfirmed(pendingPin.token, appWidgetId)
            }
            RemotePadWidgetProvider.requestUpdate(this, appWidgetId)
            val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            setResult(RESULT_OK, result)
            finish()
            return
        }
        if (resolvedPending != null && pendingPin != null) {
            RemotePadWidgetStore.clearPendingPin(this, expectedToken = pendingPin.token)
        }
        val existingConfig = savedConfig ?: resolvedPending

        setContent {
            val themeMode by app.themePreferences.mode.collectAsState()
            FlipperRemoteTheme(themeMode = themeMode) {
                RemotePadConfigScreen(
                    app = app,
                    existingConfig = existingConfig,
                    onCancel = { finish() },
                    onSave = { config ->
                        RemotePadWidgetStore.save(this, appWidgetId, config)
                        RemotePadWidgetProvider.requestUpdate(this, appWidgetId)
                        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                        setResult(RESULT_OK, result)
                        finish()
                    },
                )
            }
        }
    }
}

private data class ButtonOption(
    val key: String,
    val label: String,
)

private sealed interface WidgetPickerTarget {
    val targetKey: String
    val displayTitle: String
    val category: DeviceCategory
    val imagePath: String?
    val isPinned: Boolean
    val sortGroup: Int
    val meta: String

    data class Item(val item: SavedItem) : WidgetPickerTarget {
        override val targetKey: String get() = "item:${item.id}"
        override val displayTitle: String get() = RemoteDisplayFormat.displayTitle(item.title, item.category)
        override val category: DeviceCategory get() = item.category
        override val imagePath: String? get() = item.imagePath
        override val isPinned: Boolean get() = item.isPinned
        override val sortGroup: Int get() = if (item.kind == ItemKind.IR) 0 else 1
        override val meta: String
            get() = buildList {
                item.room?.let(::add)
                when (item.kind) {
                    ItemKind.IR -> {
                        if (item.acFamily != null) add(item.acFamily.displayName)
                        else if (item.buttonCount > 0) add("${item.buttonCount} keys")
                    }
                    else -> add(item.kind.label)
                }
            }.joinToString(" · ")
    }

    data class Fob(val group: SubGhzRemoteGroup) : WidgetPickerTarget {
        override val targetKey: String get() = "fob:${group.groupKey}"
        override val displayTitle: String get() = RemoteDisplayFormat.displayTitle(group.displayName, group.category)
        override val category: DeviceCategory get() = group.category
        override val imagePath: String? get() = group.imagePath
        override val isPinned: Boolean get() = group.isPinned
        override val sortGroup: Int get() = 1
        override val meta: String
            get() = buildList {
                group.room?.let(::add)
                add(group.summary)
            }.joinToString(" · ")
    }
}

private val StringListSaver = listSaver<List<String>, String>(
    save = { ArrayList(it) },
    restore = { it.toList() },
)

private fun initialTargetKey(existingConfig: RemotePadWidgetConfig?): String? = when {
    existingConfig == null -> null
    existingConfig.isFob -> "fob:${existingConfig.fobKey}"
    existingConfig.itemId.isNotBlank() -> "item:${existingConfig.itemId}"
    else -> null
}

@Composable
private fun RemotePadConfigScreen(
    app: FlipperRemoteApp,
    existingConfig: RemotePadWidgetConfig?,
    onCancel: () -> Unit,
    onSave: (RemotePadWidgetConfig) -> Unit,
) {
    val initialKey = remember(existingConfig) { initialTargetKey(existingConfig) }
    var targets by remember { mutableStateOf<List<WidgetPickerTarget>>(emptyList()) }
    var selectedTargetKey by rememberSaveable { mutableStateOf(initialKey) }
    var keysOwnerTargetKey by rememberSaveable { mutableStateOf(initialKey) }
    var hasUserEditedKeys by rememberSaveable { mutableStateOf(false) }
    var availableButtons by remember { mutableStateOf<List<ButtonOption>>(emptyList()) }
    var loadedTargetKey by remember { mutableStateOf<String?>(null) }
    var selectedKeys by rememberSaveable(stateSaver = StringListSaver) {
        mutableStateOf(existingConfig?.buttons.orEmpty())
    }
    var defaultKeys by remember { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(Unit) {
        val loadedTargets = withContext(Dispatchers.IO) {
            if (app.libraryRepository.items.value.isEmpty()) app.libraryRepository.reload()
            val allItems = app.libraryRepository.items.value
            val shells = app.libraryRepository.subGhzShells.value
            val customTemplates = app.libraryRepository.subGhzTemplates.value.filterNot { it.builtIn }
            val (groups, standaloneSubs) = SubGhzGroupEngine.buildGroups(allItems, shells, customTemplates)
            val nonSub = allItems
                .filter { it.kind != ItemKind.SUB_GHZ }
                .map { WidgetPickerTarget.Item(it) }
            val fobs = groups.map { WidgetPickerTarget.Fob(it) }
            val standaloneSubTargets = standaloneSubs.map { WidgetPickerTarget.Item(it) }
            (nonSub + fobs + standaloneSubTargets).sortedWith(
                compareBy<WidgetPickerTarget> { it.sortGroup }
                    .thenByDescending { it.isPinned }
                    .thenBy { it.displayTitle.lowercase() },
            )
        }
        targets = loadedTargets
        if (selectedTargetKey == null || loadedTargets.none { it.targetKey == selectedTargetKey }) {
            selectedTargetKey = loadedTargets.firstOrNull()?.targetKey
        }
    }

    val selectedTarget = remember(targets, selectedTargetKey) {
        targets.firstOrNull { it.targetKey == selectedTargetKey }
    }

    LaunchedEffect(selectedTarget?.targetKey) {
        val target = selectedTarget ?: return@LaunchedEffect
        val (options, defaults) = withContext(Dispatchers.IO) {
            when (target) {
                is WidgetPickerTarget.Item -> {
                    val item = target.item
                    if (item.kind != ItemKind.IR) {
                        emptyList<ButtonOption>() to emptyList()
                    } else {
                        val content = app.libraryRepository.readContent(item).orEmpty()
                        val acFamily: AcProtocolFamily? = item.acFamily ?: StatefulAcEncoder.parseStatefulFamily(content)
                        if (acFamily != null) {
                            val opts = AcWidgetAction.entries
                                .filter { it.isSupported(acFamily) }
                                .map { ButtonOption(it.id, it.label) }
                            opts to RemotePadWidgetLogic.defaultAcActions(acFamily, 6)
                        } else {
                            val signals = IrFileCodec.parse(content)
                            val opts = signals.map { ButtonOption(it.name, formatRemoteKeyLabel(it.name)) }
                                .distinctBy { it.key }
                            opts to RemotePadWidgetLogic.defaultButtonsForIr(signals, item.category, 6)
                        }
                    }
                }
                is WidgetPickerTarget.Fob -> {
                    val opts = target.group.buttons.map { btn ->
                        ButtonOption("${RemotePadWidgetProvider.SUB_ITEM_KEY_PREFIX}${btn.item.id}", btn.label)
                    }
                    opts to opts.take(6).map { it.key }
                }
            }
        }
        availableButtons = options
        defaultKeys = defaults
        val validKeySet = options.map { it.key }.toSet()
        if (keysOwnerTargetKey == target.targetKey) {
            val validSaved = selectedKeys.filter { it in validKeySet }
            selectedKeys = if (hasUserEditedKeys) validSaved else validSaved.ifEmpty { defaults }
        } else {
            keysOwnerTargetKey = target.targetKey
            hasUserEditedKeys = false
            val preserved = if (initialKey == target.targetKey) {
                existingConfig?.buttons.orEmpty().filter { it in validKeySet }
            } else {
                emptyList()
            }
            selectedKeys = preserved.ifEmpty { defaults }
        }
        loadedTargetKey = target.targetKey
    }

    val isCurrentTargetLoaded = selectedTarget != null &&
        loadedTargetKey == selectedTarget.targetKey &&
        keysOwnerTargetKey == selectedTarget.targetKey
    val canSave = isCurrentTargetLoaded && (availableButtons.isEmpty() || selectedKeys.isNotEmpty())

    Scaffold(
        topBar = {
            AppTopBar(
                title = "Remote Pad Widget",
                onBack = onCancel,
                navIcon = AppIcons.Close,
                navDescription = "Cancel",
                zeroInsets = false,
                actions = {
                    Button(
                        onClick = {
                            val target = selectedTarget ?: return@Button
                            val chosenButtons = if (availableButtons.isEmpty()) {
                                emptyList()
                            } else {
                                selectedKeys.ifEmpty { defaultKeys }.take(RemotePadWidgetLogic.MAX_BUTTONS)
                            }
                            val config = when (target) {
                                is WidgetPickerTarget.Item -> RemotePadWidgetConfig(
                                    itemId = target.item.id,
                                    buttons = chosenButtons,
                                    fobKey = null,
                                )
                                is WidgetPickerTarget.Fob -> RemotePadWidgetConfig(
                                    itemId = "",
                                    buttons = chosenButtons,
                                    fobKey = target.group.groupKey,
                                )
                            }
                            onSave(config)
                        },
                        enabled = canSave,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        modifier = Modifier.padding(end = 12.dp),
                    ) { Text("Save") }
                },
            )
        },
    ) { padding ->
        if (targets.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Save a remote or card in RayPad first.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item(key = "buttons_section") {
                if (selectedTarget != null && isCurrentTargetLoaded && availableButtons.isNotEmpty()) {
                    WidgetButtonsPickerCard(
                        selectedTitle = selectedTarget.displayTitle,
                        buttonCount = availableButtons.size,
                        optionAt = { availableButtons[it] },
                        selectedCount = selectedKeys.size,
                        selectedOrderOf = { selectedKeys.indexOf(it) },
                        onResetDefaults = {
                            hasUserEditedKeys = true
                            selectedKeys = defaultKeys
                        },
                        onToggleKey = { key, isSelected ->
                            hasUserEditedKeys = true
                            selectedKeys = when {
                                isSelected -> selectedKeys.filterNot { it == key }
                                selectedKeys.size < RemotePadWidgetLogic.MAX_BUTTONS -> selectedKeys + key
                                else -> selectedKeys
                            }
                        },
                    )
                }
            }

            item(key = "remote_picker_hdr") { SectionHeading(title = "Item", count = targets.size) }

            itemsIndexed(targets, key = { _, target -> target.targetKey }) { idx, target ->
                WidgetTargetPickerRow(
                    index = idx,
                    count = targets.size,
                    target = target,
                    isSelected = target.targetKey == selectedTargetKey,
                    onSelect = { selectedTargetKey = target.targetKey },
                )
            }

            item(key = "bottom_spacer") { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WidgetButtonsPickerCard(
    selectedTitle: String,
    buttonCount: Int,
    optionAt: (Int) -> ButtonOption,
    selectedCount: Int,
    selectedOrderOf: (String) -> Int,
    onResetDefaults: () -> Unit,
    onToggleKey: (String, Boolean) -> Unit,
) {
    HeroPanel(modifier = Modifier.padding(bottom = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "Buttons ($selectedCount/${RemotePadWidgetLogic.MAX_BUTTONS})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = selectedTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onResetDefaults) { Text("Defaults") }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            val canAdd = selectedCount < RemotePadWidgetLogic.MAX_BUTTONS
            for (i in 0 until buttonCount) {
                val opt = optionAt(i)
                val orderIndex = selectedOrderOf(opt.key)
                val isSelected = orderIndex >= 0
                AppChip(
                    label = if (isSelected) "${orderIndex + 1}. ${opt.label}" else opt.label,
                    selected = isSelected,
                    enabled = isSelected || canAdd,
                    onClick = { onToggleKey(opt.key, isSelected) },
                )
            }
        }
    }
}

@Composable
private fun WidgetTargetPickerRow(
    index: Int,
    count: Int,
    target: WidgetPickerTarget,
    isSelected: Boolean,
    onSelect: () -> Unit,
) {
    SegmentedRowSurface(
        index = index,
        count = count,
        containerColor = if (isSelected) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (isSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)) else null,
        onClick = onSelect,
    ) {
        ItemAvatarBadge(
            imagePath = target.imagePath,
            category = target.category,
            size = 36.dp,
            cornerRadius = 9.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = target.displayTitle,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (target.meta.isNotEmpty()) {
                Text(
                    text = target.meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isSelected) {
            Icon(
                imageVector = AppIcons.Check,
                contentDescription = "Selected",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
