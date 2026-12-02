package dev.azeez.nexview

import android.widget.ImageView
import androidx.media3.ui.AspectRatioFrameLayout

/**
 * How media should fill the external screen.
 *
 * FIT  – whole frame visible, letterboxed (no distortion)
 * FILL – stretched to the screen (may distort)
 * CROP – fills the screen, edges cropped (no distortion)
 */
enum class AspectMode(
    val label: String,
    val resizeMode: Int,
    val imageScale: ImageView.ScaleType
) {
    FIT("Fit", AspectRatioFrameLayout.RESIZE_MODE_FIT, ImageView.ScaleType.FIT_CENTER),
    FILL("Fill", AspectRatioFrameLayout.RESIZE_MODE_FILL, ImageView.ScaleType.FIT_XY),
    CROP("Crop", AspectRatioFrameLayout.RESIZE_MODE_ZOOM, ImageView.ScaleType.CENTER_CROP)
}
