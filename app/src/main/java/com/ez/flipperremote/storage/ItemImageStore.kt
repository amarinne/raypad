package com.ez.flipperremote.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/**
 * Local storage and decoding helpers for user-assigned item photos.
 * Images live under `filesDir/item_images/` so they never pollute Flipper `library/` folders.
 */
object ItemImageStore {
    const val IMAGES_DIR_NAME = "item_images"
    private const val MAX_STORED_EDGE_PX = 1280
    private const val JPEG_QUALITY = 85
    private const val MAX_SOURCE_IMAGE_BYTES = 25L * 1024L * 1024L

    fun sanitizeFileName(raw: String?): String? {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean.contains('/') || clean.contains('\\') || clean.contains("..")) return null
        if (clean.any { it.code < 0x20 || it.code == 0x7F }) return null
        return clean
    }

    fun resolveExistingFile(imagesDir: File, fileName: String?): File? {
        val safe = sanitizeFileName(fileName) ?: return null
        val file = File(imagesDir, safe)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    fun createCameraCaptureTarget(context: Context): Pair<File, Uri> {
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val file = File(dir, "capture_${UUID.randomUUID()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return file to uri
    }

    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        imagesDir: File,
    ): Result<String> = withContext(Dispatchers.IO) {
        var tempSrc: File? = null
        try {
            tempSrc = copyUriToTempFile(context, uri)
                ?: error("Could not open selected image")
            val srcPath = tempSrc.absolutePath
            val orientation = runCatching {
                ExifInterface(srcPath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(srcPath, bounds)

            val srcWidth = bounds.outWidth
            val srcHeight = bounds.outHeight
            if (srcWidth <= 0 || srcHeight <= 0) {
                error("Unsupported image format")
            }

            val sampleSize = computeInSampleSize(srcWidth, srcHeight, MAX_STORED_EDGE_PX)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(srcPath, decodeOpts)
                ?: error("Could not decode selected image")

            val processed = try {
                transformAndScale(decoded, orientation, MAX_STORED_EDGE_PX).also {
                    if (it !== decoded) decoded.recycle()
                }
            } catch (t: Throwable) {
                decoded.recycle()
                throw t
            }

            val fileName = try {
                if (!imagesDir.exists()) imagesDir.mkdirs()
                val keepAlpha = hasVisibleTransparency(processed)
                val ext = if (keepAlpha) "png" else "jpg"
                val name = "img_${UUID.randomUUID().toString().replace("-", "")}.$ext"
                val target = File(imagesDir, name)
                val tmp = File(imagesDir, "$name.tmp")
                try {
                    FileOutputStream(tmp).use { out ->
                        val ok = if (keepAlpha) {
                            processed.compress(Bitmap.CompressFormat.PNG, 100, out)
                        } else {
                            processed.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                        }
                        if (!ok) error("Could not save image")
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                    try {
                        Files.move(
                            tmp.toPath(),
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(
                            tmp.toPath(),
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
                name
            } finally {
                processed.recycle()
            }
            Result.success(fileName)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            runCatching { tempSrc?.delete() }
        }
    }

    private fun copyUriToTempFile(context: Context, uri: Uri): File? {
        val stream = context.contentResolver.openInputStream(uri) ?: return null
        val tmp = File.createTempFile("img_src_", ".tmp", context.cacheDir)
        return try {
            stream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_SOURCE_IMAGE_BYTES) {
                            error("Image exceeds 25 MB size limit")
                        }
                        output.write(buf, 0, n)
                    }
                }
            }
            tmp
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    fun decodeSampledBitmapFromFile(path: String, maxEdgePx: Int): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null
        val target = maxEdgePx.coerceAtLeast(32)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, target)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return runCatching { BitmapFactory.decodeFile(path, opts) }.getOrNull()
    }

    fun decodeSampledBitmapFromUri(context: Context, uri: Uri, maxEdgePx: Int): Bitmap? {
        val target = maxEdgePx.coerceAtLeast(64)
        val tempSrc = runCatching { copyUriToTempFile(context, uri) }.getOrNull() ?: return null
        return try {
            val srcPath = tempSrc.absolutePath
            val orientation = runCatching {
                ExifInterface(srcPath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(srcPath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, target)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = runCatching { BitmapFactory.decodeFile(srcPath, opts) }.getOrNull() ?: return null
            try {
                transformAndScale(decoded, orientation, target).also {
                    if (it !== decoded) decoded.recycle()
                }
            } catch (t: Throwable) {
                decoded.recycle()
                null
            }
        } finally {
            runCatching { tempSrc.delete() }
        }
    }

    fun decodeRoundedSquareBitmap(path: String, sizePx: Int, cornerRadiusPx: Float): Bitmap? {
        val px = sizePx.coerceAtLeast(24)
        val src = decodeSampledBitmapFromFile(path, px * 2) ?: return null
        return try {
            val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(out)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                val destRect = RectF(0f, 0f, px.toFloat(), px.toFloat())
                canvas.drawRoundRect(destRect, cornerRadiusPx, cornerRadiusPx, paint)
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)

                val side = min(src.width, src.height)
                val left = (src.width - side) / 2
                val top = (src.height - side) / 2
                val srcRect = Rect(left, top, left + side, top + side)
                canvas.drawBitmap(src, srcRect, destRect, paint)
                out
            } catch (t: Throwable) {
                out.recycle()
                throw t
            }
        } finally {
            src.recycle()
        }
    }

    internal fun computeInSampleSize(srcWidth: Int, srcHeight: Int, maxEdgePx: Int): Int {
        val largest = max(srcWidth, srcHeight)
        if (largest <= maxEdgePx) return 1
        var sample = 1
        while (largest / (sample * 2) >= maxEdgePx) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    private fun transformAndScale(bitmap: Bitmap, orientation: Int, maxEdgePx: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
        }
        val largest = max(bitmap.width, bitmap.height)
        if (largest > maxEdgePx) {
            val scale = maxEdgePx.toFloat() / largest.toFloat()
            matrix.postScale(scale, scale)
        }
        if (matrix.isIdentity) return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun hasVisibleTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val stepX = max(1, w / 24)
        val stepY = max(1, h / 24)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                if ((bitmap.getPixel(x, y) ushr 24) < 250) return true
                x += stepX
            }
            y += stepY
        }
        return false
    }
}
