package dev.azeez.nexview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.ImageView

/**
 * Loads bounded-size bitmaps from content/file URIs so oversized camera photos
 * do not exceed GPU texture limits or leak memory across media switches.
 */
object PhotoLoader {
    private const val TAG = "NexViewPhoto"
    private const val MAX_PHOTO_DIMENSION_PX = 3840

    fun display(imageView: ImageView, uri: Uri): Boolean {
        val bitmap = decodeBounded(imageView.context, uri)
        imageView.setImageBitmap(bitmap)
        return bitmap != null
    }

    fun clear(imageView: ImageView) {
        imageView.setImageDrawable(null)
    }

    private fun decodeBounded(context: Context, uri: Uri): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                val maxDim = maxOf(width, height)
                if (maxDim > MAX_PHOTO_DIMENSION_PX && maxDim > 0) {
                    val scale = MAX_PHOTO_DIMENSION_PX.toFloat() / maxDim
                    decoder.setTargetSize(
                        (width * scale).toInt().coerceAtLeast(1),
                        (height * scale).toInt().coerceAtLeast(1)
                    )
                }
                // Software allocation avoids hardware bitmap upload failures on Presentation surfaces.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

            var sampleSize = 1
            var maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxDim / sampleSize > MAX_PHOTO_DIMENSION_PX) {
                sampleSize *= 2
            }
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }
        }
    }.onFailure { error ->
        Log.w(TAG, "Failed to decode photo $uri", error)
    }.getOrNull()
}
