package com.ez.flipperremote.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.ez.flipperremote.ac.AcMode
import com.ez.flipperremote.model.DeviceCategory
import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.model.PersistedAcState
import com.ez.flipperremote.model.SavedItem
import kotlinx.coroutines.delay
import java.util.Collections
import java.util.Locale

@Immutable
data class RemoteMetaLine(
    val prefixParts: List<String> = emptyList(),
    val liveLabel: String? = null,
    val liveIsOrange: Boolean = false,
    val liveIsTeal: Boolean = false,
    val suffixParts: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = prefixParts.isEmpty() && liveLabel == null && suffixParts.isEmpty()

    fun plainText(): String {
        val pSize = prefixParts.size
        val sSize = suffixParts.size
        val live = liveLabel
        if (live == null && sSize == 0) {
            if (pSize == 0) return ""
            if (pSize == 1) return prefixParts[0]
        } else if (pSize == 0 && sSize == 0) {
            return live ?: ""
        } else if (pSize == 0 && live == null && sSize == 1) {
            return suffixParts[0]
        }
        val sb = StringBuilder(48)
        for (i in 0 until pSize) {
            if (sb.isNotEmpty()) sb.append(" · ")
            sb.append(prefixParts[i])
        }
        if (live != null) {
            if (sb.isNotEmpty()) sb.append(" · ")
            sb.append(live)
        }
        for (i in 0 until sSize) {
            if (sb.isNotEmpty()) sb.append(" · ")
            sb.append(suffixParts[i])
        }
        return sb.toString()
    }
}

object RemoteDisplayFormat {
    fun displayTitle(rawTitle: String, category: DeviceCategory): String {
        val len = rawTitle.length
        if (len == 0) return rawTitle
        val buf = CharArray(len)
        var n = 0
        var prevSpace = true
        var lastSpace = -1
        for (i in 0 until len) {
            val c = rawTitle[i]
            if (c == '_' || c == '-' || c.isWhitespace()) {
                if (!prevSpace) {
                    lastSpace = n
                    buf[n++] = ' '
                    prevSpace = true
                }
            } else {
                buf[n++] = c
                prevSpace = false
            }
        }
        if (n > 0 && buf[n - 1] == ' ') {
            n--
            // Find previous space if lastSpace was the trimmed trailing space
            if (lastSpace == n) {
                lastSpace = -1
                for (i in n - 1 downTo 0) {
                    if (buf[i] == ' ') {
                        lastSpace = i
                        break
                    }
                }
            }
        }
        if (n == 0) return rawTitle
        if (lastSpace > 0) {
            val tailStart = lastSpace + 1
            val tailLen = n - tailStart
            if (matchesRedundantCategorySuffix(buf, tailStart, tailLen, category)) {
                return String(buf, 0, lastSpace)
            }
        }
        return String(buf, 0, n)
    }

    private fun matchesRedundantCategorySuffix(
        buf: CharArray,
        start: Int,
        len: Int,
        category: DeviceCategory,
    ): Boolean = when (category) {
        DeviceCategory.TV -> equalsLowerAscii(buf, start, len, "tv") || equalsLowerAscii(buf, start, len, "television")
        DeviceCategory.AC -> equalsLowerAscii(buf, start, len, "ac") || equalsLowerAscii(buf, start, len, "aircon")
        DeviceCategory.FAN -> equalsLowerAscii(buf, start, len, "fan")
        DeviceCategory.LIGHT -> equalsLowerAscii(buf, start, len, "light") || equalsLowerAscii(buf, start, len, "lamp")
        DeviceCategory.AUDIO -> equalsLowerAscii(buf, start, len, "audio") || equalsLowerAscii(buf, start, len, "speaker")
        DeviceCategory.OTHER_IR -> equalsLowerAscii(buf, start, len, "remote")
        else -> false
    }

    private fun equalsLowerAscii(buf: CharArray, start: Int, len: Int, lowerTarget: String): Boolean {
        if (len != lowerTarget.length) return false
        for (i in 0 until len) {
            val c = buf[start + i]
            val lc = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            if (lc != lowerTarget[i]) return false
        }
        return true
    }

