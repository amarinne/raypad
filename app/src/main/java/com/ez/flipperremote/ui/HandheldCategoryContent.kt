package com.ez.flipperremote.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ez.flipperremote.ir.GroupedRemoteLayout
import com.ez.flipperremote.ir.IrSignal

internal data class TvSlotLayout(
    val primaryPower: IrSignal?,
    val secondaryPowerOff: IrSignal?,
    val slot2: IrSignal?,
    val slot3: IrSignal?,
    val slot4: IrSignal?,
    val slot5FallbackInfo: IrSignal?,
    val slot6: IrSignal?,
    val centerQuick: IrSignal?,
    val bottomLeftFallbackExit: IrSignal?,
    val mute: IrSignal?,
)

internal fun resolveTvSlots(grouped: GroupedRemoteLayout, extraCount: Int): TvSlotLayout {
    val used = HashSet<IrSignal>()
    fun pick(vararg candidates: IrSignal?): IrSignal? {
        for (c in candidates) {
            if (c != null && used.add(c)) return c
        }
        return null
    }
    val primaryPower = pick(grouped.power, grouped.powerOff)
    val secondaryPowerOff = if (grouped.power != null) grouped.powerOff?.takeIf { it !in used } else null
    val slot2 = pick(grouped.source, secondaryPowerOff)
    val slot3 = pick(grouped.menu, grouped.info)
    val slot4 = pick(grouped.home, grouped.exit)
    val slot5FallbackInfo = if (!grouped.hasNumpad) pick(grouped.info) else null
    val slot6 = pick(grouped.back, grouped.exit)
    val mute = pick(grouped.mute)
    val centerQuick = if (grouped.hasChRocker && grouped.hasVolRocker) {
        pick(grouped.playPause, grouped.exit, grouped.info)
    } else {
        null
    }
    val bottomLeftFallbackExit = if (extraCount <= 0) pick(grouped.exit) else null
    return TvSlotLayout(
        primaryPower = primaryPower,
        secondaryPowerOff = secondaryPowerOff,
        slot2 = slot2,
        slot3 = slot3,
        slot4 = slot4,
        slot5FallbackInfo = slot5FallbackInfo,
        slot6 = slot6,
        centerQuick = centerQuick,
        bottomLeftFallbackExit = bottomLeftFallbackExit,
        mute = mute,
    )
}

@Composable
internal fun TvHandheldContent(
    grouped: GroupedRemoteLayout,
    extraCount: Int,
    onOpenExtras: () -> Unit,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    var showNumpad by remember { mutableStateOf(false) }
    val slots = remember(grouped, extraCount) { resolveTvSlots(grouped, extraCount) }

    TvTopCluster(
        grouped = grouped,
        slots = slots,
        showNumpad = showNumpad,
        onToggleNumpad = { showNumpad = !showNumpad },
        onStartHold = onStartHold,
        onStopHold = onStopHold,
    )

    AnimatedContent(
        targetState = showNumpad && grouped.hasNumpad,
        transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
        label = "tv_center_stage",
        modifier = Modifier.fillMaxWidth(),
    ) { numpadActive ->
        if (numpadActive) {
            TvNumpadDeck(
                digits = grouped.digits,
                dashKey = grouped.dashKey,
                preChKey = grouped.preChKey,
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
        } else if (grouped.hasNavPad) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularDPadWheel(
                    up = grouped.up!!,
                    down = grouped.down!!,
                    left = grouped.left!!,
                    right = grouped.right!!,
                    ok = grouped.ok,
                    onStartHold = onStartHold,
                    onStopHold = onStopHold,
                )
            }
        } else if (grouped.remaining.isNotEmpty()) {
            BalancedSignalGrid(
                signals = grouped.remaining.take(6),
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
        }
    }

    TvBottomRockers(
        grouped = grouped,
        slots = slots,
        extraCount = extraCount,
        onOpenExtras = onOpenExtras,
        onStartHold = onStartHold,
        onStopHold = onStopHold,
    )
}

