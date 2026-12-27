package dev.essencia.mobile.capture

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp


/** Crop handles appear only once the entry shrink settles, and hide
 *  during the cancel reverse and the whole send exit (ADR-0051
 *  amendment, 2026-12-21) — the same gate also locks crop dragging. */
internal fun resolveCropHandlesVisible(
    entrySettled: Boolean,
    reverseShrink: Boolean,
    exiting: Boolean,
): Boolean = entrySettled && !reverseShrink && !exiting

/**
 * Display corner radius for the screenshot window and every crop outline
 * (ADR-0060). One radius for the dim cutout, the yellow border, and the
 * corner dots: the old `if (isFull) 38.dp else 24.dp` snap teleported all
 * four dots outward the moment a drag started (arcInset = r*(1-0.7071)
 * shrank with it) and sliced the yellow border corners away when the crop
 * touched the 38.dp-rounded overlay clip.
 */
internal val CropDisplayCornerRadius = 38.dp

/** Unified crop corner radius in px: the constant display radius, clamped
 * to half the shorter crop side so tiny crops stay well-formed and the
 * clamp moves continuously with the drag (dots stay anchored on the curve). */
internal fun resolveCropCornerRadiusPx(
    baseRadiusPx: Float,
    cropWidthPx: Float,
    cropHeightPx: Float,
): Float = baseRadiusPx.coerceAtMost(minOf(cropWidthPx, cropHeightPx) / 2f)

internal fun resolveOutlineStrokeDp(
    reverseShrink: Boolean,
    outlineProgress: Float,
    shrinkFraction: Float,
): Float {
    val f = shrinkFraction.coerceIn(0f, 1f)
    return when {
        // Cancel dissolves the border cleanly into the live screen edge (ADR-0057).
        reverseShrink -> 1f * (1f - f)
        // Pre-start beat: bold 5dp yellow wrap core.
        outlineProgress < 1f -> 5f
        // Shrink beat: outline shrinks with the image, settling from 5dp to 1dp.
        else -> 1f + 4f * f
    }
}

internal data class OutlineWrapGeometry(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val radius: Float,
    val startX: Float,
    val meetX: Float,
    val anchorY: Float,
    val meetY: Float,
    val upperLength: Float,
    val lowerLength: Float,
)

internal fun computeOutlineWrapGeometry(
    width: Float,
    height: Float,
    inset: Float,
    cornerRadius: Float,
    origin: OutlineOrigin,
): OutlineWrapGeometry {
    val left = inset
    val top = inset
    val right = (width - inset).coerceAtLeast(left)
    val bottom = (height - inset).coerceAtLeast(top)
    val r = cornerRadius.coerceIn(0f, minOf(right - left, bottom - top) / 2f)
    val anchorY = (height * origin.yFraction).coerceIn(top + r, bottom - r)
    val meetY = top + bottom - anchorY
    val startX = if (origin.edge == OutlineOriginEdge.RIGHT) right else left
    val meetX = if (origin.edge == OutlineOriginEdge.RIGHT) left else right
    val arcSpan = (Math.PI * r).toFloat()
    val horizontalSpan = ((right - left) - 2f * r).coerceAtLeast(0f)
    val upperLen = (anchorY - top - r).coerceAtLeast(0f) +
        horizontalSpan +
        (meetY - top - r).coerceAtLeast(0f) +
        arcSpan
    val lowerLen = (bottom - anchorY - r).coerceAtLeast(0f) +
        horizontalSpan +
        (bottom - meetY - r).coerceAtLeast(0f) +
        arcSpan
    return OutlineWrapGeometry(
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        radius = r,
        startX = startX,
        meetX = meetX,
        anchorY = anchorY,
        meetY = meetY,
        upperLength = upperLen,
        lowerLength = lowerLen,
    )
}

/**
 * Builds two equal-length perimeter arms starting from [origin] on either the
 * right or left screen edge and meeting symmetrically on the opposite edge, so
 * both yellow strokes wrap all four rounded corners in lockstep.
 */
internal fun buildOutlineWrapPaths(
    width: Float,
    height: Float,
    inset: Float,
    cornerRadius: Float,
    origin: OutlineOrigin,
    upperOut: Path,
    lowerOut: Path,
) {
    upperOut.reset()
    lowerOut.reset()
    val g = computeOutlineWrapGeometry(width, height, inset, cornerRadius, origin)
    val left = g.left
    val top = g.top
    val right = g.right
    val bottom = g.bottom
    val r = g.radius
    val anchorY = g.anchorY
    val meetY = g.meetY

    if (origin.edge == OutlineOriginEdge.RIGHT) {
        upperOut.moveTo(right, anchorY)
        upperOut.lineTo(right, top + r)
        if (r > 0f) {
            upperOut.arcTo(
                rect = Rect(right - 2f * r, top, right, top + 2f * r),
                startAngleDegrees = 0f,
                sweepAngleDegrees = -90f,
                forceMoveTo = false,
            )
        }
        upperOut.lineTo(left + r, top)
        if (r > 0f) {
            upperOut.arcTo(
                rect = Rect(left, top, left + 2f * r, top + 2f * r),
                startAngleDegrees = -90f,
                sweepAngleDegrees = -90f,
                forceMoveTo = false,
            )
        }
        upperOut.lineTo(left, meetY)

        lowerOut.moveTo(right, anchorY)
        lowerOut.lineTo(right, bottom - r)
        if (r > 0f) {
            lowerOut.arcTo(
                rect = Rect(right - 2f * r, bottom - 2f * r, right, bottom),
                startAngleDegrees = 0f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
        }
        lowerOut.lineTo(left + r, bottom)
        if (r > 0f) {
            lowerOut.arcTo(
                rect = Rect(left, bottom - 2f * r, left + 2f * r, bottom),
                startAngleDegrees = 90f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
        }
        lowerOut.lineTo(left, meetY)
    } else {
        upperOut.moveTo(left, anchorY)
        upperOut.lineTo(left, top + r)
        if (r > 0f) {
            upperOut.arcTo(
                rect = Rect(left, top, left + 2f * r, top + 2f * r),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
        }
        upperOut.lineTo(right - r, top)
        if (r > 0f) {
            upperOut.arcTo(
                rect = Rect(right - 2f * r, top, right, top + 2f * r),
                startAngleDegrees = -90f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
        }
        upperOut.lineTo(right, meetY)

        lowerOut.moveTo(left, anchorY)
        lowerOut.lineTo(left, bottom - r)
        if (r > 0f) {
            lowerOut.arcTo(
                rect = Rect(left, bottom - 2f * r, left + 2f * r, bottom),
                startAngleDegrees = 180f,
                sweepAngleDegrees = -90f,
                forceMoveTo = false,
            )
        }
        lowerOut.lineTo(right - r, bottom)
        if (r > 0f) {
            lowerOut.arcTo(
                rect = Rect(right - 2f * r, bottom - 2f * r, right, bottom),
                startAngleDegrees = 90f,
                sweepAngleDegrees = -90f,
                forceMoveTo = false,
            )
        }
        lowerOut.lineTo(right, meetY)
    }
}
