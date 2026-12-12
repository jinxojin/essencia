package dev.essencia.mobile.capture

import kotlin.math.roundToInt

/**
 * Screenshot crop geometry for the composer (ADR-0049), in
 * normalised image coordinates (`0.0..=1.0`). Pure math, JVM-tested.
 */

/** Smallest crop the handles allow, as a fraction of image size. */
const val MIN_CROP_FRACTION = 0.10f

data class NormRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    /** True when the rect is (within epsilon) the whole image. */
    fun isFull(epsilon: Float = 0.005f): Boolean =
        left <= epsilon && top <= epsilon &&
            right >= 1f - epsilon && bottom >= 1f - epsilon

    companion object {
        val FULL = NormRect(0f, 0f, 1f, 1f)
    }
}

/** A rect in container pixels (the fitted image's on-screen rect). */
data class PxRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

/** Pixel-space crop rectangle inside the source bitmap. */
data class PixelRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

/**
 * The `ContentScale.Fit` rect of an image with [imageAspect]
 * (width/height) centred in a container of the given pixel size.
 */
fun fitImageRect(containerW: Float, containerH: Float, imageAspect: Float): PxRect {
    if (containerW <= 0f || containerH <= 0f || imageAspect <= 0f) {
        return PxRect(0f, 0f, 0f, 0f)
    }
    var w = minOf(containerW, containerH * imageAspect)
    var h = w / imageAspect
    if (h > containerH) {
        h = containerH
        w = h * imageAspect
    }
    return PxRect((containerW - w) / 2f, (containerH - h) / 2f, w, h)
}

/**
 * Clamps a normalised rect inside the image, enforcing the minimum
 * size: the rect keeps its size where possible and only slides /
 * shrinks at the edges.
 */
fun clampNormRect(
    rect: NormRect,
    minFraction: Float = MIN_CROP_FRACTION,
): NormRect {
    val w = rect.width.coerceIn(minFraction, 1f)
    val h = rect.height.coerceIn(minFraction, 1f)
    val left = rect.left.coerceIn(0f, 1f - w)
    val top = rect.top.coerceIn(0f, 1f - h)
    return NormRect(left, top, left + w, top + h)
}

/** Converts a normalised crop rect to clamped source-bitmap pixels. */
fun cropToPixels(rect: NormRect, imageW: Int, imageH: Int): PixelRect {
    val clamped = clampNormRect(rect)
    val left = (clamped.left * imageW).roundToInt().coerceIn(0, imageW - 1)
    val top = (clamped.top * imageH).roundToInt().coerceIn(0, imageH - 1)
    val right = (clamped.right * imageW).roundToInt().coerceIn(left + 1, imageW)
    val bottom = (clamped.bottom * imageH).roundToInt().coerceIn(top + 1, imageH)
    return PixelRect(left, top, right - left, bottom - top)
}
