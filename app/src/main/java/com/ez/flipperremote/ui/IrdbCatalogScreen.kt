package com.ez.flipperremote.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.catalog.IrdbRemoteEntry
import com.ez.flipperremote.recovery.IrScanProtocol
import kotlinx.coroutines.delay

@Composable
fun IrdbCatalogScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    isCurrentRoute: Boolean = true,
) {
    val ui by viewModel.catalog.irdbUi.collectAsState()
    val query by viewModel.catalog.irdbQuery.collectAsState()
    val irTransport by viewModel.irTransportStatus.collectAsState()
    val hasIrOutput = irTransport.hasAnyReady
    val preview = ui.previewEntry

    var showSaveSheet by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showMoreCategoriesSheet by remember { mutableStateOf(false) }
    var showStaticAcPresets by remember { mutableStateOf(false) }
    var irPulseActive by remember { mutableStateOf(false) }

    LaunchedEffect(ui.previewIrPulseTick) {
        if (ui.previewIrPulseTick > 0) {
            irPulseActive = true
            delay(650L)
            irPulseActive = false
        }
    }

    val activeFilterCount = remember(
        ui.selectedSourceId,
        ui.protocolFilter,
        ui.rawOnlyFilter,
        ui.includeConverted,
        ui.cachedOnlyFilter,
        ui.dedupMirrors,
    ) {
        (if (ui.selectedSourceId != null) 1 else 0) +
            (if (ui.protocolFilter != null || ui.rawOnlyFilter) 1 else 0) +
            (if (ui.includeConverted) 1 else 0) +
            (if (ui.cachedOnlyFilter) 1 else 0) +
            (if (!ui.dedupMirrors) 1 else 0)
    }

    val hasAnyCategory = ui.selectedCategory != null || ui.selectedCategoryGroup != null
    val isBrowseLanding = preview == null && query.isBlank() && !hasAnyCategory &&
        ui.selectedBrand == null && activeFilterCount == 0

    BackHandler(
        enabled = isCurrentRoute && preview == null && (ui.selectedBrand != null || (hasAnyCategory && query.isBlank())),
    ) {
        when {
            ui.selectedBrand != null -> viewModel.catalog.selectIrdbBrand(null)
            hasAnyCategory && query.isBlank() -> {
                showStaticAcPresets = false
                viewModel.catalog.selectIrdbCategoryTile(null)
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            CatalogTopBar(
                ui = ui,
                preview = preview,
                isBrowseLanding = isBrowseLanding,
                irPulseActive = irPulseActive,
                hasIrOutput = hasIrOutput,
                activeFilterCount = activeFilterCount,
                onOpenSettings = viewModel::openSettings,
                onBackClick = {
                    when {
                        preview != null -> viewModel.catalog.closeIrdbPreview()
                        ui.selectedBrand != null -> viewModel.catalog.selectIrdbBrand(null)
                        hasAnyCategory && query.isBlank() -> {
                            showStaticAcPresets = false
                            viewModel.catalog.selectIrdbCategoryTile(null)
                        }
                        else -> onBack()
                    }
                },
                onOpenFilters = { showFilterSheet = true },
            )
        },
    ) { padding ->
        if (preview != null) {
            CatalogPreviewContent(
                ui = ui,
                preview = preview,
                viewModel = viewModel,
                onOpenSave = { showSaveSheet = true },
                onBrowseBrandStaticAc = { brand ->
                    viewModel.catalog.closeIrdbPreview()
                    showStaticAcPresets = true
                    viewModel.catalog.selectIrdbCategoryTile("ACs", null, "ACs")
                    viewModel.catalog.setIrdbQuery(brand)
                },
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        } else {
            CatalogBrowseAndResultsBody(
                ui = ui,
                query = query,
                hasAnyCategory = hasAnyCategory,
                isBrowseLanding = isBrowseLanding,
                hasIrOutput = hasIrOutput,
                activeFilterCount = activeFilterCount,
                showStaticAcPresets = showStaticAcPresets,
                onToggleStaticAc = { showStaticAcPresets = !showStaticAcPresets },
                onResetStaticAc = { showStaticAcPresets = false },
                onOpenFilters = { showFilterSheet = true },
                onOpenMoreCategories = { showMoreCategoriesSheet = true },
                viewModel = viewModel,
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        }
    }

    if (showSaveSheet && preview != null) {
        val cleanDefaultName = remember(preview.uniqueKey) {
            CatalogPresetLabel.defaultSaveName(preview)
        }
        SaveRemoteBottomSheet(
            defaultName = cleanDefaultName,
            defaultPin = true,
            presetRoomCount = viewModel.presetRooms.size,
            presetRoomAt = { viewModel.presetRooms[it] },
            onDismiss = { showSaveSheet = false },
            onSave = { name, room, pin ->
                showSaveSheet = false
                viewModel.catalog.savePreviewedIrdbRemote(pin = pin, sendToFlipper = false, customName = name, room = room)
            },
        )
    }

    if (showFilterSheet) {
        CatalogFilterBottomSheet(
            ui = ui,
            onDismiss = { showFilterSheet = false },
            onSelectSource = viewModel.catalog::selectIrdbSource,
            onSelectProtocol = viewModel.catalog::setIrdbProtocolFilter,
            onSetDedup = viewModel.catalog::setIrdbDedupMirrors,
            onSetCachedOnly = viewModel.catalog::setIrdbCachedOnly,
            onSetIncludeConverted = viewModel.catalog::setIrdbIncludeConverted,
            onDownloadCategoryPack = { cat ->
                showFilterSheet = false
                viewModel.catalog.downloadIrdbCategoryPack(cat)
            },
            onReset = {
                showFilterSheet = false
                viewModel.catalog.clearIrdbFilters()
            },
        )
    }

    if (showMoreCategoriesSheet) {
        MoreCategoriesBottomSheet(
            categoryCount = ui.categories.size,
            categoryAt = { ui.categories[it] },
            includeConverted = ui.includeConverted,
            onDismiss = { showMoreCategoriesSheet = false },
            onSelectCategory = { cat ->
                showMoreCategoriesSheet = false
                showStaticAcPresets = false
                viewModel.catalog.selectIrdbCategoryTile(cat, null, cat)
            },
        )
    }
}

@Composable
private fun CatalogTopBar(
    ui: IrdbUiState,
    preview: IrdbRemoteEntry?,
    isBrowseLanding: Boolean,
    irPulseActive: Boolean,
    hasIrOutput: Boolean,
    activeFilterCount: Int,
    onBackClick: () -> Unit,
    onOpenFilters: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    AppTopBar(
        title = if (preview != null) {
            if (preview.isStatefulAcPreset) preview.brand else "${preview.brand} · ${CatalogPresetLabel.displayModel(preview)}"
        } else {
            "Find remote"
        },
        subtitle = when {
            preview != null -> if (preview.isStatefulAcPreset) "Thermostat · Offline" else "${preview.sourceName} · ${preview.category}"
            isBrowseLanding -> "${RemoteDisplayFormat.formatCount(ui.totalCount)} presets"
            else -> "${RemoteDisplayFormat.formatCount(ui.totalMatchedCount)} match${if (ui.totalMatchedCount == 1) "" else "es"}"
        },
        onBack = onBackClick,
        actions = {
            if (preview != null) {
                IrStatusBeacon(
                    active = irPulseActive,
                    hasIrOutput = hasIrOutput,
                    onOpenSettings = onOpenSettings,
                )
            } else {
                IconButton(onClick = onOpenFilters) {
                    Box {
                        Icon(AppIcons.Tune, contentDescription = "Filters")
                        if (activeFilterCount > 0) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                                modifier = Modifier.align(Alignment.TopEnd).size(15.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text("$activeFilterCount", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun CatalogBrowseAndResultsBody(
    ui: IrdbUiState,
    query: String,
    hasAnyCategory: Boolean,
    isBrowseLanding: Boolean,
    hasIrOutput: Boolean,
    activeFilterCount: Int,
    showStaticAcPresets: Boolean,
    onToggleStaticAc: () -> Unit,
    onResetStaticAc: () -> Unit,
    onOpenFilters: () -> Unit,
    onOpenMoreCategories: () -> Unit,
    viewModel: MainViewModel,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        if (ui.loading) AppLinearProgress()

        ui.packProgress?.let { progress ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Caching ${progress.category}: ${progress.completed}/${progress.total}", style = MaterialTheme.typography.labelSmall)
                    AppLinearProgress(
                        progress = if (progress.total > 0) progress.completed.toFloat() / progress.total else 0f,
                    )
                }
                TextButton(onClick = viewModel.catalog::cancelIrdbPackDownload) { Text("Cancel") }
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = viewModel.catalog::setIrdbQuery,
            placeholder = { Text("Brand, model, or NEC:00") },
            leadingIcon = { Icon(AppIcons.Search, contentDescription = null) },
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = { viewModel.catalog.setIrdbQuery("") }) {
                        Icon(AppIcons.Close, contentDescription = "Clear search")
                    }
                }
            } else {
                null
            },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        )

        ui.parsedQuery.warning?.let { warning ->
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
            ) {
                Text(warning, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }

        val hasActiveChips = hasAnyCategory || ui.selectedBrand != null || ui.parsedQuery.normalizedChip != null ||
            activeFilterCount > 0 || (ui.excludedConvertedCount > 0 && query.isNotBlank())
        if (hasActiveChips) {
            CatalogActiveChipsRow(
                ui = ui,
                query = query,
                onClearCategory = { onResetStaticAc(); viewModel.catalog.selectIrdbCategoryTile(null) },
                onClearBrand = { viewModel.catalog.selectIrdbBrand(null) },
                onOpenFilters = onOpenFilters,
                onClearProtocol = { viewModel.catalog.setIrdbProtocolFilter(null, false) },
                onClearCachedOnly = { viewModel.catalog.setIrdbCachedOnly(false) },
                onIncludeConverted = { viewModel.catalog.setIrdbIncludeConverted(true) },
            )
        }

        when {
            isBrowseLanding -> CatalogCategoryLanding(
                ui = ui,
                onSelectTile = { cat, group, label -> onResetStaticAc(); viewModel.catalog.selectIrdbCategoryTile(cat, group, label) },
                onOpenMoreCategories = onOpenMoreCategories,
                onScanCodes = viewModel.matchRecovery::openRecoveryFromCatalogContext,
                modifier = Modifier.weight(1f),
            )

            query.isBlank() && ui.selectedBrand == null && ui.protocolFilter == null && !ui.rawOnlyFilter && ui.selectedSourceId == null && !ui.cachedOnlyFilter -> {
                when (ui.selectedCategory) {
                    "ACs" -> AcCategoryBrowseList(
                        ui = ui,
                        showStaticPresets = showStaticAcPresets,
                        onToggleStaticPresets = onToggleStaticAc,
                        onSelectEntry = viewModel.catalog::previewIrdbEntry,
                        onQuickBlast = { entry ->
                            if (hasIrOutput) {
                                viewModel.catalog.quickBlastCatalogEntry(entry)
                            } else {
                                viewModel.catalog.previewIrdbEntry(entry, autoBlastPrimary = false)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    "Fans" -> FanCategoryBrowseList(
                        ui = ui,
                        onBlastFanPrefix = { prefix ->
                            if (hasIrOutput) {
                                viewModel.catalog.blastFanPwm12PrefixQuick(prefix)
                            } else {
                                viewModel.matchRecovery.openRecoveryScanner(
                                    protocol = IrScanProtocol.FAN_PWM_12,
                                    address = prefix,
                                    sourceLabel = "FanPWM12 · 0x$prefix",
                                )
                            }
                        },
                        onOpenFanScanner = { prefix ->
                            viewModel.matchRecovery.openRecoveryScanner(
                                protocol = IrScanProtocol.FAN_PWM_12,
                                address = prefix,
                                sourceLabel = "FanPWM12 · 0x$prefix",
                            )
                        },
                        onSelectBrand = viewModel.catalog::selectIrdbBrand,
                        onSelectEntry = viewModel.catalog::previewIrdbEntry,
                        onQuickBlast = { entry ->
                            if (hasIrOutput) {
                                viewModel.catalog.quickBlastCatalogEntry(entry)
                            } else {
                                viewModel.catalog.previewIrdbEntry(entry, autoBlastPrimary = false)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    else -> BrandBrowseList(
                        ui = ui,
                        onSelectBrand = viewModel.catalog::selectIrdbBrand,
                        onScanCodes = viewModel.matchRecovery::openRecoveryFromCatalogContext,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            else -> CatalogResultsList(
                ui = ui,
                onSelectEntry = viewModel.catalog::previewIrdbEntry,
                onQuickBlast = { entry ->
                    if (entry.isStatefulAcPreset && hasIrOutput) {
                        viewModel.catalog.quickBlastCatalogEntry(entry)
                    } else {
                        viewModel.catalog.previewIrdbEntry(entry, autoBlastPrimary = hasIrOutput)
                    }
                },
                onScanCodes = viewModel.matchRecovery::openRecoveryFromCatalogContext,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CatalogActiveChipsRow(
    ui: IrdbUiState,
    query: String,
    onClearCategory: () -> Unit,
    onClearBrand: () -> Unit,
    onOpenFilters: () -> Unit,
    onClearProtocol: () -> Unit,
    onClearCachedOnly: () -> Unit,
    onIncludeConverted: () -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ui.selectedCategoryLabel?.let { lbl ->
            item(key = "chip_cat") {
                AppChip(label = lbl, selected = true, trailingIcon = AppIcons.Close, trailingContentDescription = "Clear", onClick = onClearCategory)
            }
        }
        ui.selectedBrand?.let { br ->
            item(key = "chip_brand") {
                AppChip(label = br, selected = true, trailingIcon = AppIcons.Close, trailingContentDescription = "Clear", onClick = onClearBrand)
            }
        }
        ui.parsedQuery.normalizedChip?.let { norm ->
            item(key = "chip_norm") { AppChip(label = norm, selected = true, onClick = onOpenFilters) }
        }
        if (ui.protocolFilter != null || ui.rawOnlyFilter) {
            item(key = "chip_proto") {
                AppChip(
                    label = if (ui.rawOnlyFilter) "Raw only" else ui.protocolFilter!!,
                    selected = true,
                    trailingIcon = AppIcons.Close,
                    trailingContentDescription = "Clear",
                    onClick = onClearProtocol,
                )
            }
        }
        if (ui.cachedOnlyFilter) {
            item(key = "chip_cached") {
                AppChip(label = "Offline cached", selected = true, trailingIcon = AppIcons.Close, trailingContentDescription = "Clear", onClick = onClearCachedOnly)
            }
        }
        if (ui.excludedConvertedCount > 0 && !ui.includeConverted && query.isNotBlank()) {
            item(key = "chip_conv") {
                AppChip(label = "Show ${RemoteDisplayFormat.formatCount(ui.excludedConvertedCount)} Converted", onClick = onIncludeConverted)
            }
        }
    }
}
