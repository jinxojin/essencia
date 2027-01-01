package dev.essencia.mobile.capture

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaMotion
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaTokens
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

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
    // Meeting Mode handoff (ADR-0111 fast entry, Slice 6 + Android 14+
    // safe rework): fires on the main thread after the recorded WAV was
    // finalized — [seedWavPath] is its absolute path, null when the
    // recording never wrote a file. The host launches the app with the
    // path (EXTRA_MEETING_SEED_WAV_PATH); the opened activity seeds the
    // service from the foreground, because a background overlay may not
    // call startForegroundService itself. Default no-op keeps hosts
    // compiling; they still get the opened meeting surface.
    onMeetingHandoff: (seedWavPath: String?) -> Unit = {},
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
    // Meeting Mode handoff (Slice 6, ADR-0111 fast entry): set once the
    // live voice recording was seeded into MeetingRecorderService.
    // VoiceComposer's dispose and any late background start both honor
    // it, so the seed is never deleted while the service copies it
    // (zero lost words).
    var meetingHandoffStarted by remember { mutableStateOf(false) }
    // The voice slot's recorder — captured through the wrapped
    // onRecorderReady so the handoff can stop and seed it.
    val voiceRecorderRef = remember { mutableStateOf<VoiceRecorder?>(null) }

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
        // No-screenshot entries sequence after the decoupled outline
        // wrap instead: it reports at its midpoint (~130ms); this
        // 400ms leg is only the fallback so the dock never stalls.
        // Screenshot path unchanged (900ms bitmap-never-arrives cover).
        delay(if (noImageEntry) 400L else 900L)
        dockEntryReady = true
    }
    var exiting by remember { mutableStateOf(false) }
    // True when the only thing "submitted" was an empty no-image
    // dismiss (2026-12-24 audit): the send button must never flash its
    // checkmark for a send that saved nothing.
    var emptyDismiss by remember { mutableStateOf(false) }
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
    // Meeting Mode handoff (Slice 6, ADR-0111 fast entry + Android 14+
    // safe rework): finalize the live voice recording with zero lost
    // words — disarm any held key, finalize the WAV off the main
    // thread, drop the temp screenshot, then hand the seed's path to
    // the host. The host launches the app with the path and the opened
    // activity seeds the service from the foreground (a background
    // overlay may not call startForegroundService itself). The latch
    // lands first, so VoiceComposer's dispose and any late start both
    // treat the WAV as consumed and never delete it mid-copy.
    fun startMeetingHandoff() {
        if (busy || exiting || cancelling || meetingHandoffStarted) return
        meetingHandoffStarted = true
        // Disarm (ADR-0065): a held key must never submit a recording
        // the handoff already owns.
        if (pushToTalkSessionId != 0L) {
            PushToTalk.disarm(pushToTalkSessionId)
        }
        val recorder = voiceRecorderRef.value
        // Capture the WAV path BEFORE stop() clears the field; stop()
        // patches the header, so the seed is final when the service
        // reads it.
        val seedFile = recorder?.currentFile()
        val snapshotImageFile = imageFile
        // Process-scoped (composerSendScope): the activity finishes
        // right after the handoff, so a composition scope would cancel
        // mid-stop.
        composerSendScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { recorder?.stop() }
            }
            // The screenshot is not part of the meeting capture — never
            // leave it behind (the activity's onDestroy deletes its own
            // tempImagePath copy again; idempotent).
            if (hasImage) runCatching { snapshotImageFile?.delete() }
            // A null seed (the recording never wrote a file: start still
            // in flight, nothing recorded yet) falls back to a plain
            // start inside the sheet's autostart.
            withContext(Dispatchers.Main) { onMeetingHandoff(seedFile?.absolutePath) }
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
        if (noImageEntry) {
            // Decoupled outline wrap: every no-image entry (power-button
            // hold without Accessibility, QS tile / notification without
            // Accessibility, widgets, shortcuts) plays the same yellow
            // wrap as screenshot entries, anchored at its trigger edge,
            // behind the dock over the translucent surround.
            NoImageOutlineOverlay(
                outlineOrigin = outlineOrigin,
                cancelling = cancelling,
                exiting = exiting,
                onOutlineMidway = { dockEntryReady = true },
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
                    painter = EssenciaIcons.painter(UiIcon.Close),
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
        // Meeting Mode pill (Slice 6, ADR-0111 fast entry): a compact
        // chip directly above the voice dock — shown while the voice
        // slot is live. It stays rendered through cancelling/exiting and
        // rides the dock's draw-phase motion (2026-12-28 polish): the
        // chip glides out with the dock instead of popping when the
        // flags flip. The wrapper Column stacks the pill above the dock
        // in BOTH hosts: the dock keeps its own IME/nav clearance inside
        // DockInsetColumn and the pill reads no insets itself
        // (composition-phase inset reads stay out of this scope,
        // ADR-0059).
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
        ) {
            // Centered above the dock and faded — never snapped — on
            // the Text <-> Voice flip (2026-12-28 handout). The
            // dockAnim/exitDockAnim reads stay in the draw phase only
            // (ADR-0056): a composition read recomposes this subtree
            // every frame; the pill still glides in, cancels, and
            // slides out in lockstep with the dock.
            AnimatedVisibility(
                visible = composerMode == CaptureComposerActivity.MODE_VOICE &&
                    !meetingHandoffStarted,
                enter = fadeIn(
                    tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                ),
                exit = fadeOut(tween(EssenciaMotion.EXIT_MS)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            val pillDockProgress = dockAnim.value
                            translationY =
                                (1f - pillDockProgress) * EssenciaSpacing.xxl.toPx()
                            translationX = exitDockAnim.value * viewportWPx
                            alpha = pillDockProgress * (1f - exitDockAnim.value)
                        }
                        .padding(
                            start = EssenciaSpacing.md,
                            end = EssenciaSpacing.md,
                            bottom = EssenciaSpacing.sm,
                        ),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    EssenciaPill(
                        label = "Tape Mode",
                        selected = false,
                        compact = true,
                        onClick = { startMeetingHandoff() },
                    )
                }
            }
            DockInsetColumn(
                exiting = exiting,
                respectNavigationBarInset = respectNavigationBarInset,
                modifier = Modifier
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

                // Anchored dock row (2026-12-28 handout): the mode toggle
                // and the send button stay stationary OUTSIDE
                // AnimatedContent — only the middle slot glides on
                // Text <-> Voice, so neither end button jitters. Both
                // modes are exact 56dp rows (ADR-0047); SizeTransform
                // (clip = true) + clipToBounds keep the sliding field /
                // timer from bleeding behind the anchors. The outgoing
                // VoiceComposer stays composed ~160ms while it slides
                // out; the bridge publishes only while the slot is live
                // (2026-12-24 audit) — a rapid tap can never submit a
                // discarded recording, and a re-entry never sticks.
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
                // IME Send/Done and the anchored send icon land in one
                // path (ADR-0051 amendment, 2026-12-21) — hoisted above
                // the row so both callers share it (2026-12-28 handout).
                fun submitTextDraft() {
                    if (busy || exiting || cancelling) return
                    if (!hasImage && text.isBlank()) {
                        // No-screenshot entry with nothing
                        // typed (widget, ADR-0097): there
                        // is no screenshot to save either,
                        // so send just dismisses — no
                        // checkmark flash (2026-12-24 audit).
                        emptyDismiss = true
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
                val voiceBridge = remember { VoiceDockBridge() }
                // Monotonic voice-entry generation (2026-12-28 handout):
                // bumped on every Text -> Voice entry so a rapid re-entry
                // inside the 160ms transition window always recomposes
                // VoiceComposer (republishing the bridge) and serializes
                // after the in-flight discard.
                var voiceEntryGen by remember { mutableIntStateOf(0) }
                val isVoiceMode = composerMode == CaptureComposerActivity.MODE_VOICE
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ComposerModeToggle(
                        icon = if (isVoiceMode) UiIcon.Keyboard else UiIcon.Microphone,
                        description = if (isVoiceMode) "Text input" else "Voice input",
                        enabled = if (isVoiceMode) {
                            !voiceBridge.saving && !busy && !cancelling && !exiting
                        } else {
                            !busy && !cancelling && !exiting
                        },
                        tint = colors.essentialYellowInk,
                        onClick = {
                            if (isVoiceMode) {
                                val discard = voiceBridge.discardForSwitch
                                composerMode = CaptureComposerActivity.MODE_TEXT
                                discard?.invoke()
                            } else {
                                voiceBridge.resetForEntry()
                                voiceEntryGen += 1
                                composerMode = CaptureComposerActivity.MODE_VOICE
                            }
                        },
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    AnimatedContent(
                        modifier = Modifier
                            .weight(1f)
                            .clipToBounds(),
                        // Even at non-default font scales both middle
                        // slots stay vertically centered with zero
                        // vertical shift (2026-12-28 handout).
                        contentAlignment = Alignment.CenterStart,
                        targetState = isVoiceMode,
                        transitionSpec = {
                            val slidePx = with(density) { 16.dp.toPx() }.toInt()
                            val enter: androidx.compose.animation.EnterTransition
                            val exit: androidx.compose.animation.ExitTransition
                            if (targetState) {
                                // Text -> Voice: incoming from +16dp, outgoing to -16dp.
                                enter = fadeIn(
                                    tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                                ) + slideInHorizontally(
                                    animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                                ) { slidePx }
                                exit = fadeOut(tween(110)) + slideOutHorizontally(
                                    animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                                ) { -slidePx }
                            } else {
                                // Voice -> Text: reversed.
                                enter = fadeIn(
                                    tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                                ) + slideInHorizontally(
                                    animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                                ) { -slidePx }
                                exit = fadeOut(tween(110)) + slideOutHorizontally(
                                    animationSpec = tween(EssenciaMotion.MORPH_MS, easing = EssenciaMotion.EaseOut),
                                ) { slidePx }
                            }
                            (enter togetherWith exit).using(SizeTransform(clip = true))
                        },
                        label = "composerModeSwap",
                    ) { isVoice ->
                        if (isVoice) {
                            VoiceComposer(
                                bridge = voiceBridge,
                                entryGen = voiceEntryGen,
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
                                onRecorderReady = {
                                    // Capture for the Meeting Mode handoff
                                    // (Slice 6) alongside the host's own ref.
                                    voiceRecorderRef.value = it
                                    onRecorderReady(it)
                                },
                                // The handoff latch (Slice 6): dispose and late
                                // starts honor it, so the seeded WAV is never
                                // deleted while the service copies it.
                                handedOff = { meetingHandoffStarted },
                                // Send success exits via the slide-right
                                // animation (ADR-0051), busy guards the dock.
                                onFinish = {
                                    if (!cancelling) {
                                        busy = true
                                        exiting = true
                                    }
                                },
                                onSwitchToText = { composerMode = CaptureComposerActivity.MODE_TEXT },
                                // Live mode read (2026-12-24 audit): the slot's
                                // buttons follow the parent mode, never a latch.
                                isActiveSlot = { composerMode == CaptureComposerActivity.MODE_VOICE },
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
                            // Message-composer field (ADR-0042): the
                            // anchored toggle/send flank it. No header,
                            // no Cancel — tap outside or Back dismisses.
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
                                    .fillMaxWidth()
                                    .heightIn(max = 56.dp)
                                    .focusRequester(focusRequester),
                            )
                        }
                    }
                    // Anchored send (2026-12-28 handout): hidden only for
                    // the voice mic-denied layout, where the full-width
                    // copy keeps the old row. Empty text is submittable
                    // (ADR-0052): a blank send saves the (possibly
                    // cropped) screenshot capture with no text.
                    if (!(isVoiceMode && voiceBridge.denied)) {
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        ComposerSendButton(
                            enabled = if (isVoiceMode) {
                                voiceBridge.canSend && !busy && !cancelling &&
                                    !exiting && !meetingHandoffStarted
                            } else {
                                !busy && !cancelling && !exiting
                            },
                            // Arrow snaps to the checkmark concurrently
                            // during the first 130ms of the 200ms dock
                            // exit (2026-12-24 micro-interactions handout)
                            // — submit flips exiting/busy synchronously
                            // for the icon tap and IME Send/Done alike;
                            // zero added exit delay. An empty no-image
                            // dismiss saved nothing, so it never shows
                            // the checkmark (2026-12-24 audit).
                            submitted = if (isVoiceMode) voiceBridge.submitted
                            else exiting && !emptyDismiss,
                            onClick = {
                                if (isVoiceMode) voiceBridge.submit?.invoke()
                                else submitTextDraft()
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Decoupled yellow outline wrap for no-image entries: the same two-arm
 * sweep screenshot entries play before the shrink, without a screenshot
 * to shrink. Beat 1 (0–260ms) wraps the full perimeter from the trigger
 * edge at 5dp; the dock is released at the wrap midpoint. Beat 2
 * (260–480ms) dissolves the outline (alpha 1→0, stroke 5→1.5dp) over
 * the live screen behind the translucent window. Cancelling or exiting
 * mid-beat fades the outline out fast and never gates the finish —
 * [shouldFinishCancel] still resolves on the dock leg alone. All
 * animatable reads stay in the draw phase; buffers are pre-allocated.
 */
@Composable
private fun NoImageOutlineOverlay(
    outlineOrigin: OutlineOrigin,
    cancelling: Boolean,
    exiting: Boolean,
    onOutlineMidway: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val outlineAnim = remember { Animatable(0f) }
    val fadeAnim = remember { Animatable(1f) }
    val wrapBuffers = remember { OutlineWrapBuffers() }
    LaunchedEffect(Unit) {
        outlineAnim.animateTo(
            1f,
            tween(durationMillis = 260, easing = FastOutSlowInEasing),
        )
        fadeAnim.animateTo(
            0f,
            tween(durationMillis = 220, easing = FastOutSlowInEasing),
        )
    }
    LaunchedEffect(Unit) {
        snapshotFlow { outlineAnim.value }.first { it > 0.5f }
        onOutlineMidway()
    }
    LaunchedEffect(cancelling, exiting) {
        if (cancelling || exiting) {
            // Mid-beat cancel/exit: dissolve now. This animateTo takes
            // over fadeAnim from the beat-2 leg; the finish gate never
            // waits on it.
            fadeAnim.animateTo(
                0f,
                tween(durationMillis = 150, easing = FastOutSlowInEasing),
            )
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val fade = fadeAnim.value
                drawOutlineWrap(
                    origin = outlineOrigin,
                    progress = outlineAnim.value,
                    strokeWidthPx = (1.5f + 3.5f * fade).dp.toPx(),
                    alpha = fade,
                    color = colors.essentialYellow,
                    cornerRadiusPx = CropDisplayCornerRadius.toPx(),
                    buffers = wrapBuffers,
                )
            },
    )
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
