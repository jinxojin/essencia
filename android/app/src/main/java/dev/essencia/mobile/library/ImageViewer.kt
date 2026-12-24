package dev.essencia.mobile.library

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import java.io.File

/** Max pinch zoom in the image viewer. */
internal const val VIEWER_MAX_SCALE = 5f

/** Double-tap zoom step when tapping an unzoomed image. */
internal const val VIEWER_DOUBLE_TAP_SCALE = 2.5f

/** Size an image occupies under `ContentScale.Fit` in the container. */
internal fun viewerFitSize(
    containerW: Float,
    containerH: Float,
    imageW: Int,
    imageH: Int,
): Size {
    if (containerW <= 0f || containerH <= 0f || imageW <= 0 || imageH <= 0) {
        return Size.Zero
    }
    val scale = minOf(containerW / imageW, containerH / imageH)
    return Size(imageW * scale, imageH * scale)
}

/**
 * Clamps a pan offset so the scaled image (centered in the container,
 * then translated by [offset]) never pans past showing empty space
 * beyond its edges on an axis where it overflows. At scale 1 (or when
 * the scaled image fits the container on an axis) that axis locks to 0.
 */
internal fun clampViewerPan(
    offset: Offset,
    scale: Float,
    container: Size,
    fit: Size,
): Offset {
    if (scale <= 1f) return Offset.Zero
    val maxX = ((fit.width * scale - container.width) / 2f).coerceAtLeast(0f)
    val maxY = ((fit.height * scale - container.height) / 2f).coerceAtLeast(0f)
    return Offset(
        x = offset.x.coerceIn(-maxX, maxX),
        y = offset.y.coerceIn(-maxY, maxY),
    )
}

/**
 * Pan offset that keeps the double-tapped point stationary when
 * scaling from 1 to [scale] about the container center (the
 * `graphicsLayer` default transform origin).
 */
internal fun viewerDoubleTapOffset(tap: Offset, container: Size, scale: Float): Offset {
    val centerX = container.width / 2f
    val centerY = container.height / 2f
    return Offset(
        x = (centerX - tap.x) * (scale - 1f),
        y = (centerY - tap.y) * (scale - 1f),
    )
}

/**
 * Full-screen screenshot inspection (opened by tapping the inspector
 * image): pinch to zoom (1×–5×), drag to pan, double-tap toggles
 * between fit and 2.5× at the tapped point. Decodes the dedicated
 * higher-resolution `"viewer"` cache variant so zoomed text stays
 * legible. Close via the back arrow or system Back.
 */
@Composable
internal fun CaptureImageViewer(file: File?, onClose: () -> Unit) {
    val colors = EssenciaTheme.colors
    val bitmap = rememberCaptureBitmap(file, variant = "viewer", targetPx = 1024)
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
                .windowInsetsPadding(WindowInsets.systemBars),
        ) {
            if (bitmap != null) {
                var scale by remember { mutableFloatStateOf(1f) }
                var offset by remember { mutableStateOf(Offset.Zero) }
                Image(
                    bitmap = bitmap,
                    contentDescription = "Screenshot image",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(bitmap) {
                            detectTransformGestures { centroid, pan, zoom, _ ->
                                val newScale = (scale * zoom).coerceIn(1f, VIEWER_MAX_SCALE)
                                if (newScale != scale || pan != Offset.Zero) {
                                    val container = Size(
                                        size.width.toFloat(),
                                        size.height.toFloat(),
                                    )
                                    val fit = viewerFitSize(
                                        container.width,
                                        container.height,
                                        bitmap.width,
                                        bitmap.height,
                                    )
                                    val center = Offset(
                                        container.width / 2f,
                                        container.height / 2f,
                                    )
                                    val ratio = newScale / scale
                                    // Zoom about the gesture focal point
                                    // (graphicsLayer origin is the center),
                                    // then apply the pan, then clamp.
                                    val unclamped = Offset(
                                        x = centroid.x + pan.x - center.x -
                                            (centroid.x - center.x - offset.x) * ratio,
                                        y = centroid.y + pan.y - center.y -
                                            (centroid.y - center.y - offset.y) * ratio,
                                    )
                                    offset = clampViewerPan(
                                        unclamped,
                                        newScale,
                                        container,
                                        fit,
                                    )
                                    scale = newScale
                                }
                            }
                        }
                        .pointerInput(bitmap) {
                            detectTapGestures(
                                onDoubleTap = { tap ->
                                    if (scale > 1f) {
                                        scale = 1f
                                        offset = Offset.Zero
                                    } else {
                                        val container = Size(
                                            size.width.toFloat(),
                                            size.height.toFloat(),
                                        )
                                        val fit = viewerFitSize(
                                            container.width,
                                            container.height,
                                            bitmap.width,
                                            bitmap.height,
                                        )
                                        offset = clampViewerPan(
                                            viewerDoubleTapOffset(
                                                tap,
                                                container,
                                                VIEWER_DOUBLE_TAP_SCALE,
                                            ),
                                            VIEWER_DOUBLE_TAP_SCALE,
                                            container,
                                            fit,
                                        )
                                        scale = VIEWER_DOUBLE_TAP_SCALE
                                    }
                                },
                            )
                        }
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(EssenciaSpacing.sm)
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable { onClose() }
                    .semantics { contentDescription = "Close image viewer" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = EssenciaIcons.painter(UiIcon.ArrowBack),
                    contentDescription = null,
                    tint = colors.textPrimary,
                    modifier = Modifier.size(24.dp),
                )
            }
            Text(
                text = "Pinch to zoom · Double-tap to zoom or reset",
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = EssenciaSpacing.lg),
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
