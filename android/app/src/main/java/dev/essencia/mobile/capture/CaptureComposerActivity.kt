package dev.essencia.mobile.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.essencia.mobile.R
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.library.decodeSampled
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaTokens
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Entrance/cancel spring (ADR-0051/0052, gentler per ADR-0055):
 * critically damped (no overshoot, mobile motion law) at
 * MediumLow stiffness — slightly smoother than the original
 * Medium. The exact same spec drives the cancel reversal, so
 * dismiss is the entry played backwards.
 */
private val ENTRY_SPRING = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = Spring.StiffnessMediumLow,
)

/**
 * Standalone screenshot-input composer (ADR-0039): opened directly
 * by the Essential Key service / notification / assistant after a
 * screenshot+text or screenshot+voice gesture — the full app never
 * opens. Nothing-style capture presentation (ADR-0049/0051): the
 * screenshot shrinks into a croppable image on black above the
 * dock; the dock glides in, and send slides everything right.
 * Its own task (see manifest), excluded from recents. The
 * capture is NOT saved until send (ADR-0052): the service hands
 * over a temp screenshot file + title; dismissing discards it,
 * sending saves the (possibly cropped) image as a new capture,
 * then attaches text (`setCaptureText`, skipped when blank) or
 * voice (`attach_audio_to_capture`) and enqueues auto-processing
 * (drained next time the app is foreground). The workspace core
 * is opened just for the save and closed again — no transport
 * needed.
 */
class CaptureComposerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_MODE = "dev.essencia.mobile.extra.COMPOSER_MODE"
        const val EXTRA_IMAGE_PATH = "dev.essencia.mobile.extra.COMPOSER_IMAGE_PATH"
        const val EXTRA_TITLE = "dev.essencia.mobile.extra.COMPOSER_TITLE"

        /** Hold-to-talk session id (ADR-0065); 0 = not armed. */
        const val EXTRA_PUSH_TO_TALK_SESSION =
            "dev.essencia.mobile.extra.COMPOSER_PUSH_TO_TALK_SESSION"
        const val MODE_TEXT = "text"
        const val MODE_VOICE = "voice"

        fun intent(
            context: Context,
            mode: String,
            imagePath: String,
            title: String,
            pushToTalkSessionId: Long = 0L,
        ): Intent =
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
                putExtra(EXTRA_IMAGE_PATH, imagePath)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_PUSH_TO_TALK_SESSION, pushToTalkSessionId)
            }
    }

    private var recorder: VoiceRecorder? = null

    /** Insets controller kept for the focus-time hide (ADR-0058). */
    private var insetsController: WindowInsetsControllerCompat? = null

    /** Cancel handler registered by the composer content (ADR-0055):
     *  Back runs the reverse-entry animation through it; null before
     *  composition / after dispose falls back to an instant finish. */
    private var cancelRequest: (() -> Unit)? = null

    /** Temp screenshot handed over by the service (ADR-0052);
     *  deleted on destroy — the core copies its bytes on save. */
    private var tempImagePath: String? = null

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
                    // Cancel runs the entry animation backwards
                    // (ADR-0055) inside the content; only an
                    // uncomposed content finishes instantly.
                    val cancel = cancelRequest
                    if (cancel != null) cancel() else finishNoAnimation()
                }
            },
        )
        // Fullscreen opaque black window (ADR-0049): the Nothing
        // Essential capture presentation — the shrunk screenshot
        // floats on black with the dock below it. Edge-to-edge
        // restored; icons are always light because the surround is
        // always black (ExtraDark token), whatever the palette.
        enableEdgeToEdge()
        val insetsController =
            WindowInsetsControllerCompat(window, window.decorView)
        this.insetsController = insetsController
        insetsController.apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
            // Hide the live status bar for the whole presentation
            // (ADR-0058): the screenshot already contains its own
            // frozen status bar aligned to the screen rect, so a
            // visible live bar doubles it during shrink/expand and
            // its black window background swaps jankily against the
            // screenshot's bar at finish. Transient swipe reveals
            // it; the system restores it when this window finishes.
            // Posted so the hide lands before the first frame.
            systemBarsBehavior =
                WindowInsetsControllerCompat
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.decorView.post {
            insetsController.hide(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.navigationBars(),
            )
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
        val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH).orEmpty()
        val sourceTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val pushToTalkSessionId =
            intent.getLongExtra(EXTRA_PUSH_TO_TALK_SESSION, 0L)
        tempImagePath = imagePath.takeIf { it.isNotBlank() }
        // Pre-decode at full resolution BEFORE the first frame
        // (ADR-0060): the async produceState decode landed
        // mid-entry, popping the image in after several black
        // frames and hitching the spring start. The decode runs
        // on IO while this window is still the black starting
        // window (windowBackground == the black surround), so
        // the wait is invisible. Null (missing/undecodable)
        // falls back to the async path in CropImageArea.
        val preloadBitmap: ImageBitmap? = if (imagePath.isBlank()) {
            null
        } else {
            runBlocking(Dispatchers.IO) {
                decodeSampled(File(imagePath), targetPx = 4096)
            }
        }
        setContent {
            EssenciaTheme(palette) {
                ComposerContent(
                    initialMode = mode,
                    imagePath = imagePath,
                    sourceTitle = sourceTitle,
                    pushToTalkSessionId = pushToTalkSessionId,
                    initialBitmap = preloadBitmap,
                    onRecorderReady = { recorder = it },
                    onFinish = { finishNoAnimation() },
                    onRegisterCancel = { cancelRequest = it },
                    onWindowAlpha = { setWindowAlpha(it) },
                )
            }
        }
    }

    /**
     * Window-level alpha for the cancel exit fade (ADR-0060
     * follow-up): WM blends the whole window (incl. the bitmap
     * surface) over the activity below, so the aligned handoff
     * is a crossfade and the surface teardown frame is masked.
     * Only driven during the last quarter of the reverse.
     */
    private fun setWindowAlpha(alpha: Float) {
        val lp = window.attributes
        if (lp.alpha != alpha) {
            lp.alpha = alpha
            window.attributes = lp
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The pre-attach post{} hide is a no-op (controller needs an
        // attached window — verified on device, ADR-0058): re-hide
        // on every focus gain, which is also after any transient
        // swipe reveal settles. Guarded to focus gained only.
        if (hasFocus) {
            // Both bars: status-only hide was ignored on this OEM
            // (verified on device) — full immersive hide is honored.
            insetsController?.hide(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.navigationBars(),
            )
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
        // (never attached); the temp screenshot is deleted either
        // way (saved captures own their blob copy by now — ADR-0052).
        runCatching { recorder?.stop() }
        tempImagePath?.let { runCatching { File(it).delete() } }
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
        imagePath: String,
        sourceTitle: String,
        pushToTalkSessionId: Long = 0L,
        initialBitmap: ImageBitmap?,
        onRecorderReady: (VoiceRecorder) -> Unit,
        onFinish: () -> Unit,
        onRegisterCancel: ((() -> Unit)?) -> Unit,
        onWindowAlpha: (Float) -> Unit,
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

        // The temp screenshot rides in the intent (ADR-0052): no
        // capture exists until send, so presenting it needs no
        // core open at all.
        LaunchedEffect(imagePath) {
            val f = File(imagePath)
            if (imagePath.isBlank() || !f.isFile) {
                loadError = "Screenshot not found."
            } else {
                imageFile = f
            }
        }

        // Bottom clearance: IME only (ADR-0059). The navigation
        // bar is hidden for the presentation (ADR-0058) and its
        // inset animates to zero during entry — deriving layout
        // from it resized the crop container mid-shrink (visible
        // jank). With the bar hidden the settled nav inset is 0
        // anyway; the dock is invisible until the shrink midpoint,
        // by which the hide has landed.
        val density = LocalDensity.current
        val bottomInset = with(density) {
            WindowInsets.ime.getBottom(density).toDp()
        }
        val sheetSource = remember { MutableInteractionSource() }

        // Entrance + exit motion (ADR-0051): the dock glides up on
        // entry; on send the whole presentation (image + dock)
        // slides right off-screen, then the activity finishes.
        // Animatable-driven (ADR-0052): guaranteed to start at 0 on
        // first frame and animate on entry. ENTRY_SPRING is the
        // gentler MediumLow spec (ADR-0055).
        val dockAnim = remember { Animatable(0f) }
        // Dock entry is sequenced AFTER the shrink (ADR-0057): the
        // screenshot starts shrinking first, and the dock glides
        // in once the shrink passes its midpoint (CropImageArea
        // reports via onShrinkMidway). The 900ms fallback covers
        // the bitmap-never-arrives path (error state), where no
        // shrink ever runs but the dock/Close must still show.
        var dockEntryReady by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(900)
            dockEntryReady = true
        }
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

        // Cancel motion (ADR-0055): dismiss plays the entry
        // backwards with the same spring — the dock glides back
        // down (dockAnim 1 → 0, reusing its entry graphicsLayer)
        // while CropImageArea expands the screenshot back to
        // full-coverage scale. The activity finishes once both
        // legs land (with a fallback timeout for the no-bitmap
        // case, where the image leg never runs). Back arrives via
        // onRegisterCancel (re-registered every recomposition so
        // the handler always sees current busy/exiting state);
        // Back while saving or already exiting/cancelling is
        // ignored.
        var cancelling by remember { mutableStateOf(false) }
        var dockReversed by remember { mutableStateOf(false) }
        var imageReversed by remember { mutableStateOf(false) }
        var cancelFinished by remember { mutableStateOf(false) }
        fun finishCancelOnce() {
            if (!cancelFinished) {
                cancelFinished = true
                onFinish()
            }
        }
        SideEffect {
            onRegisterCancel {
                if (!busy && !exiting && !cancelling) {
                    cancelling = true
                    // A cancel wins over a pending key-lift submit
                    // (ADR-0065): disarm so the release that lands
                    // during the reverse-entry exit cannot save.
                    if (pushToTalkSessionId != 0L) {
                        PushToTalk.disarm(pushToTalkSessionId)
                    }
                }
            }
        }
        DisposableEffect(Unit) {
            onDispose { onRegisterCancel(null) }
        }
        LaunchedEffect(dockEntryReady) {
            if (dockEntryReady && !cancelling) {
                dockAnim.animateTo(1f, ENTRY_SPRING)
            }
        }
        LaunchedEffect(cancelling) {
            if (cancelling) {
                dockAnim.animateTo(0f, ENTRY_SPRING)
                dockReversed = true
            }
        }
        LaunchedEffect(dockReversed, imageReversed) {
            if (dockReversed && imageReversed) finishCancelOnce()
        }
        LaunchedEffect(cancelling) {
            if (cancelling) {
                delay(1200)
                finishCancelOnce()
            }
        }
        val screenWPx = with(density) {
            LocalConfiguration.current.screenWidthDp.dp.toPx()
        }
        // Fixed crop-area height (ADR-0063): full screen height
        // minus the dock's at-rest reserve (56dp row + xs inner
        // vertical padding + sm stadium bottom margin = 72dp).
        // Derived from the CONFIGURATION screen height, not the
        // window/layout height: this window is adjustResize, so
        // opening the keyboard shrinks the window — a weight(1f)
        // crop area shrank/shifted with it (the reported image
        // jump). Anchored at the top with this fixed height, the
        // image area is identical keyboard-open or -closed; the
        // dock overlaid below simply rides the resized window's
        // bottom edge (plus its IME inset padding) up over the
        // image's bottom margin.
        val cropHeightDp =
            LocalConfiguration.current.screenHeightDp.dp -
                (56.dp + EssenciaSpacing.xs * 2 + EssenciaSpacing.sm)

        // Fullscreen black presentation (ADR-0049): the captured
        // screen shrinks into a croppable image on black, with the
        // floating dock underneath it. The surround is always the
        // ExtraDark token (pure black) in every palette. Overlay
        // layout (ADR-0063): crop area top-anchored at fixed
        // height, dock bottom-anchored over it — the two no longer
        // share a weighted column.
        Box(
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
                initialBitmap = initialBitmap,
                crop = crop,
                onCropChange = { crop = it },
                reverseShrink = cancelling,
                onShrinkReversed = { imageReversed = true },
                onShrinkMidway = { dockEntryReady = true },
                onReverseAlpha = onWindowAlpha,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .height(cropHeightDp),
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    // dockAnim.value read HERE (draw phase, ADR-0056):
                    // reading it in composition recomposed the whole
                    // dock — text field included — on every frame of
                    // the glide, which is what made entry lag.
                    .graphicsLayer {
                        val dockProgress = dockAnim.value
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
                        // Same reverse-entry exit as Back (ADR-0055);
                        // with no bitmap loaded the fallback timeout
                        // finishes after the dock leg.
                        onClick = { if (!cancelling) cancelling = true },
                    )
                    return@Column
                }

                if (composerMode == MODE_VOICE) {
                    VoiceComposer(
                        // Hold-to-talk (ADR-0065) arms ONLY a voice
                        // entry: a text entry switched to voice in-sheet
                        // (mic toggle) always submits by tap-send, even
                        // if an armed session id somehow rode along.
                        pushToTalkSessionId =
                            if (initialMode == MODE_VOICE) {
                                pushToTalkSessionId
                            } else {
                                0L
                            },
                        onRecorderReady = onRecorderReady,
                        // Send success exits via the slide-right
                        // animation (ADR-0051), busy guards the dock.
                        onFinish = {
                            if (!cancelling) {
                                busy = true
                                exiting = true
                            }
                        },
                        onSwitchToText = { composerMode = MODE_TEXT },
                        onSave = { file, durationMs, done ->
                            scope.launch {
                                busy = true
                                val cropped = cropScreenshotFile(
                                    imageFile, crop,
                                )
                                var newCaptureId: String? = null
                                val ok = runCatching {
                                    withCore { core ->
                                        // Deferred save (ADR-0052): the
                                        // capture is created now, from
                                        // the (possibly cropped) temp.
                                        val saved = core.saveImageCapture(
                                            (cropped ?: imageFile)!!
                                                .absolutePath,
                                            sourceTitle,
                                            File(
                                                context.filesDir,
                                                "blobs",
                                            ).absolutePath,
                                        )
                                        newCaptureId = saved.id
                                        core.attachAudioToCapture(
                                            saved.id,
                                            file.absolutePath,
                                            durationMs.toULong(),
                                        )
                                    }
                                }.getOrDefault(false)
                                cropped?.delete()
                                val doneId = newCaptureId
                                if (ok && doneId != null) {
                                    AutoProcessQueue.enqueue(
                                        context, doneId,
                                    )
                                }
                                busy = false
                                done(ok && doneId != null)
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
                            enabled = !busy && !cancelling,
                            onClick = { composerMode = MODE_VOICE },
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        EssenciaTextField(
                            value = text,
                            onValueChange = { text = it },
                            placeholder = "Add text about this screenshot…",
                            // Blend into the dock (ADR-0062/0063): same
                            // fill AND border as the dock's
                            // surfaceRaised in every state — no grey
                            // highlight box while typing/focused (the
                            // ADR-0054 strong hairline drew one), and
                            // never the blue focus ring.
                            containerColor = colors.surfaceRaised,
                            focusedBorderColor = colors.surfaceRaised,
                            unfocusedBorderColor = colors.surfaceRaised,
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
                            // Empty text is submittable (ADR-0052): a
                            // blank send saves the (possibly cropped)
                            // screenshot capture with no text attached.
                            enabled = !busy && !cancelling,
                            onClick = {
                                busy = true
                                scope.launch {
                                    val cropped = cropScreenshotFile(
                                        imageFile, crop,
                                    )
                                    var newCaptureId: String? = null
                                    val ok = runCatching {
                                        withCore { core ->
                                            val saved = core.saveImageCapture(
                                                (cropped ?: imageFile)!!
                                                    .absolutePath,
                                                sourceTitle,
                                                File(
                                                    context.filesDir,
                                                    "blobs",
                                                ).absolutePath,
                                            )
                                            newCaptureId = saved.id
                                            if (text.isNotBlank()) {
                                                core.setCaptureText(
                                                    saved.id,
                                                    sharedTextTitle(text),
                                                    sharedTextBody(text),
                                                )
                                            }
                                        }
                                    }.getOrDefault(false)
                                    cropped?.delete()
                                    val doneId = newCaptureId
                                    if (ok && doneId != null) {
                                        AutoProcessQueue.enqueue(
                                            context, doneId,
                                        )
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
        initialBitmap: ImageBitmap?,
        crop: NormRect,
        onCropChange: (NormRect) -> Unit,
        modifier: Modifier = Modifier,
        reverseShrink: Boolean = false,
        onShrinkReversed: () -> Unit = {},
        onShrinkMidway: () -> Unit = {},
        onReverseAlpha: (Float) -> Unit = {},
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
        // Generous black margin around the shrunk image
        // (ADR-0061): xl sides / lg top+bottom — the image sits
        // smaller with breathing room instead of crowding the
        // screen edges and dock. padStartPx/padTopPx below must
        // match these tokens for the alignment math.
        Box(
            modifier = modifier
                .padding(
                    start = EssenciaSpacing.xl,
                    top = EssenciaSpacing.lg,
                    end = EssenciaSpacing.xl,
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
                    var shrinkPrimed by remember { mutableStateOf(false) }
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
                            shrinkPrimed = true
                            shrinkAnim.snapTo(startScale)
                            shrinkAnim.animateTo(1f, ENTRY_SPRING)
                        } else if (shrinkAnim.value != 1f) {
                            // Fit changed mid-entry (the status-bar
                            // inset animating to zero when the bar
                            // hides, ADR-0058): this effect restart
                            // cancelled the spring mid-flight with
                            // the primed flag already set, stranding
                            // the image expanded. Resume toward the
                            // settled fit from the current value.
                            shrinkAnim.animateTo(1f, ENTRY_SPRING)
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
                        EssenciaSpacing.xl.toPx()
                    }
                    val padTopPx = with(density) {
                        EssenciaSpacing.lg.toPx()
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
                    val layerBlock: GraphicsLayerScope.() -> Unit = {
                        val s = shrinkAnim.value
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
                        // Bitmap surface (ADR-0060): drawn once into
                        // a SurfaceView; the shared layerBlock
                        // transform scales the surface in the
                        // compositor. Keyed on the bitmap so the
                        // async-fallback path redraws on arrival.
                        key(bitmap) {
                            BitmapSurfaceView(
                                bitmap = bitmap.asAndroidBitmap(),
                                cornerRadiusPx = with(density) {
                                    // Display corner radius (100px
                                    // @420dpi ≈ 38dp): the a11y
                                    // screenshot fills its corner
                                    // triangles (outside the display
                                    // curve) with SysUI grey — only a
                                    // clip at the display radius
                                    // hides it fully (ADR-0060).
                                    38.dp.toPx()
                                },
                                // Translation via layout offset, NOT
                                // graphicsLayer (ADR-0060 follow-up):
                                // SurfaceView surface placement does
                                // not honor graphicsLayer translation
                                // reliably (exit landing slid), but
                                // follows layout position exactly.
                                // Scale stays in the layer (that part
                                // the surface honors). The offset
                                // lambda reads the animatable in the
                                // layout phase — no recomposition.
                                modifier = Modifier
                                    .fillMaxSize()
                                    .offset {
                                        val s = shrinkAnim.value
                                        val f = if (startScale > 1f) {
                                            ((s - 1f) / (startScale - 1f))
                                                .coerceIn(0f, 1f)
                                        } else {
                                            0f
                                        }
                                        IntOffset(
                                            (f * alignDx).roundToInt(),
                                            (f * alignDy).roundToInt(),
                                        )
                                    }
                                    .graphicsLayer {
                                        val s = shrinkAnim.value
                                        scaleX = s
                                        scaleY = s
                                    },
                            )
                        }
                        // Crop overlay (dims/frame/handles below),
                        // transformed identically to the surface.
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(38.dp))
                                .graphicsLayer(layerBlock),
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
                                    val s = shrinkAnim.value
                                    val f = if (startScale > 1f) {
                                        ((s - 1f) / (startScale - 1f))
                                            .coerceIn(0f, 1f)
                                    } else {
                                        0f
                                    }
                                    val w = (1.dp.toPx() * (1f - f) / s)
                                        .coerceAtLeast(0f)
                                    if (w > 0f) {
                                        // Rounded frame corners
                                        // (ADR-0061): display radius
                                        // at full-frame, gentler
                                        // radius for partial crops.
                                        val radiusPx = frameRadiusDp.toPx()
                                            .coerceAtMost(
                                                minOf(size.width, size.height) / 2f,
                                            )
                                        drawRoundRect(
                                            color = colors.essentialYellow,
                                            topLeft = Offset.Zero,
                                            size = size,
                                            cornerRadius = CornerRadius(
                                                radiusPx, radiusPx,
                                            ),
                                            style = Stroke(width = w),
                                        )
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
        // Hold-to-talk session (ADR-0065); 0 = classic tap-send.
        // Non-zero only for a voice entry begun while its key was
        // still held — the key-lift submits via [submitRecording].
        pushToTalkSessionId: Long = 0L,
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
        var submitted by remember { mutableStateOf(false) }
        var recordingFile by remember { mutableStateOf<File?>(null) }

        // Single submit path (ADR-0065): the yellow send button and
        // the hold-to-talk key-lift both land here — stop, finalize
        // the WAV, save+attach, exit. Guarded to run once per
        // recording. A failed save resets the guards (the recorder
        // is already stopped, so the send stays disabled and Back
        // dismisses — the pre-ADR-0065 failure behavior, unchanged).
        fun submitRecording() {
            if (submitted || saving) return
            val file = recordingFile ?: return
            if (!recording) return
            submitted = true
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
                        submitted = false
                    }
                }
            }
        }
        val submitLatest by rememberUpdatedState { submitRecording() }

        // Recording-start hook shared by both permission paths: if
        // the key was already lifted while the screenshot/recording
        // was getting going (latched release), submit right away.
        fun onRecordingStarted(file: File) {
            recordingFile = file
            recording = true
            if (
                pushToTalkSessionId != 0L &&
                PushToTalk.isReleased(pushToTalkSessionId)
            ) {
                submitRecording()
            }
        }

        // Hold-to-talk observer (ADR-0065): the armed key's lift
        // submits exactly like the send button. Leaving voice mode
        // (mode switch / cancel / dispose) removes this collector
        // and disarms below, so a later lift can never submit a
        // text-mode composer.
        if (pushToTalkSessionId != 0L) {
            LaunchedEffect(pushToTalkSessionId) {
                PushToTalk.state.collect { s ->
                    if (
                        s.sessionId == pushToTalkSessionId && s.released
                    ) {
                        submitLatest()
                    }
                }
            }
            DisposableEffect(pushToTalkSessionId) {
                onDispose { PushToTalk.disarm(pushToTalkSessionId) }
            }
        }

        val permissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                startRecording(recorder) { file -> onRecordingStarted(file) }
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
                startRecording(recorder) { file -> onRecordingStarted(file) }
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
                // Live timer + yellow square-segment level meter in
                // the middle (ADR-0048/0053, desktop recording strip
                // order), replacing the old single red dot. No hint
                // label (ADR-0053): timer + meter + send say it all.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = dev.essencia.mobile.home.formatElapsed(elapsedMs),
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    RecordingLevelMeter(level)
                }
                // Yellow send = stop + attach (ADR-0042); it takes the
                // Stop button's old place and action. Hold-to-talk
                // entries submit through the same path on key-lift
                // (ADR-0065) — the button stays as the fallback.
                ComposerSendButton(
                    enabled = recording && !saving,
                    onClick = { submitRecording() },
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
private fun BitmapSurfaceView(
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
