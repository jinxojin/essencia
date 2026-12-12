package dev.essencia.mobile.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.essencia.mobile.R
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaTokens
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Standalone screenshot-input composer (ADR-0039): opened directly
 * by the Essential Key service / notification / assistant after a
 * screenshot+text or screenshot+voice gesture — the full app never
 * opens. Presented as a bottom sheet over a translucent window
 * (ADR-0040): the app behind stays visible above the sheet, and
 * tapping that visible area cancels, like Back. Its own task
 * (see manifest), excluded from recents; Back cancels (the bare
 * screenshot stays in Library). Inside it is a message row
 * (ADR-0042): mode toggle left, field/timer middle, yellow send
 * right; modes switch in-sheet. Text mode attaches
 * typed input via `setCaptureText`; voice mode records and attaches
 * via `attach_audio_to_capture`; either then enqueues auto-processing
 * (drained next time the app is foreground). The workspace core is
 * opened just for the save and closed again — no transport needed.
 */
class CaptureComposerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_MODE = "dev.essencia.mobile.extra.COMPOSER_MODE"
        const val EXTRA_CAPTURE_ID = "dev.essencia.mobile.extra.COMPOSER_CAPTURE_ID"
        const val MODE_TEXT = "text"
        const val MODE_VOICE = "voice"

        fun intent(context: Context, mode: String, captureId: String): Intent =
            Intent(context, CaptureComposerActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        // No shell launch animation (ADR-0044): the OEM
                        // OPEN transition animates this window's black
                        // pre-first-frame surface over the app behind.
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_CAPTURE_ID, captureId)
            }
    }

    private var recorder: VoiceRecorder? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Belt-and-braces with FLAG_ACTIVITY_NO_ANIMATION (ADR-0044):
        // zero-length open transition from the activity side too.
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN, 0, 0,
            )
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finishNoAnimation()
                }
            },
        )
        // Fullscreen opaque black window (ADR-0049): the Nothing
        // Essential capture presentation — the shrunk screenshot
        // floats on black with the dock below it. Edge-to-edge
        // restored; icons are always light because the surround is
        // always black (ExtraDark token), whatever the palette.
        enableEdgeToEdge()
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val themePrefs = getSharedPreferences("essencia_theme", MODE_PRIVATE)
        val themeMode = themePrefs.getString("theme_mode", "system") ?: "system"
        val extraDark = themePrefs.getBoolean("extra_dark", false)
        val systemDark = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val palette = when (themeMode) {
            "light" -> EssenciaPalette.Light
            "dark" -> if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
            else -> if (systemDark) {
                if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
            } else {
                EssenciaPalette.Light
            }
        }
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_TEXT
        val captureId = intent.getStringExtra(EXTRA_CAPTURE_ID).orEmpty()
        setContent {
            EssenciaTheme(palette) {
                ComposerContent(
                    initialMode = mode,
                    captureId = captureId,
                    onRecorderReady = { recorder = it },
                    onFinish = { finishNoAnimation() },
                )
            }
        }
    }

    /** Finishes with no close transition (ADR-0044). */
    private fun finishNoAnimation() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_CLOSE, 0, 0,
            )
        }
        finish()
    }

    override fun onDestroy() {
        // Leaving without Stop discards the in-progress recording
        // (never attached); the bare screenshot stays unprocessed.
        runCatching { recorder?.stop() }
        super.onDestroy()
    }

    /**
     * Crops the saved screenshot to the user's selection (ADR-0049)
     * into a temp JPEG, or `null` when the crop is the full frame
     * (keep the original blob untouched). Caller owns cleanup;
     * the core copies the bytes into the blob store on replace.
     */
    private suspend fun cropScreenshotFile(
        source: File?,
        crop: NormRect,
    ): File? {
        if (source == null || crop.isFull()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val bmp = BitmapFactory.decodeFile(source.absolutePath)
                    ?: return@runCatching null
                try {
                    val px = cropToPixels(crop, bmp.width, bmp.height)
                    val croppedBmp = Bitmap.createBitmap(
                        bmp, px.left, px.top, px.width, px.height,
                    )
                    val out = File(
                        cacheDir,
                        "crop-${System.currentTimeMillis()}.jpg",
                    )
                    FileOutputStream(out).use { stream ->
                        croppedBmp.compress(
                            Bitmap.CompressFormat.JPEG, 90, stream,
                        )
                    }
                    if (croppedBmp !== bmp) croppedBmp.recycle()
                    out
                } finally {
                    bmp.recycle()
                }
            }.getOrNull()
        }
    }

    /** Opens the workspace core for one save, then closes it. */
    private suspend fun withCore(block: (CoreHandle) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val stored = DeviceIdentityStore(applicationContext).load()
                ?: return@withContext false
            val core = CoreHandle.open(
                File(applicationContext.filesDir, "essencia.db").absolutePath,
                stored.deviceId,
                stored.vaultKeyBase64,
            )
            try {
                block(core)
                true
            } finally {
                core.close()
            }
        }

    @Composable
    private fun ComposerContent(
        initialMode: String,
        captureId: String,
        onRecorderReady: (VoiceRecorder) -> Unit,
        onFinish: () -> Unit,
    ) {
        val colors = EssenciaTheme.colors
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var loadError by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var imageFile by remember { mutableStateOf<File?>(null) }
        // Screenshot crop (ADR-0049): normalised rect over the
        // captured image, full frame until the user drags it.
        var crop by remember { mutableStateOf(NormRect.FULL) }
        // Switchable in-sheet (ADR-0042): the gesture chooses the
        // starting mode; the left icon flips between text and voice
        // without finishing. The draft text is hoisted so a
        // text -> voice -> text round trip keeps it.
        var composerMode by remember { mutableStateOf(initialMode) }
        var text by remember { mutableStateOf("") }

        // Resolve the target capture (one short core open; closed
        // again immediately) and its screenshot blob for the crop
        // presentation (ADR-0049).
        LaunchedEffect(captureId) {
            if (captureId.isBlank()) {
                loadError = "Missing capture."
                return@LaunchedEffect
            }
            val capture = withContext(Dispatchers.IO) {
                val stored = DeviceIdentityStore(context).load()
                if (stored == null) {
                    null
                } else {
                    val core = CoreHandle.open(
                        File(context.filesDir, "essencia.db").absolutePath,
                        stored.deviceId,
                        stored.vaultKeyBase64,
                    )
                    try {
                        core.getCapture(captureId)
                    } finally {
                        core.close()
                    }
                }
            }
            if (capture == null) {
                loadError = "Capture not found."
            } else {
                imageFile = capture.imageAsset
                    ?.let { File(context.filesDir, "blobs/$it") }
                    ?.takeIf { it.isFile }
            }
        }

        // Bottom inset the sheet must clear: whichever is taller, the
        // IME when it is up or the navigation bar when it is not. This
        // replaces the old full-screen windowInsetsPadding/imePadding
        // pair now that only the sheet is laid out (ADR-0040).
        val density = LocalDensity.current
        val bottomInset = with(density) {
            maxOf(
                WindowInsets.ime.getBottom(density),
                WindowInsets.navigationBars.getBottom(density),
            ).toDp()
        }
        val sheetSource = remember { MutableInteractionSource() }

        // Entrance + exit motion (ADR-0051): the dock glides up on
        // entry; on send the whole presentation (image + dock)
        // slides right off-screen, then the activity finishes.
        var dockEntered by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { dockEntered = true }
        val dockProgress by animateFloatAsState(
            targetValue = if (dockEntered) 1f else 0f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMedium,
            ),
            label = "dockGlide",
        )
        var exiting by remember { mutableStateOf(false) }
        val exitAnim = remember { Animatable(0f) }
        LaunchedEffect(exiting) {
            if (exiting) {
                exitAnim.animateTo(
                    1f,
                    tween(300, easing = FastOutSlowInEasing),
                )
                onFinish()
            }
        }
        val screenWPx = with(density) {
            LocalConfiguration.current.screenWidthDp.dp.toPx()
        }

        // Fullscreen black presentation (ADR-0049): the captured
        // screen shrinks into a croppable image on black, with the
        // floating dock underneath it. The surround is always the
        // ExtraDark token (pure black) in every palette.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationX = exitAnim.value * screenWPx
                    alpha = 1f - exitAnim.value * 0.4f
                }
                .background(EssenciaTokens.ExtraDark.background),
        ) {
            CropImageArea(
                imageFile = imageFile,
                crop = crop,
                onCropChange = { crop = it },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        translationY =
                            (1f - dockProgress) * EssenciaSpacing.xxl.toPx()
                        alpha = dockProgress
                    }
                    .padding(bottom = bottomInset)
                    // Floating dock margins (ADR-0046), mirroring the
                    // search dock: detached from the screen edges by
                    // token margins — md sides, sm below the sheet
                    // (on top of the IME/nav clearance above).
                    .padding(
                        start = EssenciaSpacing.md,
                        end = EssenciaSpacing.md,
                        bottom = EssenciaSpacing.sm,
                    )
                    .clip(CircleShape)
                    .background(colors.surfaceRaised, CircleShape)
                    .border(1.dp, colors.essentialYellow, CircleShape)
                    // The sheet consumes its own taps so touches on
                    // non-button parts (labels, field) never leak to
                    // the app behind the window.
                    .clickable(
                        interactionSource = sheetSource,
                        indication = null,
                    ) { }
                    // Inner padding (ADR-0047): xs vertically like the
                    // search dock's row, so dock height = 56dp row +
                    // 4 + 4 = 64dp — the search input dock's height.
                    // Horizontal stays md (the stadium ends leave
                    // little room at the corners).
                    .padding(
                        start = EssenciaSpacing.md,
                        end = EssenciaSpacing.md,
                        top = EssenciaSpacing.xs,
                        bottom = EssenciaSpacing.xs,
                    ),
            ) {
                if (loadError != null) {
                    Text(
                        loadError!!,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                    EssenciaButton(
                        label = "Close",
                        variant = EssenciaButtonVariant.Primary,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onFinish,
                    )
                    return@Column
                }

                if (composerMode == MODE_VOICE) {
                    VoiceComposer(
                        captureId = captureId,
                        onRecorderReady = onRecorderReady,
                        // Send success exits via the slide-right
                        // animation (ADR-0051), busy guards the dock.
                        onFinish = {
                            busy = true
                            exiting = true
                        },
                        onSwitchToText = { composerMode = MODE_TEXT },
                        onSave = { file, durationMs, done ->
                            scope.launch {
                                busy = true
                                val cropped = cropScreenshotFile(
                                    imageFile, crop,
                                )
                                val ok = runCatching {
                                    withCore { core ->
                                        if (cropped != null) {
                                            core.replaceCaptureImage(
                                                captureId,
                                                cropped.absolutePath,
                                                File(
                                                    context.filesDir,
                                                    "blobs",
                                                ).absolutePath,
                                            )
                                        }
                                        core.attachAudioToCapture(
                                            captureId,
                                            file.absolutePath,
                                            durationMs.toULong(),
                                        )
                                    }
                                }.getOrDefault(false)
                                cropped?.delete()
                                if (ok) {
                                    AutoProcessQueue.enqueue(context, captureId)
                                }
                                busy = false
                                done(ok)
                            }
                        },
                    )
                } else {
                    // Message-composer row (ADR-0042): mode toggle on
                    // the left, the field filling the middle, the
                    // yellow send icon on the right. No header, no
                    // Cancel — tap outside or Back dismisses.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ComposerModeToggle(
                            iconRes = R.drawable.ic_microphone,
                            description = "Voice input",
                            enabled = !busy,
                            onClick = { composerMode = MODE_VOICE },
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        EssenciaTextField(
                            value = text,
                            onValueChange = { text = it },
                            placeholder = "Add text about this screenshot…",
                            // Single line (ADR-0042): the narrower field
                            // would otherwise wrap the placeholder to
                            // two lines when empty, growing the sheet
                            // vs. its typed/voice heights.
                            singleLine = true,
                            // Capped at 56.dp like the search field
                            // (ADR-0047): uncapped, the placeholder's
                            // line height measures ~60dp, making the
                            // text dock taller than voice/search.
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(max = 56.dp),
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        ComposerSendButton(
                            enabled = text.isNotBlank() && !busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    val cropped = cropScreenshotFile(
                                        imageFile, crop,
                                    )
                                    val ok = runCatching {
                                        withCore { core ->
                                            if (cropped != null) {
                                                core.replaceCaptureImage(
                                                    captureId,
                                                    cropped.absolutePath,
                                                    File(
                                                        context.filesDir,
                                                        "blobs",
                                                    ).absolutePath,
                                                )
                                            }
                                            core.setCaptureText(
                                                captureId,
                                                sharedTextTitle(text),
                                                sharedTextBody(text),
                                            )
                                        }
                                    }.getOrDefault(false)
                                    cropped?.delete()
                                    if (ok) {
                                        AutoProcessQueue.enqueue(context, captureId)
                                        exiting = true
                                    } else {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                    // No equaliser (ADR-0047): both modes are a single
                    // centred 56dp row (field height in text mode;
                    // explicit row height in voice mode), so the
                    // dock is 64dp in both and every element sits on
                    // the dock's vertical centre.
                }
            }
        }
    }

    /**
     * The shrunk, croppable screenshot (ADR-0049): the captured
     * screen inset on black (animated shrink-in from full-bleed),
     * with a draggable crop rectangle — corners resize, inside
     * moves, dragging outside starts a new selection. The dock
     * below collects text/voice; on send the crop (if touched)
     * replaces the saved blob so AI processes just that region.
     */
    @Composable
    private fun CropImageArea(
        imageFile: File?,
        crop: NormRect,
        onCropChange: (NormRect) -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val colors = EssenciaTheme.colors
        val density = LocalDensity.current
        val configuration = LocalConfiguration.current
        var entered by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { entered = true }
        val statusTop = with(density) {
            WindowInsets.statusBars.getTop(density).toDp()
        }
        var containerSize by remember { mutableStateOf(IntSize.Zero) }
        val bitmap = dev.essencia.mobile.library.rememberCaptureBitmap(
            imageFile,
            "full",
        )
        Box(
            modifier = modifier
                .padding(
                    start = EssenciaSpacing.md,
                    top = statusTop + EssenciaSpacing.sm,
                    end = EssenciaSpacing.md,
                    bottom = EssenciaSpacing.sm,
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
                    // Shrink-in (ADR-0051): the fitted image starts
                    // scaled to full screen width and springs down
                    // to its inset fit — the screen visibly shrinks
                    // into the black frame on entry.
                    val startScale = (
                        with(density) {
                            configuration.screenWidthDp.dp.toPx()
                        } / fit.width
                        ).coerceAtLeast(1f)
                    val imageScale by animateFloatAsState(
                        targetValue = if (entered) 1f else startScale,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium,
                        ),
                        label = "cropShrink",
                    )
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
                            .graphicsLayer {
                                scaleX = imageScale
                                scaleY = imageScale
                            }
                            .clip(RoundedCornerShape(EssenciaRadius.medium))
                            .semantics {
                                contentDescription =
                                    "Screenshot. Drag corners or inside to crop."
                            }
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
                                            activeCorner != null ->
                                                // resizeCropRect sticks the
                                                // dragged edge at the image
                                                // bounds / opposite edge
                                                // instead of flipping the
                                                // crop across (ADR-0050).
                                                onCropChange(
                                                    resizeCropRect(
                                                        c,
                                                        activeCorner!!,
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
                            },
                    ) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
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
                        // Crop frame.
                        Box(
                            Modifier
                                .offset(x = cropLeftDp, y = cropTopDp)
                                .size(
                                    width = cropRightDp - cropLeftDp,
                                    height = cropBottomDp - cropTopDp,
                                )
                                .border(1.dp, colors.essentialYellow),
                        )
                        // Corner handles.
                        val half = EssenciaSpacing.smd / 2
                        listOf(
                            cropLeftDp to cropTopDp,
                            cropRightDp to cropTopDp,
                            cropLeftDp to cropBottomDp,
                            cropRightDp to cropBottomDp,
                        ).forEach { (hx, hy) ->
                            Box(
                                Modifier
                                    .offset(x = hx - half, y = hy - half)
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

    /**
     * Left-edge mode toggle (ADR-0042): microphone in text mode,
     * keyboard in voice mode. A 48dp hit area with a 24dp glyph;
     * no fill — the yellow send at the other end is the sheet's
     * one action.
     */
    @Composable
    private fun ComposerModeToggle(
        iconRes: Int,
        description: String,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        val colors = EssenciaTheme.colors
        Box(
            modifier = Modifier
                .size(EssenciaSpacing.xxl)
                .clip(CircleShape)
                .semantics { contentDescription = description }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = enabled,
                ) { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (enabled) colors.textPrimary else colors.textMuted,
                modifier = Modifier.size(EssenciaSpacing.lg),
            )
        }
    }

    /**
     * Yellow send icon (ADR-0042, always yellow per ADR-0046):
     * solid Essential Yellow circle — the sheet's one Execute —
     * with the solid-ink plane glyph in both states (ADR-0047).
     * Disabled (nothing to send / save in flight) is conveyed by
     * the glyph alone being inert — the fill stays yellow.
     */
    @Composable
    private fun ComposerSendButton(
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        val colors = EssenciaTheme.colors
        Box(
            modifier = Modifier
                .size(EssenciaSpacing.xxl)
                .clip(CircleShape)
                .background(colors.essentialYellow)
                .semantics { contentDescription = "Send" }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = enabled,
                ) { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_send),
                contentDescription = null,
                // Solid ink glyph in both states (ADR-0047): the
                // disabled fade tested too faint.
                tint = colors.essentialYellowInk,
                modifier = Modifier.size(EssenciaSpacing.lg),
            )
        }
    }

    @Composable
    private fun VoiceComposer(
        captureId: String,
        onRecorderReady: (VoiceRecorder) -> Unit,
        onFinish: () -> Unit,
        onSwitchToText: () -> Unit,
        onSave: (File, Long, (Boolean) -> Unit) -> Unit,
    ) {
        val colors = EssenciaTheme.colors
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val recorder = remember {
            VoiceRecorder(context).also(onRecorderReady)
        }
        var recording by remember { mutableStateOf(false) }
        var elapsedMs by remember { mutableStateOf(0L) }
        var level by remember { mutableStateOf(0f) }
        var denied by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var recordingFile by remember { mutableStateOf<File?>(null) }

        val permissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                startRecording(recorder) { file ->
                    recordingFile = file
                    recording = true
                }
            } else {
                denied = true
            }
        }

        LaunchedEffect(Unit) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startRecording(recorder) { file ->
                    recordingFile = file
                    recording = true
                }
            } else {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        LaunchedEffect(recording) {
            while (recording) {
                elapsedMs = recorder.elapsedMs()
                level = recorder.inputLevel
                kotlinx.coroutines.delay(50)
            }
        }

        // Leaving voice mode without sending discards the recording
        // (ADR-0042), exactly like Cancel/Back did: stop the recorder
        // so no orphan recording keeps running over the text mode.
        // stop() is idempotent, so the post-save dispose is a no-op.
        DisposableEffect(recorder) {
            onDispose { runCatching { recorder.stop() } }
        }

        if (denied) {
            // No header/Cancel (ADR-0042): the keyboard toggle on the
            // left is the way back to a working mode.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ComposerModeToggle(
                    iconRes = R.drawable.ic_keyboard,
                    description = "Text input",
                    enabled = true,
                    onClick = onSwitchToText,
                )
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                Text(
                    "Microphone permission denied — this screenshot cannot take voice input.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ComposerModeToggle(
                    iconRes = R.drawable.ic_keyboard,
                    description = "Text input",
                    enabled = !saving,
                    onClick = onSwitchToText,
                )
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                // Timer + hint stacked in the middle column
                // (ADR-0047): the dock is a single 56dp row like
                // text mode's field row, centred as a block; the
                // hint ellipsizes to one line in the space left.
                Column(modifier = Modifier.weight(1f)) {
                    // Live timer + yellow-dots level meter (ADR-0048,
                    // desktop recording strip order), replacing the
                    // old single red dot.
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = dev.essencia.mobile.home.formatElapsed(elapsedMs),
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        RecordingLevelDots(level)
                    }
                    Text(
                        "Recording attaches to this screenshot when you send.",
                        color = colors.textMuted,
                        fontSize = EssenciaTypeSizes.small,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = EssenciaSpacing.xs),
                    )
                }
                // Yellow send = stop + attach (ADR-0042); it takes the
                // Stop button's old place and action.
                ComposerSendButton(
                    enabled = recording && !saving,
                    onClick = {
                        val file = recordingFile ?: return@ComposerSendButton
                        saving = true
                        recording = false
                        scope.launch {
                            // stop() finalizes the WAV and returns the
                            // recorded duration (the attach label).
                            val durationMs =
                                withContext(Dispatchers.IO) { recorder.stop() }
                            onSave(file, durationMs) { ok ->
                                if (ok) {
                                    onFinish()
                                } else {
                                    saving = false
                                }
                            }
                        }
                    },
                )
            }
        }
    }

    private fun startRecording(
        recorder: VoiceRecorder,
        onStarted: (File) -> Unit,
    ) {
        // VoiceRecorder.start blocks on AudioRecord init; callers are
        // composition/permission callbacks — keep it off the main path
        // via a short-lived thread (recorder itself is thread-safe
        // around start/stop, matching CaptureProcessor's IO usage).
        Thread {
            val dir = File(applicationContext.filesDir, "audio").apply { mkdirs() }
            val file = File(dir, "voice-${System.currentTimeMillis()}.wav")
            val started = runCatching { recorder.start(file) }.getOrDefault(false)
            if (started) {
                runOnUiThread { onStarted(file) }
            }
        }.start()
    }
}