    fun buildItemMeta(
        item: SavedItem,
        isActiveHce: Boolean = false,
        isActiveRootUid: Boolean = false,
        cleanedTitle: String = displayTitle(item.title, item.category),
    ): RemoteMetaLine {
        val roomTrim = item.room?.trim()
        val prefix = if (!roomTrim.isNullOrEmpty()) Collections.singletonList(roomTrim) else emptyList()

        when (item.kind) {
            ItemKind.IR -> {
                val acFamily = item.acFamily
                if (acFamily != null) {
                    val acState: PersistedAcState? = item.lastAcState
                    val liveText = when {
                        acState != null && acState.power -> {
                            val modeLabel = when (acState.mode) {
                                "COOL" -> AcMode.COOL.label
                                "DRY" -> AcMode.DRY.label
                                "FAN" -> AcMode.FAN.label
                                "HEAT" -> AcMode.HEAT.label
                                "AUTO" -> AcMode.AUTO.label
                                else -> AcMode.COOL.label
                            }
                            if (acState.tempHalf) "$modeLabel ${acState.tempC}.5°" else "$modeLabel ${acState.tempC}°"
                        }
                        else -> "Off"
                    }
                    return RemoteMetaLine(
                        prefixParts = prefix,
                        liveLabel = liveText,
                        liveIsOrange = acState?.power == true,
                    )
                }
                return if (prefix.isEmpty()) EMPTY_META_LINE else RemoteMetaLine(prefixParts = prefix)
            }

            ItemKind.NFC -> {
                val dot = item.subtitleDetail.indexOf('·')
                val uid = if (dot >= 0) item.subtitleDetail.substring(dot + 1).trim() else ""
                val suffix = if (uid.isNotEmpty()) Collections.singletonList(uid) else emptyList()
                return when {
                    isActiveHce -> RemoteMetaLine(
                        prefixParts = prefix,
                        liveLabel = "Broadcasting",
                        liveIsTeal = true,
                        suffixParts = suffix,
                    )
                    isActiveRootUid -> RemoteMetaLine(
                        prefixParts = prefix,
                        liveLabel = "Broadcasting",
                        liveIsOrange = true,
                        suffixParts = suffix,
                    )
                    else -> {
                        val detail = item.subtitleDetail.trim()
                        val parts = if (detail.isNotEmpty() && !detail.equals("NFC card", ignoreCase = true)) {
                            if (prefix.isEmpty()) Collections.singletonList(detail) else listOf(prefix[0], detail)
                        } else {
                            prefix
                        }
                        RemoteMetaLine(prefixParts = parts)
                    }
                }
            }

            ItemKind.SUB_GHZ, ItemKind.RFID, ItemKind.I_BUTTON -> {
                val rawSub = item.subtitleDetail
                val cleaned = if (rawSub.contains("Flipper")) {
                    rawSub.replace(" · Official Flipper", "").replace(" · Flipper", "").trim()
                } else {
                    rawSub.trim()
                }
                val suffix = if (cleaned.isNotEmpty() && !cleaned.equals(cleanedTitle, ignoreCase = true)) {
                    Collections.singletonList(cleaned)
                } else {
                    emptyList()
                }
                return RemoteMetaLine(prefixParts = prefix, suffixParts = suffix)
            }
        }
    }

    private val EMPTY_META_LINE = RemoteMetaLine()

    fun formatCount(count: Int): String {
        val negative = count < 0
        val digits = if (negative) (-count.toLong()).toString() else count.toString()
        val len = digits.length
        if (len <= 3) return if (negative) "-$digits" else digits
        val sb = StringBuilder(len + (len - 1) / 3 + if (negative) 1 else 0)
        if (negative) sb.append('-')
        val rem = len % 3
        for (i in 0 until len) {
            if (i > 0 && (i - rem) % 3 == 0) sb.append(',')
            sb.append(digits[i])
        }
        return sb.toString()
    }
}

private val DefaultRowSingleShape = RoundedCornerShape(20.dp)
private val DefaultRowTopShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 6.dp, bottomEnd = 6.dp)
private val DefaultRowBottomShape = RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 20.dp, bottomEnd = 20.dp)
private val DefaultRowMiddleShape = RoundedCornerShape(6.dp)

fun segmentedRowShape(
    index: Int,
    count: Int,
    outerRadius: Dp = 20.dp,
    innerRadius: Dp = 6.dp,
): Shape {
    if (outerRadius == 20.dp && innerRadius == 6.dp) {
        if (count <= 1) return DefaultRowSingleShape
        return when (index) {
            0 -> DefaultRowTopShape
            count - 1 -> DefaultRowBottomShape
            else -> DefaultRowMiddleShape
        }
    }
    if (count <= 1) return RoundedCornerShape(outerRadius)
    return when (index) {
        0 -> RoundedCornerShape(
            topStart = outerRadius,
            topEnd = outerRadius,
            bottomStart = innerRadius,
            bottomEnd = innerRadius,
        )
        count - 1 -> RoundedCornerShape(
            topStart = innerRadius,
            topEnd = innerRadius,
            bottomStart = outerRadius,
            bottomEnd = outerRadius,
        )
        else -> RoundedCornerShape(innerRadius)
    }
}