@Composable
private fun TvTopCluster(
    grouped: GroupedRemoteLayout,
    slots: TvSlotLayout,
    showNumpad: Boolean,
    onToggleNumpad: () -> Unit,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            slots.primaryPower?.let { sig ->
                HardwareCircleKey(
                    icon = AppIcons.PowerSettingsNew,
                    label = if (sig == grouped.powerOff) formatRemoteKeyLabel(sig.name) else "Power",
                    key = sig,
                    accentOrange = true,
                    onStartHold = { onStartHold(sig) },
                    onStopHold = onStopHold,
                )
            } ?: Spacer(Modifier.size(64.dp))

            val slot2 = slots.slot2
            OptionalCircleKey(
                signal = slot2,
                icon = if (slot2 != null && slot2 == slots.secondaryPowerOff) AppIcons.PowerSettingsNew else AppIcons.Input,
                placeholderLabel = "Source",
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )

            val slot3 = slots.slot3
            OptionalCircleKey(
                signal = slot3,
                icon = if (slot3 != null && slot3 != grouped.menu) AppIcons.Info else AppIcons.Menu,
                placeholderLabel = "Menu",
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val slot4 = slots.slot4
            OptionalCircleKey(
                signal = slot4,
                icon = if (slot4 != null && slot4 != grouped.home) AppIcons.Close else AppIcons.Home,
                placeholderLabel = "Home",
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )

            if (grouped.hasNumpad) {
                ToggleCircleKey(
                    icon = AppIcons.Dialpad,
                    label = if (showNumpad) "Pad" else "123",
                    active = showNumpad,
                    onClick = onToggleNumpad,
                )
            } else {
                OptionalCircleKey(
                    signal = slots.slot5FallbackInfo,
                    icon = if (slots.slot5FallbackInfo != null) AppIcons.Info else AppIcons.Dialpad,
                    placeholderLabel = "123",
                    onStartHold = onStartHold,
                    onStopHold = onStopHold,
                )
            }

            OptionalCircleKey(
                signal = slots.slot6,
                icon = AppIcons.ArrowBack,
                placeholderLabel = "Back",
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
        }
    }
}

@Composable
private fun TvBottomRockers(
    grouped: GroupedRemoteLayout,
    slots: TvSlotLayout,
    extraCount: Int,
    onOpenExtras: () -> Unit,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (grouped.hasChRocker || grouped.hasVolRocker) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(36.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (grouped.hasChRocker) {
                    VerticalPillRocker(
                        label = "CH",
                        upIcon = AppIcons.KeyboardArrowUp,
                        downIcon = AppIcons.KeyboardArrowDown,
                        up = grouped.chUp!!,
                        down = grouped.chDown!!,
                        onStartHold = onStartHold,
                        onStopHold = onStopHold,
                    )
                }
                if (grouped.hasVolRocker) {
                    VerticalPillRocker(
                        label = "VOL",
                        upIcon = AppIcons.Add,
                        downIcon = AppIcons.Remove,
                        up = grouped.volUp!!,
                        down = grouped.volDown!!,
                        onStartHold = onStartHold,
                        onStopHold = onStopHold,
                    )
                }
            }
        }

        val centerQuick = slots.centerQuick
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.Top,
        ) {
            if (extraCount > 0) {
                ToggleCircleKey(
                    icon = AppIcons.MoreHoriz,
                    label = "More",
                    active = false,
                    badgeCount = extraCount,
                    onClick = onOpenExtras,
                )
            } else if (slots.bottomLeftFallbackExit != null) {
                val exitSig = slots.bottomLeftFallbackExit
                HardwareCircleKey(
                    icon = AppIcons.Close,
                    label = formatRemoteKeyLabel(exitSig.name),
                    key = exitSig,
                    onStartHold = { onStartHold(exitSig) },
                    onStopHold = onStopHold,
                )
            } else {
                Spacer(Modifier.size(76.dp))
            }

            if (centerQuick != null) {
                HardwareCircleKey(
                    icon = iconForSignal(centerQuick.name),
                    label = formatRemoteKeyLabel(centerQuick.name),
                    key = centerQuick,
                    size = 60.dp,
                    onStartHold = { onStartHold(centerQuick) },
                    onStopHold = onStopHold,
                )
            }

            if (slots.mute != null) {
                HardwareCircleKey(
                    icon = AppIcons.VolumeOff,
                    label = "Mute",
                    key = slots.mute,
                    onStartHold = { onStartHold(slots.mute) },
                    onStopHold = onStopHold,
                )
            } else {
                Spacer(Modifier.size(76.dp))
            }
        }
    }
}

