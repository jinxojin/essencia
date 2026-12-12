package dev.essencia.mobile.capture

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView

/**
 * The screenshot as a drawn-once surface (ADR-0060): the bitmap is
 * rasterized into a [SurfaceView] on surface creation/resize only.
 * The shrink/cancel springs transform this view, so SurfaceFlinger
 * scales the surface texture per frame with zero app redraws —
 * the in-app equivalent of Nothing's shell-transition surface
 * animation. Rounded corners are clipped in the canvas at draw
 * time (a Compose clip cannot reach a child surface).
 */
@Composable
internal fun BitmapSurfaceView(
    bitmap: Bitmap,
    cornerRadiusPx: Float,
    modifier: Modifier = Modifier,
) {
    val currentBitmap by rememberUpdatedState(bitmap)
    val currentRadius by rememberUpdatedState(cornerRadiusPx)
    AndroidView(
        factory = { context ->
            SurfaceView(context).apply {
                // Opaque (default): corners are filled black in
                // the canvas (drawBitmapSurface), so nothing from
                // the window behind can leak through the rounded
                // clip — with a transparent format + transparent
                // window bg, the underlying app showed through.
                holder.setFormat(android.graphics.PixelFormat.OPAQUE)
                holder.addCallback(
                    object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            drawBitmapSurface(
                                holder, currentBitmap, currentRadius,
                            )
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int,
                        ) {
                            drawBitmapSurface(
                                holder, currentBitmap, currentRadius,
                            )
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) =
                            Unit
                    },
                )
            }
        },
        modifier = modifier,
    )
}

private fun drawBitmapSurface(
    holder: SurfaceHolder,
    bitmap: Bitmap,
    cornerRadiusPx: Float,
) {
    val canvas = holder.lockCanvas() ?: return
    try {
        if (canvas.width <= 0 || canvas.height <= 0) return
        canvas.drawColor(android.graphics.Color.BLACK)
        val clip = Path().apply {
            addRoundRect(
                RectF(
                    0f, 0f,
                    canvas.width.toFloat(), canvas.height.toFloat(),
                ),
                cornerRadiusPx, cornerRadiusPx,
                Path.Direction.CW,
            )
        }
        canvas.clipPath(clip)
        canvas.drawBitmap(
            bitmap,
            null,
            Rect(0, 0, canvas.width, canvas.height),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
    } finally {
        holder.unlockCanvasAndPost(canvas)
    }
}