@Composable
fun SectionHeading(
    title: String,
    modifier: Modifier = Modifier,
    count: Int? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 6.dp, start = 2.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (count != null) {
            Text(
                text = "$count",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
        }
        Spacer(Modifier.weight(1f))
        if (trailing != null) {
            trailing()
        }
    }
}

@Composable
fun HeroPanel(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = shape,
            color = containerColor,
            border = BorderStroke(1.dp, borderColor),
            modifier = modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    } else {
        Surface(
            shape = shape,
            color = containerColor,
            border = BorderStroke(1.dp, borderColor),
            modifier = modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SegmentedRowSurface(
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    border: BorderStroke? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    accessibilityActions: List<CustomAccessibilityAction> = emptyList(),
    content: @Composable RowScope.() -> Unit,
) {
    val shape = segmentedRowShape(index, count)
    val haptic = LocalHapticFeedback.current
    val interactionModifier = if (onClick != null || onLongClick != null) {
        Modifier.combinedClickable(
            onClick = { onClick?.invoke() },
            onLongClick = if (onLongClick != null) {
                {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                }
            } else {
                null
            },
        )
    } else {
        Modifier
    }
    val semanticsModifier = if (accessibilityActions.isNotEmpty()) {
        Modifier.semantics { customActions = accessibilityActions }
    } else {
        Modifier
    }

    Surface(
        shape = shape,
        color = containerColor,
        border = border,
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .then(semanticsModifier)
            .then(interactionModifier),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
fun TransientQuickActionButton(
    icon: ImageVector = AppIcons.PowerSettingsNew,
    contentDescription: String,
    isActiveTeal: Boolean = false,
    isActiveOrange: Boolean = false,
    flashOnTap: Boolean = true,
    size: Dp = 40.dp,
    onClick: () -> Unit,
) {
    var flashTick by remember { mutableLongStateOf(0L) }
    var flashing by remember { mutableStateOf(false) }

    LaunchedEffect(flashTick) {
        if (flashTick > 0L) {
            flashing = true
            delay(300L)
            flashing = false
        }
    }

    val targetContainer = when {
        flashing -> MaterialTheme.colorScheme.primary
        isActiveTeal -> MaterialTheme.colorScheme.secondary
        isActiveOrange -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val targetContent = when {
        flashing -> MaterialTheme.colorScheme.onPrimary
        isActiveTeal -> MaterialTheme.colorScheme.onSecondary
        isActiveOrange -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val container by animateColorAsState(targetContainer, tween(160), label = "qa_bg")
    val content by animateColorAsState(targetContent, tween(160), label = "qa_fg")

    Surface(
        onClick = {
            if (flashOnTap && !isActiveTeal) flashTick++
            onClick()
        },
        shape = CircleShape,
        color = container,
        contentColor = content,
        modifier = Modifier
            .size(size)
            .semantics {
                this.role = Role.Button
                this.contentDescription = contentDescription
            },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

enum class DeviceListNavMode(val label: String) {
    ICON_RAIL("Icons"),
    AZ_INDEX("A–Z"),
    OFF("Off"),
    ;

    companion object {
        fun fromStored(raw: String?): DeviceListNavMode = when (raw) {
            AZ_INDEX.name -> AZ_INDEX
            OFF.name -> OFF
            else -> ICON_RAIL
        }
    }
}

enum class DeviceDockPosition(val label: String) {
    TOP("Top"),
    BOTTOM("Bottom"),
    ;

    companion object {
        fun fromStored(raw: String?, default: DeviceDockPosition = BOTTOM): DeviceDockPosition =
            entries.firstOrNull { it.name == raw } ?: default
    }
}

enum class DeviceListAnchor(val label: String) {
    TOP("Top"),
    BOTTOM("Bottom"),
    ;

    companion object {
        fun fromStored(raw: String?): DeviceListAnchor =
            entries.firstOrNull { it.name == raw } ?: TOP
    }
}

data class ScrollSectionAnchor(
    val label: String,
    val railKey: String,
    val startIndex: Int,
    val endIndex: Int,
    val itemCount: Int,
    val category: DeviceCategory? = null,
    val isPinned: Boolean = false,
)

object SectionScrollMath {
    fun alphaBucket(title: String): String {
        val ch = title.trim().firstOrNull()?.uppercaseChar() ?: return "#"
        return if (ch in 'A'..'Z') ch.toString() else "#"
    }

    fun buildCategoryAnchors(
        pinnedEntryCount: Int,
        pinnedRowCount: Int,
        categorySections: List<Pair<DeviceCategory, Int>>,
    ): Pair<List<ScrollSectionAnchor>, Int> {
        val anchors = mutableListOf<ScrollSectionAnchor>()
        var cursor = 0
        if (pinnedRowCount > 0) {
            val start = cursor
            cursor += 1 + pinnedRowCount
            anchors.add(
                ScrollSectionAnchor(
                    label = "Pinned",
                    railKey = "★",
                    startIndex = start,
                    endIndex = cursor - 1,
                    itemCount = pinnedEntryCount,
                    isPinned = true,
                ),
            )
        }
        for ((category, entryCount) in categorySections) {
            if (entryCount <= 0) continue
            val start = cursor
            cursor += 1 + entryCount
            anchors.add(
                ScrollSectionAnchor(
                    label = category.label,
                    railKey = category.label.take(1).uppercase(Locale.ROOT),
                    startIndex = start,
                    endIndex = cursor - 1,
                    itemCount = entryCount,
                    category = category,
                ),
            )
        }
        return anchors to cursor
    }

    fun buildAlphaAnchors(
        pinnedEntryCount: Int,
        pinnedRowCount: Int,
        letterSections: List<Pair<String, Int>>,
    ): Pair<List<ScrollSectionAnchor>, Int> {
        val anchors = mutableListOf<ScrollSectionAnchor>()
        var cursor = 0
        if (pinnedRowCount > 0) {
            val start = cursor
            cursor += 1 + pinnedRowCount
            anchors.add(
                ScrollSectionAnchor(
                    label = "Pinned",
                    railKey = "★",
                    startIndex = start,
                    endIndex = cursor - 1,
                    itemCount = pinnedEntryCount,
                    isPinned = true,
                ),
            )
        }
        for ((letter, entryCount) in letterSections) {
            if (entryCount <= 0) continue
            val start = cursor
            cursor += 1 + entryCount
            anchors.add(
                ScrollSectionAnchor(
                    label = letter,
                    railKey = letter,
                    startIndex = start,
                    endIndex = cursor - 1,
                    itemCount = entryCount,
                ),
            )
        }
        return anchors to cursor
    }

    fun sectionForItemIndex(
        anchors: List<ScrollSectionAnchor>,
        itemIndex: Int,
    ): ScrollSectionAnchor? {
        if (anchors.isEmpty()) return null
        return anchors.lastOrNull { it.startIndex <= itemIndex } ?: anchors.first()
    }

    fun slotIndexForOffset(
        offsetPx: Float,
        spanPx: Float,
        slotCount: Int,
    ): Int {
        if (slotCount <= 1 || spanPx <= 0f) return 0
        val raw = ((offsetPx / spanPx) * slotCount).toInt()
        return raw.coerceIn(0, slotCount - 1)
    }

    fun activeSlotIndex(
        anchors: List<ScrollSectionAnchor>,
        firstVisibleItemIndex: Int,
        canScrollForward: Boolean,
        pinnedSelectionIndex: Int?,
    ): Int {
        if (anchors.isEmpty()) return 0
        if (pinnedSelectionIndex != null) {
            return pinnedSelectionIndex.coerceIn(0, anchors.lastIndex)
        }
        if (!canScrollForward && firstVisibleItemIndex > 0) {
            return anchors.lastIndex
        }
        val current = sectionForItemIndex(anchors, firstVisibleItemIndex)
        return anchors.indexOfFirst { it.startIndex == current?.startIndex }.coerceAtLeast(0)
    }
}

@Composable
fun SubGhzSlotPips(
    filledCount: Int,
    totalCount: Int,
    modifier: Modifier = Modifier,
) {
    val pips = totalCount.coerceIn(1, 6)
    Row(
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = "$filledCount of $totalCount keys"
        },
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 0 until pips) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(
                        if (i < filledCount) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        }
                    ),
            )
        }
    }
}

internal fun spaceBetweenWithMinGap(minGap: Dp): Arrangement.Vertical = object : Arrangement.Vertical {
    override val spacing: Dp get() = minGap
    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        if (sizes.isEmpty()) return
        if (sizes.size == 1) {
            outPositions[0] = 0
            return
        }
        val minGapPx = minGap.roundToPx()
        val contentSum = sizes.sum()
        val remaining = totalSize - contentSum
        val gap = if (remaining > minGapPx * (sizes.size - 1)) {
            remaining.toFloat() / (sizes.size - 1)
        } else {
            minGapPx.toFloat()
        }
        var current = 0f
        for (i in sizes.indices) {
            outPositions[i] = current.roundToInt()
            current += sizes[i] + gap
        }
    }
}
