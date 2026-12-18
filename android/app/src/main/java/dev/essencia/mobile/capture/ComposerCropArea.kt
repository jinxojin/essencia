package dev.essencia.mobile.capture

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import kotlinx.coroutines.flow.first
import java.io.File
import kotlin.math.roundToInt

/**
 * The shrunk, croppable screenshot (ADR-0049): the captured
 * screen inset on black (animated shrink-in from full-bleed),
 * with a draggable crop rectangle — corners resize, inside
 * moves, dragging outside starts a new selection. The dock
 * below collects text/voice; on send the crop (if touched)
 * replaces the saved blob so AI processes just that region.
 */
@Composable
internal fun CropImageArea(
    imageFile: File?,
    initialBitmap: ImageBitmap?,
    crop: NormRect,
    onCropChange: (NormRect) -> Unit,
    modifier: Modifier = Modifier,
    reverseShrink: Boolean = false,
    onShrinkReversed: () -> Unit = {},
    onShrinkMidway: () -> Unit = {},
    onEntryReady: () -> Unit = {},
    onReverseAlpha: (Float) -> Unit = {},
    outlineOrigin: OutlineOrigin = OutlineOrigin.DEFAULT,
) {
    val colors = EssenciaTheme.colors
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    // No status-bar inset term (ADR-0059): the bar is hidden
    // for the presentation and its inset animates during
    // entry — feeding it into the top padding resized the
    // fit rect mid-shrink. Fixed token padding (ADR-0061);
    // geometry is stable from the first frame.
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    // Pre-decoded bitmap wins (ADR-0060); the async decode is
    // skipped entirely on that path (file=null) so the image
    // exists on the first frame.
    val asyncBitmap = dev.essencia.mobile.library.rememberCaptureBitmap(
        if (initialBitmap != null) null else imageFile,
        "full",
    )
    val bitmap = initialBitmap ?: asyncBitmap
    // Generous black margin around the shrunk image (ADR-0061) with extra
    // top clearance (xxl = 48dp) so the top edge clears the camera notch.
    // Alignment math below reuses the exact same token values.
    val cropPadStart = EssenciaSpacing.xl
    val cropPadTop = EssenciaSpacing.xxl
    Box(
        modifier = modifier
            .padding(
                start = cropPadStart,
                top = cropPadTop,
                end = cropPadStart,
                bottom = EssenciaSpacing.lg,
            )
            .onSizeChanged { containerSize = it },
    ) {
        if (bitmap != null && containerSize.width > 0 && containerSize.height > 0) {
            val fit = fitImageRect(
                containerSize.width.toFloat(),
                containerSize.height.toFloat(),
                bitmap.width.toFloat() / bitmap.height.toFloat(),
            )
            if (fit.width > 0f && fit.height > 0f) {
                // Shrink-in (ADR-0051/0052): the fitted image
                // starts scaled to cover the whole screen and
                // springs down to its inset fit. Driven by an
                // Animatable primed on first layout (the
                // animateFloatAsState version raced the async
                // bitmap load and never visibly ran).
                val shrinkAnim = remember { Animatable(1f) }
                val outlineAnim = remember { Animatable(0f) }
                val handlesAlpha = remember { Animatable(0f) }
                var shrinkPrimed by remember { mutableStateOf(false) }
                var entrySettled by remember { mutableStateOf(false) }
                val handlesVisible = resolveCropHandlesVisible(entrySettled, reverseShrink)
                LaunchedEffect(handlesVisible) {
                    if (handlesVisible) {
                        handlesAlpha.animateTo(
                            1f,
                            tween(durationMillis = 150, easing = FastOutSlowInEasing),
                        )
                    } else {
                        handlesAlpha.snapTo(0f)
                    }
                }
                // Reusable Path/PathMeasure buffers for the Essential Key wrap
                // animation so 120Hz frames allocate nothing.
                val upperWrapPath = remember { Path() }
                val lowerWrapPath = remember { Path() }
                val wrapSegment = remember { Path() }
                val upperMeasure = remember { PathMeasure() }
                val lowerMeasure = remember { PathMeasure() }
                val startScale = maxOf(
                    with(density) {
                        configuration.screenWidthDp.dp.toPx()
                    } / fit.width,
                    with(density) {
                        configuration.screenHeightDp.dp.toPx()
                    } / fit.height,
                ).coerceAtLeast(1f)
                // One effect owns the scale in both directions
                // (ADR-0055): keying on reverseShrink cancels an
                // in-flight entry, and the cancel leg animates
                // from the current value back to full-coverage
                // scale with the same ENTRY_SPRING — the entry
                // played backwards — then reports completion so
                // the caller can finish once the dock leg lands.
                LaunchedEffect(fit.width, fit.height, reverseShrink) {
                    if (reverseShrink) {
                        shrinkAnim.animateTo(startScale, ENTRY_SPRING)
                        onShrinkReversed()
                    } else if (!shrinkPrimed) {
                        shrinkAnim.snapTo(startScale)
                        outlineAnim.snapTo(0f)
                        shrinkPrimed = true
                        withFrameNanos { }
                        onEntryReady()
                        withFrameNanos { }
                        withFrameNanos { }
                        // Pre-start beat: sweep two symmetric yellow arms out
                        // from the pressed hardware button around the screen
                        // perimeter, then shrink screenshot + outline together.
                        outlineAnim.animateTo(
                            1f,
                            tween(durationMillis = 260, easing = FastOutSlowInEasing),
                        )
                        shrinkAnim.animateTo(1f, ENTRY_SPRING)
                        entrySettled = true
                    } else if (shrinkAnim.value != 1f) {
                        // Fit changed mid-entry (the status-bar
                        // inset animating to zero when the bar
                        // hides, ADR-0058): this effect restart
                        // cancelled the spring mid-flight with
                        // the primed flag already set, stranding
                        // the image expanded. Resume toward the
                        // settled fit from the current value.
                        shrinkAnim.animateTo(1f, ENTRY_SPRING)
                        entrySettled = true
                    }
                }
                // Dock sequencing (ADR-0057): report once the
                // entry shrink passes its midpoint so the dock
                // glides in during the shrink's second half, not
                // simultaneously at t=0. Keyed on shrinkPrimed so
                // the flow starts after the snap-to-coverage
                // (the primed flag flips in the same synchronous
                // block as the snap, before the spring runs).
                val midScale = 1f + (startScale - 1f) * 0.5f
                LaunchedEffect(
                    fit.width, fit.height, shrinkPrimed, reverseShrink,
                ) {
                    if (shrinkPrimed && !reverseShrink) {
                        snapshotFlow { shrinkAnim.value }
                            .first { it <= midScale }
                        onShrinkMidway()
                    }
                }
                // Exit window-alpha reporter (ADR-0060
                // follow-up): while cancelling, map the
                // shrink fraction to a window alpha that
                // reaches 0 over the last 10% of the reverse.
                // Narrow on purpose: earlier fades double-image
                // (surface still travelling); by f=0.9 the
                // surface is within a few px of final, so the
                // crossfade is invisible and still masks the
                // teardown frame. Runs until the activity
                // finishes (effect cancelled on dispose).
                LaunchedEffect(reverseShrink) {
                    if (reverseShrink && startScale > 1f) {
                        snapshotFlow { shrinkAnim.value }.collect { s ->
                            val f = ((s - 1f) / (startScale - 1f))
                                .coerceIn(0f, 1f)
                            onReverseAlpha(
                                ((1f - f) / 0.10f).coerceIn(0f, 1f),
                            )
                        }
                    }
                }
                // Alignment correction (ADR-0056): scaling about
                // the fit centre alone lands the expanded image
                // offset from the real screen (fit centre sits
                // above screen centre — the dock takes the
                // bottom), so cancel snapped/slid on finish.
                // Interpolating this translation alongside the
                // scale maps the expanded fit rect exactly onto
                // the full screen rect, making entry start and
                // cancel end pixel-aligned with the live screen.
                val screenWPxLocal = with(density) {
                    configuration.screenWidthDp.dp.toPx()
                }
                val screenHPxLocal = with(density) {
                    configuration.screenHeightDp.dp.toPx()
                }
                val padStartPx = with(density) {
                    cropPadStart.toPx()
                }
                val padTopPx = with(density) {
                    cropPadTop.toPx()
                }
                val alignDx = screenWPxLocal / 2f -
                    (padStartPx + fit.left + fit.width / 2f)
                val alignDy = screenHPxLocal / 2f -
                    (padTopPx + fit.top + fit.height / 2f)
                val latestCrop by rememberUpdatedState(crop)
                var activeCorner by remember {
                    mutableStateOf<CropCorner?>(null)
                }
                var moving by remember { mutableStateOf(false) }
                var creating by remember { mutableStateOf(false) }
                var anchor by remember { mutableStateOf(Offset.Zero) }
                val cropLeftDp = with(density) {
                    (fit.width * crop.left).toDp()
                }
                val cropTopDp = with(density) {
                    (fit.height * crop.top).toDp()
                }
                val cropRightDp = with(density) {
                    (fit.width * crop.right).toDp()
                }
                val cropBottomDp = with(density) {
                    (fit.height * crop.bottom).toDp()
                }
                val fitWidthDp = with(density) { fit.width.toDp() }
                val fitHeightDp = with(density) { fit.height.toDp() }
                // Crop frame corner radius (ADR-0061): display
                // radius at full-frame, gentler for partials.
                val frameRadiusDp = if (crop.isFull()) 38.dp else 24.dp
                // Shared shrink/alignment transform (ADR-0056,
                // applied to BOTH the bitmap surface and the
                // crop overlay, ADR-0060): shrinkAnim.value is
                // read in the draw phase, so in composition it
                // never recomposes. Applied to the SurfaceView
                // it becomes a compositor surface transform —
                // the bitmap is drawn once and scaled by
                // SurfaceFlinger, no app redraw per frame.
                val currentScale: () -> Float = {
                    if (shrinkPrimed) shrinkAnim.value else startScale
                }
                val layerBlock: GraphicsLayerScope.() -> Unit = {
                    val s = currentScale()
                    scaleX = s
                    scaleY = s
                    val alignFraction =
                        if (startScale > 1f) {
                            ((s - 1f) / (startScale - 1f))
                                .coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                    translationX = alignFraction * alignDx
                    translationY = alignFraction * alignDy
                    // No layer alpha here: the exit fade is the
                    // WINDOW's alpha (ADR-0060 follow-up) — a
                    // layer fade only exposes this window's
                    // black background, since WM hides the
                    // window below a fullscreen opaque one.
                }
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                fit.left.roundToInt(),
                                fit.top.roundToInt(),
                            )
                        }
                        .size(
                            width = fitWidthDp,
                            height = fitHeightDp,
                        )
                        .semantics {
                            contentDescription =
                                "Screenshot. Drag corners or inside to crop."
                        }

                ) {
                    // Static GPU-composited screenshot layer: kept separate from
                    // the crop overlay below so per-frame drawBehind invalidation
                    // never re-records the full-screen bitmap or rounded clip mask.
                    // Display corner radius (100px @420dpi ≈ 38dp) hides the
                    // SysUI grey corner triangles in a11y screenshots (ADR-0060).
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                layerBlock()
                                clip = true
                                shape = RoundedCornerShape(38.dp)
                            },
                    )
                    // Crop overlay (dims/border), transformed identically to the image.
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                layerBlock()
                                clip = true
                                shape = RoundedCornerShape(38.dp)
                            },
                    ) {
                    if (!crop.isFull()) {
                        // Four dim regions partitioning the area
                        // outside the crop (ADR-0050): top/bottom
                        // span the full width; left/right are
                        // explicitly offset to the crop's vertical
                        // band only. (Centre-aligned left/right
                        // overlapped top/bottom whenever the crop
                        // wasn't vertically centred, double-
                        // darkening the corners.)
                        val dim = Color.Black.copy(alpha = 0.55f)
                        val cropHeightDp = cropBottomDp - cropTopDp
                        Box(
                            Modifier
                                .align(Alignment.TopStart)
                                .fillMaxWidth()
                                .fillMaxHeight(crop.top)
                                .background(dim),
                        )
                        Box(
                            Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .fillMaxHeight(1f - crop.bottom)
                                .background(dim),
                        )
                        Box(
                            Modifier
                                .offset(x = 0.dp, y = cropTopDp)
                                .size(
                                    width = cropLeftDp,
                                    height = cropHeightDp,
                                )
                                .background(dim),
                        )
                        Box(
                            Modifier
                                .offset(x = cropRightDp, y = cropTopDp)
                                .size(
                                    width = fitWidthDp - cropRightDp,
                                    height = cropHeightDp,
                                )
                                .background(dim),
                        )
                    }
                    // Crop frame. Drawn in the draw phase with a
                    // width that thins to zero as the image
                    // expands to the screen rect (ADR-0057):
                    // displayed width = stroke × layer scale, so
                    // divide the ramp by the scale — the border
                    // dissolves into the screen edge instead of
                    // thickening with the expansion and popping
                    // off when the activity finishes. (Entry is
                    // the mirror: no border at full-screen start,
                    // full 1dp once settled.)
                    Box(
                        Modifier
                            .offset(x = cropLeftDp, y = cropTopDp)
                            .size(
                                width = cropRightDp - cropLeftDp,
                                height = cropBottomDp - cropTopDp,
                            )
                            .drawBehind {
                                val s = currentScale()
                                val f = if (startScale > 1f) {
                                    ((s - 1f) / (startScale - 1f))
                                        .coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                                val outlineProgress = outlineAnim.value
                                val strokeDp = resolveOutlineStrokeDp(
                                    reverseShrink = reverseShrink,
                                    outlineProgress = outlineProgress,
                                    shrinkFraction = f,
                                )
                                val w = (strokeDp.dp.toPx() / s).coerceAtLeast(0f)
                                if (w > 0f && (reverseShrink || outlineProgress > 0f)) {
                                    // Rounded frame corners
                                    // (ADR-0061): display radius
                                    // at full-frame, gentler
                                    // radius for partial crops.
                                    val radiusPx = frameRadiusDp.toPx()
                                        .coerceAtMost(
                                            minOf(size.width, size.height) / 2f,
                                        )
                                    val inset = w / 2f
                                    if (!reverseShrink && outlineProgress < 1f) {
                                        val cornerR = (radiusPx - inset).coerceAtLeast(0f)
                                        buildOutlineWrapPaths(
                                            width = size.width,
                                            height = size.height,
                                            inset = inset,
                                            cornerRadius = cornerR,
                                            origin = outlineOrigin,
                                            upperOut = upperWrapPath,
                                            lowerOut = lowerWrapPath,
                                        )
                                        upperMeasure.setPath(upperWrapPath, false)
                                        lowerMeasure.setPath(lowerWrapPath, false)
                                        val haloColor = colors.essentialYellow.copy(alpha = 0.35f)
                                        val haloStroke = Stroke(width = w * 2.4f, cap = StrokeCap.Round)
                                        val coreStroke = Stroke(width = w, cap = StrokeCap.Round)
                                        wrapSegment.reset()
                                        upperMeasure.getSegment(
                                            0f,
                                            upperMeasure.length * outlineProgress,
                                            wrapSegment,
                                            true,
                                        )
                                        drawPath(
                                            path = wrapSegment,
                                            color = haloColor,
                                            style = haloStroke,
                                        )
                                        drawPath(
                                            path = wrapSegment,
                                            color = colors.essentialYellow,
                                            style = coreStroke,
                                        )
                                        wrapSegment.reset()
                                        lowerMeasure.getSegment(
                                            0f,
                                            lowerMeasure.length * outlineProgress,
                                            wrapSegment,
                                            true,
                                        )
                                        drawPath(
                                            path = wrapSegment,
                                            color = haloColor,
                                            style = haloStroke,
                                        )
                                        drawPath(
                                            path = wrapSegment,
                                            color = colors.essentialYellow,
                                            style = coreStroke,
                                        )
                                    } else {
                                        drawRoundRect(
                                            color = colors.essentialYellow,
                                            topLeft = Offset(inset, inset),
                                            size = Size(
                                                (size.width - w).coerceAtLeast(0f),
                                                (size.height - w).coerceAtLeast(0f),
                                            ),
                                            cornerRadius = CornerRadius(
                                                (radiusPx - inset).coerceAtLeast(0f),
                                                (radiusPx - inset).coerceAtLeast(0f),
                                            ),
                                            style = Stroke(width = w),
                                        )
                                    }
                                }
                            },
                    )
                    }
                    // Corner handles (outside the clipped
                    // overlay so the 38dp display-radius clip
                    // doesn't swallow them, ADR-0060).
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                        .pointerInput(fit.width, fit.height) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    val c = latestCrop
                                    val corners = listOf(
                                        CropCorner.TOP_LEFT to Offset(
                                            fit.width * c.left,
                                            fit.height * c.top,
                                        ),
                                        CropCorner.TOP_RIGHT to Offset(
                                            fit.width * c.right,
                                            fit.height * c.top,
                                        ),
                                        CropCorner.BOTTOM_LEFT to Offset(
                                            fit.width * c.left,
                                            fit.height * c.bottom,
                                        ),
                                        CropCorner.BOTTOM_RIGHT to Offset(
                                            fit.width * c.right,
                                            fit.height * c.bottom,
                                        ),
                                    )
                                    val nearest = corners.minByOrNull {
                                        (it.second - offset).getDistance()
                                    }
                                    when {
                                        nearest != null &&
                                            (nearest.second - offset)
                                                .getDistance() < 56.dp.toPx() -> {
                                            activeCorner = nearest.first
                                            moving = false
                                            creating = false
                                        }
                                        offset.x in
                                            (fit.width * c.left)..(fit.width * c.right) &&
                                            offset.y in
                                                (fit.height * c.top)..(fit.height * c.bottom) -> {
                                            moving = true
                                            activeCorner = null
                                            creating = false
                                        }
                                        else -> {
                                            creating = true
                                            moving = false
                                            activeCorner = null
                                            anchor = offset
                                        }
                                    }
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val c = latestCrop
                                    val fw = fit.width
                                    val fh = fit.height
                                    val pos = change.position
                                    val corner = activeCorner
                                    when {
                                        creating -> {
                                            val l = minOf(anchor.x, pos.x) / fw
                                            val t = minOf(anchor.y, pos.y) / fh
                                            val r = maxOf(anchor.x, pos.x) / fw
                                            val b = maxOf(anchor.y, pos.y) / fh
                                            onCropChange(
                                                clampNormRect(
                                                    NormRect(l, t, r, b),
                                                ),
                                            )
                                        }
                                        moving -> {
                                            val nl = c.left + dragAmount.x / fw
                                            val nt = c.top + dragAmount.y / fh
                                            onCropChange(
                                                clampNormRect(
                                                    NormRect(
                                                        nl, nt,
                                                        nl + c.width,
                                                        nt + c.height,
                                                    ),
                                                ),
                                            )
                                        }
                                        corner != null ->
                                            // resizeCropRect sticks the
                                            // dragged edge at the image
                                            // bounds / opposite edge
                                            // instead of flipping the
                                            // crop across (ADR-0050).
                                            onCropChange(
                                                resizeCropRect(
                                                    c,
                                                    corner,
                                                    pos.x / fw,
                                                    pos.y / fh,
                                                ),
                                            )
                                    }
                                },
                                onDragEnd = {
                                    activeCorner = null
                                    moving = false
                                    creating = false
                                },
                                onDragCancel = {
                                    activeCorner = null
                                    moving = false
                                    creating = false
                                },
                            )
                        }
                            .graphicsLayer(layerBlock),
                    ) {
                    val half = EssenciaSpacing.smd / 2
                    // Handle centers sit ON the frame's corner
                    // arcs (ADR-0061): inset from the square
                    // corner along the diagonal to the arc
                    // midpoint, r·(1 − 1/√2) — dots ride the
                    // border instead of floating off-curve.
                    // Effective radius mirrors the drawBehind
                    // clamp (≤ half the smaller dimension).
                    val arcInset = minOf(
                        frameRadiusDp,
                        minOf(
                            cropRightDp - cropLeftDp,
                            cropBottomDp - cropTopDp,
                        ) / 2,
                    ) * (1f - 0.7071f)
                    listOf(
                        (cropLeftDp + arcInset) to (cropTopDp + arcInset),
                        (cropRightDp - arcInset) to (cropTopDp + arcInset),
                        (cropLeftDp + arcInset) to (cropBottomDp - arcInset),
                        (cropRightDp - arcInset) to (cropBottomDp - arcInset),
                    ).forEach { (hx, hy) ->
                        Box(
                            Modifier
                                .offset(x = hx - half, y = hy - half)
                                .graphicsLayer { alpha = handlesAlpha.value }
                                .size(EssenciaSpacing.smd)
                                .clip(CircleShape)
                                .background(colors.essentialYellow)
                                .border(
                                    1.dp,
                                    colors.essentialYellowInk,
                                    CircleShape,
                                ),
                        )
                    }
                    }
                }
            }
        }
    }
}

internal fun resolveCropHandlesVisible(
    entrySettled: Boolean,
    reverseShrink: Boolean,
): Boolean = entrySettled && !reverseShrink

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
private fun buildOutlineWrapPaths(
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