@Composable
internal fun FanHandheldContent(
    grouped: GroupedRemoteLayout,
    orderedKeys: List<IrSignal>,
    extraCount: Int,
    onOpenExtras: () -> Unit,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    val heroPower = grouped.power ?: grouped.powerOff
    val heroPowerLabel = if (heroPower != null && heroPower == grouped.powerOff) formatRemoteKeyLabel(heroPower.name) else null

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (grouped.hasSpeedRocker) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                HoldableHardwareSurface(
                    signal = grouped.speedDown!!,
                    shape = RoundedCornerShape(topStart = 36.dp, bottomStart = 36.dp, topEnd = 16.dp, bottomEnd = 16.dp),
                    modifier = Modifier.weight(1f).height(70.dp),
                    onStartHold = onStartHold,
                    onStopHold = onStopHold,
                ) {
                    Icon(AppIcons.Remove, contentDescription = null, modifier = Modifier.size(28.dp))
                }
                if (heroPower != null) {
                    HeroPowerHaloKey(
                        signal = heroPower,
                        label = heroPowerLabel,
                        onStartHold = onStartHold,
                        onStopHold = onStopHold,
                    )
                }
                HoldableHardwareSurface(
                    signal = grouped.speedUp!!,
                    shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp, topEnd = 36.dp, bottomEnd = 36.dp),
                    modifier = Modifier.weight(1f).height(70.dp),
                    onStartHold = onStartHold,
                    onStopHold = onStopHold,
                ) {
                    Icon(AppIcons.Add, contentDescription = null, modifier = Modifier.size(28.dp))
                }
            }
        } else {
            HeroPowerDeck(
                power = grouped.power,
                powerOff = grouped.powerOff,
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
        }
    }

    Spacer(Modifier.height(18.dp))

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BalancedSignalGrid(
            signals = orderedKeys.take(9),
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )
        if (extraCount > 0) {
            MoreKeysWideButton(count = extraCount, onClick = onOpenExtras)
        }
    }
}

