package com.ez.flipperremote.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.ez.flipperremote.R
import com.ez.flipperremote.model.DeviceCategory
import java.util.concurrent.ConcurrentHashMap

private val FlipperOrange = Color(0xFFFF9211)

private object PixelBadgeBitmapCache {
    private val cache = ConcurrentHashMap<Long, BitmapPainter>(16)

    fun getOrRender(context: Context, @DrawableRes drawableRes: Int, sizePx: Int): BitmapPainter? {
        val px = sizePx.coerceAtLeast(1)
        val key = (drawableRes.toLong() shl 32) or (px.toLong() and 0xFFFFFFFFL)
        cache[key]?.let { return it }
        val drawable = ContextCompat.getDrawable(context, drawableRes) ?: return null
        val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, px, px)
        drawable.draw(canvas)
        val painter = BitmapPainter(bitmap.asImageBitmap(), filterQuality = FilterQuality.None)
        return cache.putIfAbsent(key, painter) ?: painter
    }
}

@DrawableRes
fun DeviceCategory.drawableRes(): Int = when (this) {
    DeviceCategory.TV -> R.drawable.ic_cat_tv
    DeviceCategory.AC -> R.drawable.ic_cat_ac
    DeviceCategory.FAN -> R.drawable.ic_cat_fan
    DeviceCategory.AUDIO -> R.drawable.ic_cat_audio
    DeviceCategory.LIGHT -> R.drawable.ic_cat_light
    DeviceCategory.OTHER_IR -> R.drawable.ic_cat_remote
    DeviceCategory.NFC -> R.drawable.ic_cat_nfc
    DeviceCategory.FLIPPER_KEYS -> R.drawable.ic_cat_flipper
}

@Composable
fun PixelCategoryBadge(
    category: DeviceCategory,
    modifier: Modifier = Modifier,
    size: Dp = 38.dp,
    cornerRadius: Dp = 9.dp,
) {
    PixelDrawableBadge(
        drawableRes = category.drawableRes(),
        contentDescription = category.label,
        modifier = modifier,
        size = size,
        cornerRadius = cornerRadius,
    )
}

@Composable
fun PixelDrawableBadge(
    @DrawableRes drawableRes: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 38.dp,
    cornerRadius: Dp = 9.dp,
) {
    val context = LocalContext.current
    val sizePx = with(LocalDensity.current) { size.roundToPx() }
    val cachedPainter: Painter = remember(drawableRes, sizePx) {
        PixelBadgeBitmapCache.getOrRender(context, drawableRes, sizePx)
    } ?: painterResource(id = drawableRes)
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(FlipperOrange),
    ) {
        Image(
            painter = cachedPainter,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}
