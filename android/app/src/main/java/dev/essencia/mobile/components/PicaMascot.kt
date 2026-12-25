package dev.essencia.mobile.components

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.R
import dev.essencia.mobile.theme.EssenciaTheme
import kotlinx.coroutines.delay

/** Step duration for the 3-frame Pica idle loop. */
internal const val PICA_FRAME_STEP_MS: Long = 900L

/** The 6 three-frame Pica dot-matrix empty-state animations. */
enum class PicaMascotPose(val frames: List<Int>) {
    Search(
        listOf(
            R.drawable.mascot_pica_search_f1,
            R.drawable.mascot_pica_search_f2,
            R.drawable.mascot_pica_search_f3,
        ),
    ),
    ForYou(
        listOf(
            R.drawable.mascot_pica_foryou_f1,
            R.drawable.mascot_pica_foryou_f2,
            R.drawable.mascot_pica_foryou_f3,
        ),
    ),
    Ask(
        listOf(
            R.drawable.mascot_pica_ask_f1,
            R.drawable.mascot_pica_ask_f2,
            R.drawable.mascot_pica_ask_f3,
        ),
    ),
    Library(
        listOf(
            R.drawable.mascot_pica_library_f1,
            R.drawable.mascot_pica_library_f2,
            R.drawable.mascot_pica_library_f3,
        ),
    ),
    Trash(
        listOf(
            R.drawable.mascot_pica_trash_f1,
            R.drawable.mascot_pica_trash_f2,
            R.drawable.mascot_pica_trash_f3,
        ),
    ),
    Sync(
        listOf(
            R.drawable.mascot_pica_sync_f1,
            R.drawable.mascot_pica_sync_f2,
            R.drawable.mascot_pica_sync_f3,
        ),
    ),
}

private fun isReducedMotionEnabled(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

private fun ImageVector.withLightWFill(lightFill: SolidColor): ImageVector {
    val builder = ImageVector.Builder(
        name = name,
        defaultWidth = defaultWidth,
        defaultHeight = defaultHeight,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        tintColor = tintColor,
        tintBlendMode = tintBlendMode,
        autoMirror = autoMirror,
    )
    fun appendGroup(group: VectorGroup) {
        for (node in group) {
            when (node) {
                is VectorPath -> builder.addPath(
                    pathData = node.pathData,
                    pathFillType = node.pathFillType,
                    name = node.name,
                    fill = if (node.name == "pica_W") lightFill else node.fill,
                    fillAlpha = node.fillAlpha,
                    stroke = node.stroke,
                    strokeAlpha = node.strokeAlpha,
                    strokeLineWidth = node.strokeLineWidth,
                    strokeLineCap = node.strokeLineCap,
                    strokeLineJoin = node.strokeLineJoin,
                    strokeLineMiter = node.strokeLineMiter,
                    trimPathStart = node.trimPathStart,
                    trimPathEnd = node.trimPathEnd,
                    trimPathOffset = node.trimPathOffset,
                )
                is VectorGroup -> {
                    builder.addGroup(
                        name = node.name,
                        rotate = node.rotation,
                        pivotX = node.pivotX,
                        pivotY = node.pivotY,
                        scaleX = node.scaleX,
                        scaleY = node.scaleY,
                        translationX = node.translationX,
                        translationY = node.translationY,
                        clipPathData = node.clipPathData,
                    )
                    appendGroup(node)
                    builder.clearGroup()
                }
            }
        }
    }
    appendGroup(root)
    return builder.build()
}

/**
 * Renders an animated 3-frame 27x25 Pica dot-matrix mascot for empty
 * states. Holds static Frame 1 under Reduce Motion or inspection/
 * Paparazzi, and inverts only the `pica_W` dots to primary dark ink
 * on Light theme.
 */
@Composable
fun PicaMascot(
    pose: PicaMascotPose,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
    frameOverride: Int? = null,
) {
    val context = LocalContext.current
    val isLight = EssenciaTheme.colors.background.luminance() > 0.5f
    val lightInk = EssenciaTheme.colors.textPrimary
    val reducedMotion = remember(context) { isReducedMotionEnabled(context) }

    if (frameOverride != null) {
        val activeIndex = frameOverride.coerceIn(0, pose.frames.lastIndex)
        val rawVector = ImageVector.vectorResource(id = pose.frames[activeIndex])
        val themedVector = remember(rawVector, isLight, lightInk) {
            if (isLight) rawVector.withLightWFill(SolidColor(lightInk)) else rawVector
        }
        Image(
            painter = rememberVectorPainter(image = themedVector),
            contentDescription = null,
            modifier = modifier.size(width = 130.dp, height = 120.dp),
        )
        return
    }

    val shouldAnimate = animate && !LocalInspectionMode.current && !reducedMotion
    val painters = pose.frames.map { resId ->
        val raw = ImageVector.vectorResource(id = resId)
        val themed = remember(raw, isLight, lightInk) {
            if (isLight) raw.withLightWFill(SolidColor(lightInk)) else raw
        }
        rememberVectorPainter(image = themed)
    }

    PicaAnimatedImage(
        pose = pose,
        painters = painters,
        shouldAnimate = shouldAnimate,
        modifier = modifier,
    )
}

@Composable
private fun PicaAnimatedImage(
    pose: PicaMascotPose,
    painters: List<Painter>,
    shouldAnimate: Boolean,
    modifier: Modifier,
) {
    if (!shouldAnimate) {
        Image(
            painter = painters[0],
            contentDescription = null,
            modifier = modifier.size(width = 130.dp, height = 120.dp),
        )
        return
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var isStarted by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> isStarted = true
                Lifecycle.Event.ON_STOP -> isStarted = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        isStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var frameIndex by remember(pose) { mutableIntStateOf(0) }
    LaunchedEffect(pose, isStarted) {
        if (!isStarted) return@LaunchedEffect
        while (true) {
            delay(PICA_FRAME_STEP_MS)
            frameIndex = (frameIndex + 1) % painters.size
        }
    }

    Image(
        painter = painters[frameIndex.coerceIn(0, painters.lastIndex)],
        contentDescription = null,
        modifier = modifier.size(width = 130.dp, height = 120.dp),
    )
}