@Composable
internal fun AudioHandheldContent(
    grouped: GroupedRemoteLayout,
    extraCount: Int,
    onOpenExtras: () -> Unit,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        grouped.power?.let { sig ->
            HardwareCircleKey(
                icon = AppIcons.PowerSettingsNew,
                label = "Power",
                key = sig,
                accentOrange = true,
                onStartHold = { onStartHold(sig) },
                onStopHold = onStopHold,
            )
        }
        grouped.powerOff?.let { sig ->
            HardwareCircleKey(
                icon = AppIcons.PowerSettingsNew,
                label = formatRemoteKeyLabel(sig.name),
                key = sig,
                accentOrange = grouped.power == null,
                onStartHold = { onStartHold(sig) },
                onStopHold = onStopHold,
            )
        }
        grouped.source?.let { sig ->
            HardwareCircleKey(
                icon = AppIcons.Input,
                label = formatRemoteKeyLabel(sig.name),
                key = sig,
                onStartHold = { onStartHold(sig) },
                onStopHold = onStopHold,
            )
        }
        grouped.mute?.let { sig ->
            HardwareCircleKey(
                icon = AppIcons.VolumeOff,
                label = "Mute",
                key = sig,
                onStartHold = { onStartHold(sig) },
                onStopHold = onStopHold,
            )
        }
    }

    Spacer(Modifier.height(16.dp))

    if (grouped.hasVolRocker) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HoldableHardwareSurface(
                signal = grouped.volDown!!,
                shape = RoundedCornerShape(topStart = 32.dp, bottomStart = 32.dp, topEnd = 16.dp, bottomEnd = 16.dp),
                modifier = Modifier.weight(1f).height(68.dp),
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(AppIcons.Remove, contentDescription = null, modifier = Modifier.size(24.dp))
                    Text("VOL", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }
            }
            HoldableHardwareSurface(
                signal = grouped.volUp!!,
                shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp, topEnd = 32.dp, bottomEnd = 32.dp),
                modifier = Modifier.weight(1f).height(68.dp),
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("VOL", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    Icon(AppIcons.Add, contentDescription = null, modifier = Modifier.size(24.dp))
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    if (grouped.hasMediaBar) {
        val mediaKeys = listOfNotNull(grouped.prevTrack, grouped.playPause, grouped.stop, grouped.nextTrack)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            mediaKeys.forEach { sig ->
                HardwareGridKey(
                    signal = sig,
                    height = 60.dp,
                    modifier = Modifier.weight(1f),
                    onStartHold = onStartHold,
                    onStopHold = onStopHold,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BalancedSignalGrid(
            signals = grouped.remaining.take(8),
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )
        if (extraCount > 0) {
            MoreKeysWideButton(count = extraCount, onClick = onOpenExtras)
        }
    }
}

@Composable
internal fun LightHandheldContent(
    grouped: GroupedRemoteLayout,
    extraCount: Int,
    onOpenExtras: () -> Unit,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    HeroPowerDeck(
        power = grouped.power,
        powerOff = grouped.powerOff,
        onStartHold = onStartHold,
        onStopHold = onStopHold,
    )

    if (grouped.hasBrightRocker) {
        Spacer(Modifier.height(16.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HoldableHardwareSurface(
                signal = grouped.brightDown!!,
                shape = RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp, topEnd = 16.dp, bottomEnd = 16.dp),
                modifier = Modifier.weight(1f).height(64.dp),
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(AppIcons.BrightnessLow, contentDescription = null, modifier = Modifier.size(22.dp))
                    Text("Dim", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            }
            HoldableHardwareSurface(
                signal = grouped.brightUp!!,
                shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp, topEnd = 28.dp, bottomEnd = 28.dp),
                modifier = Modifier.weight(1f).height(64.dp),
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(AppIcons.BrightnessHigh, contentDescription = null, modifier = Modifier.size(22.dp))
                    Text("Bright", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BalancedSignalGrid(
            signals = grouped.remaining,
            useColorSwatches = true,
            onStartHold = onStartHold,
            onStopHold = onStopHold,
        )
        if (extraCount > 0) {
            MoreKeysWideButton(count = extraCount, onClick = onOpenExtras)
        }
    }
}

@Composable
internal fun GenericHandheldContent(
    grouped: GroupedRemoteLayout,
    extraCount: Int,
    onOpenExtras: () -> Unit,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    val topCluster = listOfNotNull(grouped.power, grouped.powerOff, grouped.source, grouped.mute)
    if (topCluster.size == 1 && (grouped.power != null || grouped.powerOff != null)) {
        val hero = topCluster.first()
        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
            HeroPowerHaloKey(
                signal = hero,
                label = if (grouped.power == null) formatRemoteKeyLabel(hero.name) else null,
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
        }
    } else if (topCluster.isNotEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            topCluster.forEach { sig ->
                HardwareCircleKey(
                    icon = iconForSignal(sig.name),
                    label = formatRemoteKeyLabel(sig.name),
                    key = sig,
                    accentOrange = sig == grouped.power,
                    onStartHold = { onStartHold(sig) },
                    onStopHold = onStopHold,
                )
            }
        }
    }

    if (grouped.hasVolRocker || grouped.hasChRocker) {
        Spacer(Modifier.height(14.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            if (grouped.hasChRocker) {
                VerticalPillRocker(
                    label = "CH",
                    upIcon = AppIcons.KeyboardArrowUp,
                    downIcon = AppIcons.KeyboardArrowDown,
                    up = grouped.chUp!!,
                    down = grouped.chDown!!,
                    onStartHold = onStartHold,
                    onStopHold = onStopHold,
                )
            }
            if (grouped.hasVolRocker) {
                VerticalPillRocker(
                    label = "VOL",
                    upIcon = AppIcons.Add,
                    downIcon = AppIcons.Remove,
                    up = grouped.volUp!!,
                    down = grouped.volDown!!,
                    onStartHold = onStartHold,
                    onStopHold = onStopHold,
                )
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    val rest = buildList {
        grouped.menu?.let(::add)
        grouped.home?.let(::add)
        grouped.back?.let(::add)
        grouped.exit?.let(::add)
        grouped.info?.let(::add)
        addAll(grouped.remaining)
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BalancedSignalGrid(signals = rest, onStartHold = onStartHold, onStopHold = onStopHold)
        if (extraCount > 0) {
            MoreKeysWideButton(count = extraCount, onClick = onOpenExtras)
        }
    }
}

@Composable
private fun HeroPowerDeck(
    power: IrSignal?,
    powerOff: IrSignal?,
    onStartHold: (IrSignal) -> Unit,
    onStopHold: () -> Unit,
) {
    if (power != null && powerOff != null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HeroPowerHaloKey(
                signal = power,
                label = formatRemoteKeyLabel(power.name),
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
            HardwareCircleKey(
                icon = AppIcons.PowerSettingsNew,
                label = formatRemoteKeyLabel(powerOff.name),
                key = powerOff,
                size = 72.dp,
                onStartHold = { onStartHold(powerOff) },
                onStopHold = onStopHold,
            )
        }
    } else if (power != null || powerOff != null) {
        val hero = power ?: powerOff!!
        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
            HeroPowerHaloKey(
                signal = hero,
                label = if (hero == powerOff) formatRemoteKeyLabel(hero.name) else null,
                onStartHold = onStartHold,
                onStopHold = onStopHold,
            )
        }
    }
}
