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

/** Which crop-rectangle corner a drag is resizing. */
enum class CropCorner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

/**
 * Clamps a normalised rect inside the image, enforcing the minimum
 * size: the rect keeps its size where possible and only slides /
 * shrinks at the edges. Inverted edges (right < left from a corner
 * dragged past the opposite side) are swapped first, so the rect
 * can never flip to the other side of the image (ADR-0050).
 */
fun clampNormRect(
    rect: NormRect,
    minFraction: Float = MIN_CROP_FRACTION,
): NormRect {
    val left0 = minOf(rect.left, rect.right)
    val right0 = maxOf(rect.left, rect.right)
    val top0 = minOf(rect.top, rect.bottom)
    val bottom0 = maxOf(rect.top, rect.bottom)
    val w = (right0 - left0).coerceIn(minFraction, 1f)
    val h = (bottom0 - top0).coerceIn(minFraction, 1f)
    val left = left0.coerceIn(0f, 1f - w)
    val top = top0.coerceIn(0f, 1f - h)
    return NormRect(left, top, left + w, top + h)
}

/**
 * Resizes [crop] by dragging [corner] to normalised point (`x`, `y`).
 * The dragged edge stops at the image bounds and at minimum-size
 * distance from the opposite edge: pushing past either limit sticks
 * there instead of flipping the crop to the other side (ADR-0050).
 */
fun resizeCropRect(
    crop: NormRect,
    corner: CropCorner,
    x: Float,
    y: Float,
    minFraction: Float = MIN_CROP_FRACTION,
): NormRect {
    val m = minFraction
    return when (corner) {
        CropCorner.TOP_LEFT -> clampNormRect(
            NormRect(
                x.coerceIn(0f, crop.right - m),
                y.coerceIn(0f, crop.bottom - m),
                crop.right,
                crop.bottom,
            ),
            m,
        )
        CropCorner.TOP_RIGHT -> clampNormRect(
            NormRect(
                crop.left,
                y.coerceIn(0f, crop.bottom - m),
                x.coerceIn(crop.left + m, 1f),
                crop.bottom,
            ),
            m,
        )
        CropCorner.BOTTOM_LEFT -> clampNormRect(
            NormRect(
                x.coerceIn(0f, crop.right - m),
                crop.top,
                crop.right,
                y.coerceIn(crop.top + m, 1f),
            ),
            m,
        )
        CropCorner.BOTTOM_RIGHT -> clampNormRect(
            NormRect(
                crop.left,
                crop.top,
                x.coerceIn(crop.left + m, 1f),
                y.coerceIn(crop.top + m, 1f),
            ),
            m,
        )
    }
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
