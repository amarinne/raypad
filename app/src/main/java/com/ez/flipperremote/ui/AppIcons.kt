package com.ez.flipperremote.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Compact Material Design filled vector icons (Apache-2.0 path data, 24dp viewport).
 * Lazily builds and caches each [ImageVector] on first access.
 */
object AppIcons {
    private val cache = arrayOfNulls<ImageVector>(91)
    private var splitPaths: List<String>? = null

    private val blackFill = SolidColor(Color.Black)

    private fun get(index: Int): ImageVector {
        cache[index]?.let { return it }
        val rows = splitPaths ?: loadPaths().also { splitPaths = it }
        val row = rows[index]
        val flags: Int
        val rawPaths: String
        if (row.length >= 2 && row[1] == ':') {
            flags = row[0] - '0'
            rawPaths = row.substring(2)
        } else {
            flags = 0
            rawPaths = row
        }
        val autoMirror = (flags and 1) != 0
        val fillType = if ((flags and 2) != 0) PathFillType.EvenOdd else PathFillType.NonZero
        val builder = ImageVector.Builder(
            name = "ic_$index",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
            autoMirror = autoMirror,
        )
        var start = 0
        while (start <= rawPaths.length) {
            val sep = rawPaths.indexOf('|', start)
            val part = if (sep < 0) rawPaths.substring(start) else rawPaths.substring(start, sep)
            builder.addPath(
                pathData = addPathNodes(part),
                pathFillType = fillType,
                fill = blackFill,
            )
            if (sep < 0) break
            start = sep + 1
        }
        return builder.build().also { cache[index] = it }
    }

    val ArrowBack: ImageVector get() = get(0)
    val CallMerge: ImageVector get() = get(1)
    val CallSplit: ImageVector get() = get(2)
    val Input: ImageVector get() = get(3)
    val KeyboardArrowLeft: ImageVector get() = get(4)
    val KeyboardArrowRight: ImageVector get() = get(5)
    val List: ImageVector get() = get(6)
    val OpenInNew: ImageVector get() = get(7)
    val VolumeDown: ImageVector get() = get(8)
    val VolumeOff: ImageVector get() = get(9)
    val VolumeUp: ImageVector get() = get(10)
    val AcUnit: ImageVector get() = get(11)
    val Add: ImageVector get() = get(12)
    val Air: ImageVector get() = get(13)
    val AlarmOn: ImageVector get() = get(14)
    val Apps: ImageVector get() = get(15)
    val ArrowDownward: ImageVector get() = get(16)
    val ArrowUpward: ImageVector get() = get(17)
    val AutoAwesome: ImageVector get() = get(18)
    val AutoFixHigh: ImageVector get() = get(19)
    val Bedtime: ImageVector get() = get(20)
    val Bolt: ImageVector get() = get(21)
    val BookmarkAdd: ImageVector get() = get(22)
    val BrightnessHigh: ImageVector get() = get(23)
    val BrightnessLow: ImageVector get() = get(24)
    val Category: ImageVector get() = get(25)
    val Check: ImageVector get() = get(26)
    val CheckCircle: ImageVector get() = get(27)
    val Clear: ImageVector get() = get(28)
    val Close: ImageVector get() = get(29)
    val ContentCopy: ImageVector get() = get(30)
    val Delete: ImageVector get() = get(31)
    val Dialpad: ImageVector get() = get(32)
    val Download: ImageVector get() = get(33)
    val Eco: ImageVector get() = get(34)
    val Edit: ImageVector get() = get(35)
    val Equalizer: ImageVector get() = get(36)
    val FastForward: ImageVector get() = get(37)
    val FastRewind: ImageVector get() = get(38)
    val FileOpen: ImageVector get() = get(39)
    val FolderOpen: ImageVector get() = get(40)
    val GridView: ImageVector get() = get(41)
    val HdrAuto: ImageVector get() = get(42)
    val Home: ImageVector get() = get(43)
    val Info: ImageVector get() = get(44)
    val Key: ImageVector get() = get(45)
    val KeyboardArrowDown: ImageVector get() = get(46)
    val KeyboardArrowUp: ImageVector get() = get(47)
    val Lightbulb: ImageVector get() = get(48)
    val Lock: ImageVector get() = get(49)
    val LockOpen: ImageVector get() = get(50)
    val Menu: ImageVector get() = get(51)
    val MoreHoriz: ImageVector get() = get(52)
    val MoreVert: ImageVector get() = get(53)
    val Nfc: ImageVector get() = get(54)
    val PlayArrow: ImageVector get() = get(55)
    val PowerSettingsNew: ImageVector get() = get(56)
    val PushPin: ImageVector get() = get(57)
    val RadioButtonChecked: ImageVector get() = get(58)
    val Remove: ImageVector get() = get(59)
    val Restore: ImageVector get() = get(60)
    val Room: ImageVector get() = get(61)
    val Save: ImageVector get() = get(62)
    val Search: ImageVector get() = get(63)
    val SelfImprovement: ImageVector get() = get(64)
    val Sensors: ImageVector get() = get(65)
    val Settings: ImageVector get() = get(66)
    val SettingsRemote: ImageVector get() = get(67)
    val Share: ImageVector get() = get(68)
    val SkipNext: ImageVector get() = get(69)
    val SkipPrevious: ImageVector get() = get(70)
    val Speaker: ImageVector get() = get(71)
    val Speed: ImageVector get() = get(72)
    val Stop: ImageVector get() = get(73)
    val SwapHoriz: ImageVector get() = get(74)
    val SwapVert: ImageVector get() = get(75)
    val Sync: ImageVector get() = get(76)
    val SystemUpdate: ImageVector get() = get(77)
    val Timer: ImageVector get() = get(78)
    val TrackChanges: ImageVector get() = get(79)
    val Tune: ImageVector get() = get(80)
    val Tv: ImageVector get() = get(81)
    val Usb: ImageVector get() = get(82)
    val WaterDrop: ImageVector get() = get(83)
    val Waves: ImageVector get() = get(84)
    val WbSunny: ImageVector get() = get(85)
    val Image: ImageVector get() = get(86)
    val PhotoCamera: ImageVector get() = get(87)
    val Notes: ImageVector get() = get(88)
    val HelpOutline: ImageVector get() = get(89)
    val Pause: ImageVector get() = get(90)

        private fun loadPaths(): List<String> {
        val stream = requireNotNull(AppIcons::class.java.getResourceAsStream("/app_icons.txt")) {
            "Missing /app_icons.txt resource"
        }
        return BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readLines() }
    }
}
