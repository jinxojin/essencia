package dev.essencia.mobile.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.R
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.theme.EssenciaTokens
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import java.io.File
import java.io.FileOutputStream

/**
 * Entrance/cancel spring (ADR-0051/0052, gentler per ADR-0055):
 * critically damped (no overshoot, mobile motion law) at
 * MediumLow stiffness — slightly smoother than the original
 * Medium. The exact same spec drives the cancel reversal, so
 * dismiss is the entry played backwards.
 */
internal val ENTRY_SPRING = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = Spring.StiffnessMediumLow,
)

/**
 * Parallel send-exit choreography (ADR-0051 amendment,
 * 2026-12-21): three layers leave concurrently — the dock glides out
 * (0–200ms), the shrunk screenshot slides (55–285ms), and the
 * stationary black backdrop fades underneath (115–285ms). The host
 * finishes the instant the last layer lands — [exitWindowMs]. Pure
 * constants so the ordering invariants are unit-testable.
 */
internal const val EXIT_DOCK_DURATION_MS = 200
internal const val EXIT_IMAGE_DELAY_MS = 55
internal const val EXIT_IMAGE_DURATION_MS = 230
internal const val EXIT_BACKDROP_DELAY_MS = 115
internal const val EXIT_BACKDROP_DURATION_MS = 170
internal const val EXIT_TOTAL_DURATION_MS = 285

/**
 * Send-exit window in ms (ADR-0051 amendment, 2026-12-21): the exit
 * effect runs the layers as parallel jobs and closes exactly when the
 * last one lands — no trailing dead-wait delay (the old sequential
 * delay(55)+delay(60)+delay(285) hung 400ms past the 285ms landing).
 * No-image entries have no image/backdrop layers: the dock alone
 * closes them. Pure — unit-tested.
 */
internal fun exitWindowMs(noImageEntry: Boolean): Int =
    if (noImageEntry) EXIT_DOCK_DURATION_MS else maxOf(
        EXIT_DOCK_DURATION_MS,
        EXIT_IMAGE_DELAY_MS + EXIT_IMAGE_DURATION_MS,
        EXIT_BACKDROP_DELAY_MS + EXIT_BACKDROP_DURATION_MS,
    )

/**
 * Process-scoped send scope (ADR-0051 amendment, 2026-12-21):
 * rememberCoroutineScope cancels on composition dispose — the exit
 * window closes at [exitWindowMs] possibly mid-JPEG/SQLite, stranding
 * the save. This scope outlives the activity that started the send.
 */
private val composerSendScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Cancel-finish gate (ADR-0051 amendment, 2026-12-21): both reverse
 * legs must land — except on no-image entries, where the image leg
 * never runs (no CropImageArea to reverse) and the dock leg alone
 * finishes the cancel; the old gate hung there until the 1200ms
 * fallback timeout.
 */
internal fun shouldFinishCancel(
    dockReversed: Boolean,
    imageReversed: Boolean,
    noImageEntry: Boolean,
): Boolean = if (noImageEntry) dockReversed else dockReversed && imageReversed

/**
 * Composer bottom clearance (ADR-0051 amendment, 2026-12-21): the IME
 * inset plus the navigation-bar inset only for overlay hosts
 * ([respectNavigationBarInset]) — their windows draw beside the live
 * nav bar, while the Activity host hides it (ADR-0058) and keeps
 * IME-only clearance. Max-of keeps the two from stacking while the
 * keyboard is up (the IME inset already spans the nav area).
 */
internal fun composerBottomInsetPx(
    imeBottomPx: Float,
    navBottomPx: Float,
    respectNavigationBarInset: Boolean,
): Float = maxOf(imeBottomPx, if (respectNavigationBarInset) navBottomPx else 0f)

/**
 * Text-send save path (ADR-0051 amendment, 2026-12-21): the save and
 * its temp-file cleanup run under [NonCancellable], so a Back/cancel
 * landing mid-save cannot strand the busy guard or leak the cropped
 * temp JPEG. Returns the saved capture id, or null on any failure.
 */
internal suspend fun submitTextCapture(
    context: Context,
    imageFile: File?,
    inMemoryBitmap: Bitmap?,
    crop: NormRect,
    hasImage: Boolean,
    text: String,
    sourceTitle: String,
): String? = withContext(NonCancellable) {
    val resolvedImage = resolveSendImageFile(
        context, imageFile, inMemoryBitmap, crop,
    )
    var newCaptureId: String? = null
    val ok = runCatching {
        withCore(context) { core ->
            if (!hasImage) {
                // No-screenshot text entry (widget, ADR-0097): the
                // typed text IS the capture — a standalone http(s) URL
                // saves as kind='web' with links[], other text saves
                // as a note (shared intake).
                newCaptureId = saveSharedTextCapture(core, text).id
            } else {
                val saved = core.saveImageCapture(
                    resolvedImage?.first?.absolutePath
                        ?: error(
                            "screenshot text entry without an image file",
                        ),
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
        }
    }.getOrDefault(false)
    if (resolvedImage?.second == true) {
        resolvedImage.first.delete()
    }
    if (ok) newCaptureId else null
}

/**
 * Voice-send save path (ADR-0051 amendment, 2026-12-21): the
 * frame-1 exit calls the dock's done(true) before this save runs —
 * the finalized WAV is protected by the dock's saveSucceeded flag —
 * and the save plus its temp-file cleanup run under
 * [NonCancellable] on the process-scoped send scope, so Back/cancel
 * or the exit window landing mid-save cannot strand it or leak the
 * cropped temp JPEG. Returns the saved capture id, or null on any
 * failure.
 */
internal suspend fun submitVoiceCapture(
    context: Context,
    file: File,
    durationMs: Long,
    imageFile: File?,
    inMemoryBitmap: Bitmap?,
    crop: NormRect,
    hasImage: Boolean,
    sourceTitle: String,
): String? = withContext(NonCancellable) {
    val resolvedImage = resolveSendImageFile(
        context, imageFile, inMemoryBitmap, crop,
    )
    var newCaptureId: String? = null
    val ok = runCatching {
        withCore(context) { core ->
            if (!hasImage) {
                // No-screenshot voice entry (widget, ADR-0097):
                // the voice note IS the capture.
                val saved = core.saveVoiceNote(
                    title = sourceTitle.ifBlank { "Voice note" },
                    audioPath = file.absolutePath,
                    durationMs = durationMs.toULong(),
                    blobDir = File(
                        context.filesDir,
                        "blobs",
                    ).absolutePath,
                )
                newCaptureId = saved.id
            } else {
                // Deferred save (ADR-0052): the capture is created
                // from the (possibly cropped) temp, then the
                // finalized WAV attaches.
                val saved = core.saveImageCapture(
                    resolvedImage?.first?.absolutePath
                        ?: error(
                            "screenshot voice entry without an image file",
                        ),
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
                    File(
                        context.filesDir,
                        "blobs",
                    ).absolutePath,
                )
            }
        }
    }.getOrDefault(false)
    if (resolvedImage?.second == true) {
        resolvedImage.first.delete()
    }
    if (ok) newCaptureId else null
}


/**
 * Crops the saved screenshot to the user's selection (ADR-0049)
 * into a temp JPEG, or `null` when the crop is the full frame
 * (keep the original blob untouched). Caller owns cleanup;
 * the core copies the bytes into the blob store on replace.
 */
internal suspend fun cropScreenshotFile(
    context: Context,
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
                    context.cacheDir,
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
internal suspend fun withCore(context: Context, block: (CoreHandle) -> Unit): Boolean =
    withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val stored = DeviceIdentityStore(appContext).load()
            ?: return@withContext false
        val core = CoreHandle.open(
            File(appContext.filesDir, "essencia.db").absolutePath,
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

/**
 * Composer send-path auto-process enqueue (ADR-0010): enqueues only when
 * the user has automatic processing enabled — the same gate as
 * [AutoProcessQueue.isEnabled] used by CaptureProcessor.maybeAutoProcess
 * and EssentialKeyService. Pure helper so JVM tests can pin the disabled
 * path (the composable itself needs Android).
 */
internal fun enqueueAutoProcessIfEnabled(
    isEnabled: () -> Boolean,
    enqueue: () -> Unit,
) {
    if (isEnabled()) enqueue()
}


/**
 * Materialises the image file to hand to `core.saveImageCapture(...)` on Send:
 * - For the in-memory overlay path ([inMemoryBitmap] != null), compresses the
 *   (optionally cropped) bitmap to a temp JPEG in `cacheDir` **only on Send**,
 *   so Cancel/Back writes zero bytes to disk.
 * - For the Activity fallback path ([imageFile] != null), crops to a temp JPEG
 *   only when [crop] is smaller than the full frame.
 */
internal suspend fun resolveSendImageFile(
    context: Context,
    imageFile: File?,
    inMemoryBitmap: Bitmap?,
    crop: NormRect,
): Pair<File, Boolean>? = withContext(Dispatchers.IO) {
    if (inMemoryBitmap != null && !inMemoryBitmap.isRecycled) {
        return@withContext runCatching {
            val target = if (crop.isFull()) {
                inMemoryBitmap
            } else {
                val px = cropToPixels(crop, inMemoryBitmap.width, inMemoryBitmap.height)
                Bitmap.createBitmap(
                    inMemoryBitmap,
                    px.left,
                    px.top,
                    px.width,
                    px.height,
                )
            }
            val out = File(
                context.cacheDir,
                "overlay-send-${System.currentTimeMillis()}.jpg",
            )
            try {
                FileOutputStream(out).use { stream ->
                    target.compress(Bitmap.CompressFormat.JPEG, 90, stream)
                }
            } finally {
                if (target !== inMemoryBitmap) target.recycle()
            }
            out to true
        }.getOrNull()
    }
    if (imageFile == null) return@withContext null
    val cropped = cropScreenshotFile(context, imageFile, crop)
    if (cropped != null) cropped to true else imageFile to false
}

/**
 * Pure helper distinguishing text/voice-only composer entries from screenshot
 * entries across both file-path ([CaptureComposerActivity]) and in-memory
 * ([OverlayComposeHost] / `VoiceInteractionSession`) hosts.
 */
internal fun hasComposerImage(
    imagePath: String,
    hasInMemoryBitmap: Boolean,
): Boolean = imagePath.isNotBlank() || hasInMemoryBitmap

internal fun composerTextPlaceholder(hasImage: Boolean): String =
    if (hasImage) "Add text about this screenshot…" else "Write a note…"

@Composable
internal fun ComposerContent(
    initialMode: String,
    imagePath: String,
    sourceTitle: String,
    pushToTalkSessionId: Long = 0L,
    initialBitmap: ImageBitmap?,
    inMemoryBitmap: Bitmap? = null,
    showCloseButton: Boolean = false,
    outlineOrigin: OutlineOrigin = OutlineOrigin.DEFAULT,
    // Overlay hosts draw beside the live navigation bar and must
    // clear it; the Activity host hides the bar (ADR-0058) and keeps
    // the IME-only clearance (ADR-0059). Default false.
    respectNavigationBarInset: Boolean = false,
    onRecorderReady: (VoiceRecorder) -> Unit,
    onFinish: () -> Unit,
    onRegisterCancel: ((() -> Unit)?) -> Unit,
    onWindowAlpha: (Float) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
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

    // No-screenshot entry (widget/shortcut, ADR-0097): the dock
    // floats over whatever is behind the translucent window —
    // no black surround, no crop area (field-reported: the
    // black void read as a broken capture).
    val hasImage = hasComposerImage(imagePath, inMemoryBitmap != null)
    val noImageEntry = !hasImage
    val displayBitmap = remember(initialBitmap, inMemoryBitmap) {
        initialBitmap ?: inMemoryBitmap?.takeUnless { it.isRecycled }?.asImageBitmap()
    }

    // The temp screenshot rides in the intent (ADR-0052) or directly in
    // memory for overlay hosts: no capture exists until send, so presenting
    // it needs no core open at all.
    LaunchedEffect(imagePath, inMemoryBitmap) {
        if (inMemoryBitmap != null) {
            imageFile = null
            loadError = null
        } else if (imagePath.isBlank()) {
            // No-screenshot entry (homescreen widget shortcuts,
            // ADR-0097): text/voice capture with no image attached.
            // imageFile stays null; saves branch on it below.
            imageFile = null
            loadError = null
        } else {
            val f = File(imagePath)
            if (!f.isFile) {
                loadError = "Screenshot not found."
            } else {
                imageFile = f
                loadError = null
            }
        }
    }

    // Density for the synchronous viewport seed below. The IME/nav
    // bottom clearance (ADR-0059 + ADR-0051 amendment, 2026-12-21) is
    // deliberately NOT read here: it lives in [DockInsetColumn] so
    // every IME frame invalidates only the dock wrapper — a
    // composition-phase inset read here recomposed this scope (and the
    // CropImageArea sharing it) on every IME animation frame.
    val density = LocalDensity.current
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
        // No-screenshot entries have no shrink to sequence after:
        // show the dock immediately (screenshot path unchanged).
        delay(if (noImageEntry) 0L else 900L)
        dockEntryReady = true
    }
    var exiting by remember { mutableStateOf(false) }
    // Three-layer parallel exit (ADR-0051 amendment, 2026-12-21):
    // dock glides out 0–200ms, shrunk image slides right 55–285ms,
    // stationary black backdrop fades 115–285ms. The coroutineScope
    // joins all layer jobs, so the window closes the instant the last
    // layer lands — 285ms with an image, 200ms for no-image entries,
    // and never the old trailing dead wait.
    val exitDockAnim = remember { Animatable(0f) }
    val exitImageAnim = remember { Animatable(0f) }
    val exitBackdropAnim = remember { Animatable(0f) }
    LaunchedEffect(exiting) {
        if (exiting) {
            coroutineScope {
                launch {
                    exitDockAnim.animateTo(
                        1f,
                        tween(EXIT_DOCK_DURATION_MS, easing = FastOutLinearInEasing),
                    )
                }
                if (!noImageEntry) {
                    launch {
                        delay(EXIT_IMAGE_DELAY_MS.toLong())
                        exitImageAnim.animateTo(
                            1f,
                            tween(EXIT_IMAGE_DURATION_MS, easing = FastOutLinearInEasing),
                        )
                    }
                    launch {
                        delay(EXIT_BACKDROP_DELAY_MS.toLong())
                        exitBackdropAnim.animateTo(
                            1f,
                            tween(
                                EXIT_BACKDROP_DURATION_MS,
                                easing = FastOutSlowInEasing,
                            ),
                        )
                    }
                }
                // Concurrent window wait (not a trailing dead wait):
                // the layers above animate in parallel, and this only
                // holds the finish until [exitWindowMs].
                delay(exitWindowMs(noImageEntry).toLong())
            }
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
    var entryRevealed by remember { mutableStateOf(false) }
    fun revealEntryOnce() {
        if (!entryRevealed && !cancelling && !exiting) {
            entryRevealed = true
            onWindowAlpha(1f)
        }
    }
    LaunchedEffect(noImageEntry, loadError) {
        if (noImageEntry || loadError != null) {
            revealEntryOnce()
        }
    }
    LaunchedEffect(Unit) {
        if (!noImageEntry) {
            delay(200L)
            revealEntryOnce()
        }
    }
    fun finishCancelOnce() {
        if (!cancelFinished) {
            cancelFinished = true
            onFinish()
        }
    }
    fun triggerCancel() {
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
    SideEffect {
        onRegisterCancel { triggerCancel() }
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
            // Clear the dock faster than the screenshot expands back to full screen.
            dockAnim.animateTo(0f, tween(150, easing = FastOutSlowInEasing))
            dockReversed = true
        }
    }
    LaunchedEffect(dockReversed, imageReversed) {
        // No-image cancels finish on the dock leg alone — the image
        // leg never runs there (the old gate hung until the 1200ms
        // fallback; ADR-0051 amendment, 2026-12-21).
        if (shouldFinishCancel(dockReversed, imageReversed, noImageEntry)) {
            finishCancelOnce()
        }
    }
    LaunchedEffect(cancelling) {
        if (cancelling) {
            delay(1200)
            finishCancelOnce()
        }
    }
    // Real full-display viewport (ADR-0051 amendment, 2026-12-21):
    // seeded SYNCHRONOUSLY from the window's current metrics (API 30+;
    // minSdk 31 — the configuration is the below-API-30 fallback) so
    // the very first frame already carries the real exit-slide width
    // and crop geometry (the old LaunchedEffect(Unit) seeded 0f and
    // raced the entry). Max-latched on size change below: the
    // adjustResize keyboard shrink can never shorten the exit
    // translation, and a rotation to a larger orientation re-latches
    // up from the fresh metrics.
    val configuration = LocalConfiguration.current
    val initialViewportPx = remember(context, density, configuration) {
        val metrics = context.getSystemService(WindowManager::class.java)
            ?.currentWindowMetrics
        if (metrics != null) {
            metrics.bounds.width().toFloat() to metrics.bounds.height().toFloat()
        } else {
            with(density) {
                configuration.screenWidthDp.dp.toPx() to
                    configuration.screenHeightDp.dp.toPx()
            }
        }
    }
    var viewportWPx by remember { mutableStateOf(initialViewportPx.first) }
    var viewportHPx by remember { mutableStateOf(initialViewportPx.second) }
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
            // Tap-outside dismiss on no-image entries (ADR-0051
            // amendment, 2026-12-21): with nothing to save, a tap on
            // the transparent surround is Back. The dock consumes its
            // own taps first, so this only fires outside the sheet.
            .then(
                if (noImageEntry) {
                    Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = !busy && !exiting && !cancelling,
                    ) { triggerCancel() }
                } else {
                    Modifier
                },
            )
            .onSizeChanged { size ->
                // Max-latch: the keyboard-open resize only shrinks
                // this; the full-display value wins for the exit
                // translation and the crop geometry.
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                if (w > viewportWPx) viewportWPx = w
                if (h > viewportHPx) viewportHPx = h
            },
    ) {
        if (!noImageEntry) {
            // Stationary backdrop (layer 3, ADR-0051 amendment,
            // 2026-12-21): the black surround only fades — it never
            // translates. The fade reads exitBackdropAnim HERE (draw
            // phase); a composition-phase `.background(... .copy(alpha
            // = 1f - value))` read recomposed the entire tree on every
            // frame of the exit at 120 Hz.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = 1f - exitBackdropAnim.value }
                    .background(EssenciaTokens.ExtraDark.background),
            )
            CropImageArea(
                imageFile = imageFile,
                initialBitmap = displayBitmap,
                crop = crop,
                onCropChange = { crop = it },
                reverseShrink = cancelling,
                exiting = exiting,
                viewportWidthPx = viewportWPx,
                viewportHeightPx = viewportHPx,
                onShrinkReversed = { imageReversed = true },
                onShrinkMidway = { dockEntryReady = true },
                onEntryReady = { revealEntryOnce() },
                onReverseAlpha = onWindowAlpha,
                outlineOrigin = outlineOrigin,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    // Shrunk-image exit (layer 2, ADR-0051 amendment,
                    // 2026-12-21): the fitted screenshot slides right
                    // after the dock, before the backdrop fades.
                    .graphicsLayer {
                        translationX = exitImageAnim.value * viewportWPx
                    }
                    .fillMaxWidth()
                    .height(cropHeightDp),
            )
        }
        if (showCloseButton) {
            // Lock-screen escape hatch: Keyguard blocks Home swipe-up and may
            // suppress Back gesture delivery to overlay windows, so show a
            // subtle dismiss control whenever the screen is locked.
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = EssenciaSpacing.xxl, end = EssenciaSpacing.md)
                    // Fades out with the dock on the send-exit
                    // (draw phase, ADR-0056): the escape hatch
                    // never outlives the dock it dismisses.
                    .graphicsLayer { alpha = dockAnim.value * (1f - exitDockAnim.value) }
                    .size(EssenciaSpacing.xxl)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.65f))
                    .semantics { contentDescription = "Close" }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = !busy && !exiting && !cancelling,
                    ) { triggerCancel() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(EssenciaSpacing.lg),
                )
            }
        }
        // Dock host owning the IME/nav bottom clearance (ADR-0059 +
        // ADR-0051 amendment, 2026-12-21): the inset reads live inside
        // the wrapper only, and freeze at the exit-start value when
        // exiting flips true so the IME hide cannot slide the dock
        // mid-exit. Everything else rides the wrapper's modifier.
        DockInsetColumn(
            exiting = exiting,
            respectNavigationBarInset = respectNavigationBarInset,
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
                    // Dock exit (layer 1, ADR-0051 amendment,
                    // 2026-12-21): glides right + fades in the first
                    // 200ms of the send-exit window.
                    translationX = exitDockAnim.value * viewportWPx
                    alpha = dockProgress * (1f - exitDockAnim.value)
                }
                // Floating dock margins (ADR-0046), mirroring the
                // search dock: detached from the screen edges by
                // token margins — md sides, sm below the sheet
                // (on top of the IME/nav clearance above).
                .padding(
                    start = EssenciaSpacing.md,
                    end = EssenciaSpacing.md,
                    bottom = EssenciaSpacing.sm,
                )
                // Yellow stadium bar (ADR-0094 rework after the
                // official Essential Space composer): the whole
                // bar is the one Execute surface, ink on yellow
                // throughout — no hairline needed on the fill.
                .clip(CircleShape)
                .background(colors.essentialYellow, CircleShape)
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
            val currentLoadError = loadError
            if (currentLoadError != null) {
                Text(
                    currentLoadError,
                    color = colors.essentialYellowInk,
                    fontSize = EssenciaTypeSizes.body,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                EssenciaButton(
                    label = "Close",
                    variant = EssenciaButtonVariant.Secondary,
                    modifier = Modifier.fillMaxWidth(),
                    // Same reverse-entry exit as Back (ADR-0055);
                    // with no bitmap loaded the fallback timeout
                    // finishes after the dock leg.
                    onClick = { if (!cancelling) cancelling = true },
                )
                return@DockInsetColumn
            }

            if (composerMode == CaptureComposerActivity.MODE_VOICE) {
                VoiceComposer(
                    hasImage = hasImage,
                    // Hold-to-talk (ADR-0065) arms ONLY a voice
                    // entry: a text entry switched to voice in-sheet
                    // (mic toggle) always submits by tap-send, even
                    // if an armed session id somehow rode along.
                    pushToTalkSessionId =
                        if (initialMode == CaptureComposerActivity.MODE_VOICE) {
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
                    onSwitchToText = { composerMode = CaptureComposerActivity.MODE_TEXT },
                    onSave = { file, durationMs, done ->
                        // Frame-1 exit (ADR-0051 amendment,
                        // 2026-12-21): done(true) flips the dock's
                        // saveSucceeded synchronously BEFORE
                        // onFinish() sets exiting, so the finalized
                        // WAV is never deleted by onDispose and the
                        // dock glides out on the very next frame —
                        // the JPEG/SQLite save never gates the exit
                        // choreography. Snapshot the composer state
                        // the save needs: the window closes at
                        // [exitWindowMs] while the save still runs.
                        busy = true
                        done(true)
                        val appContext = context.applicationContext
                        val snapshotImageFile = imageFile
                        val snapshotCrop = crop
                        // Process-scoped save (composerSendScope):
                        // rememberCoroutineScope would cancel on
                        // dispose — the activity finishes at
                        // exit-end, possibly mid-JPEG/SQLite.
                        composerSendScope.launch {
                            val doneId = submitVoiceCapture(
                                appContext, file, durationMs,
                                snapshotImageFile, inMemoryBitmap,
                                snapshotCrop, hasImage, sourceTitle,
                            )
                            if (doneId != null) {
                                enqueueAutoProcessIfEnabled(
                                    isEnabled = { AutoProcessQueue.isEnabled(appContext) },
                                    enqueue = { AutoProcessQueue.enqueue(appContext, doneId) },
                                )
                                AutoSync.schedule(appContext)
                            } else {
                                // Honest failure feedback (ADR-0051
                                // amendment, 2026-12-21): the save
                                // failed and the composer is already
                                // exited — post to the main thread
                                // (this scope is IO) so the toast
                                // reaches the user over the app behind.
                                Handler(Looper.getMainLooper()).post {
                                    AppToasts.notify(
                                        appContext,
                                        "Capture could not be saved.",
                                    )
                                }
                            }
                        }
                    },
                )
            } else {
                // Message-composer row (ADR-0042): mode toggle on
                // the left, the field filling the middle, the
                // yellow send icon on the right. No header, no
                // Cancel — tap outside or Back dismisses.
                // IME Send/Done and the send icon land in one
                // path (ADR-0051 amendment, 2026-12-21).
                val focusRequester = remember { FocusRequester() }
                LaunchedEffect(noImageEntry, composerMode) {
                    // No-image text entries open with the keyboard
                    // up (widget quick capture, ADR-0097): nothing
                    // else in the window is focusable.
                    if (
                        noImageEntry &&
                        composerMode == CaptureComposerActivity.MODE_TEXT
                    ) {
                        focusRequester.requestFocus()
                    }
                }
                fun submitTextDraft() {
                    if (busy || exiting || cancelling) return
                    if (!hasImage && text.isBlank()) {
                        // No-screenshot entry with nothing
                        // typed (widget, ADR-0097): there
                        // is no screenshot to save either,
                        // so send just dismisses.
                        exiting = true
                        return
                    }
                    // Frame-1 exit (ADR-0051 amendment,
                    // 2026-12-21): the dock slides out on the very
                    // next frame — the save never gates the exit
                    // choreography. Snapshot the composer state the
                    // save needs: the window closes at
                    // [exitWindowMs] while the save still runs.
                    busy = true
                    exiting = true
                    val appContext = context.applicationContext
                    val snapshotImageFile = imageFile
                    val snapshotCrop = crop
                    val snapshotText = text
                    // Process-scoped save (composerSendScope):
                    // rememberCoroutineScope would cancel on dispose
                    // — the activity finishes at exit-end, possibly
                    // mid-JPEG/SQLite.
                    composerSendScope.launch {
                        val doneId = submitTextCapture(
                            appContext, snapshotImageFile, inMemoryBitmap,
                            snapshotCrop, hasImage, snapshotText, sourceTitle,
                        )
                        if (doneId != null) {
                            enqueueAutoProcessIfEnabled(
                                isEnabled = { AutoProcessQueue.isEnabled(appContext) },
                                enqueue = { AutoProcessQueue.enqueue(appContext, doneId) },
                            )
                            AutoSync.schedule(appContext)
                        } else {
                            // Honest failure feedback (ADR-0051
                            // amendment, 2026-12-21): the save
                            // failed — post to the main thread (this
                            // scope is IO) so the pill/Toast reaches
                            // the user over the app behind.
                            Handler(Looper.getMainLooper()).post {
                                AppToasts.notify(
                                    appContext,
                                    "Capture could not be saved.",
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ComposerModeToggle(
                        iconRes = R.drawable.ic_microphone,
                        description = "Voice input",
                        enabled = !busy && !cancelling && !exiting,
                        tint = colors.essentialYellowInk,
                        onClick = { composerMode = CaptureComposerActivity.MODE_VOICE },
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    EssenciaTextField(
                        value = text,
                        // Input ignored while a save is in flight or
                        // the exit/cancel choreography runs (ADR-0051
                        // amendment, 2026-12-21) — but the field
                        // itself stays ENABLED: disabling it mid-save
                        // collapsed the IME and jumped the dock, so it
                        // keeps focus through the exit.
                        onValueChange = {
                            if (!busy && !exiting && !cancelling) text = it
                        },
                        placeholder = composerTextPlaceholder(hasImage),
                        // Blend into the bar (ADR-0062/0063,
                        // recoloured ADR-0094): same fill AND
                        // border as the dock's yellow in every
                        // state — no highlight box while
                        // typing/focused, never the blue focus
                        // ring — with ink text/cursor/placeholder
                        // so it reads in every palette.
                        containerColor = colors.essentialYellow,
                        focusedBorderColor = colors.essentialYellow,
                        unfocusedBorderColor = colors.essentialYellow,
                        textColor = colors.essentialYellowInk,
                        placeholderColor = colors.essentialYellowInk,
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Send,
                        ),
                        keyboardActions = KeyboardActions(
                            onSend = { submitTextDraft() },
                            onDone = { submitTextDraft() },
                        ),
                        // Single line (ADR-0042): the narrower field
                        // would otherwise wrap the placeholder to
                        // two lines when empty, growing the sheet
                        // vs. its typed/voice heights.
                        singleLine = true,
                        // Capped at 56.dp like the search field
                        // (ADR-0047): uncapped, the placeholder's
                        // line height measures ~60dp, making the
                        // text dock taller than voice/search.
                        // focusRequester: no-image text entries
                        // auto-open with the keyboard (ADR-0051
                        // amendment, 2026-12-21) — the M3 field
                        // takes the requester via its modifier.
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(max = 56.dp)
                            .focusRequester(focusRequester),
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    ComposerSendButton(
                        // Empty text is submittable (ADR-0052): a
                        // blank send saves the (possibly cropped)
                        // screenshot capture with no text attached.
                        enabled = !busy && !cancelling && !exiting,
                        onClick = { submitTextDraft() },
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
 * Dock host owning the IME/nav bottom clearance (ADR-0059 +
 * ADR-0051 amendment, 2026-12-21): the inset is read ONLY inside this
 * dock-only wrapper, so IME show/hide frames invalidate the wrapper —
 * never [ComposerContent] or the CropImageArea sharing its scope (the
 * body-level read recomposed both on every IME frame). The inset
 * freezes at its exit-start value the moment [exiting] flips true —
 * the remember keyed on it captures that frame's value — so the IME's
 * hide animation cannot slide the dock mid-exit.
 */
@Composable
private fun DockInsetColumn(
    exiting: Boolean,
    respectNavigationBarInset: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val liveInsetDp = with(density) {
        composerBottomInsetPx(
            imeBottomPx = WindowInsets.ime.getBottom(density).toFloat(),
            navBottomPx =
                WindowInsets.navigationBars.getBottom(density).toFloat(),
            respectNavigationBarInset = respectNavigationBarInset,
        ).toDp()
    }
    // Frozen at the exit-start value (ADR-0051 amendment,
    // 2026-12-21): re-captured only when exiting flips, so the IME
    // hide's per-frame inset changes cannot move the dock.
    val frozenExitInsetDp = remember(exiting) {
        if (exiting) liveInsetDp else null
    }
    Column(
        // The clearance goes BEFORE the passed dock chrome: padding
        // chained AFTER .background/.clip does not shrink the yellow
        // stadium's bounds — it only insets the content — so with the
        // keyboard up the inset space would be painted into the
        // CircleShape fill and the 64dp bar would render as a huge
        // circle. First-position keeps the bar above the keyboard.
        modifier = Modifier
            .padding(bottom = frozenExitInsetDp ?: liveInsetDp)
            .then(modifier),
        content = content,
    )
}
