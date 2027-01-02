package dev.essencia.mobile.components

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import kotlinx.coroutines.flow.asStateFlow

/** Banner tones. Error uses Signal Red as an accent dot only. */
enum class EssenciaBannerTone {
    Neutral,
    Warning,
    Error,
}

/** Strip raw transport/UniFFI `text=` / `text="…"` wrappers and collapse
 *  whitespace so toast/banner copy never clips mid-key. Pure — unit-tested. */
internal fun sanitizeTransportError(raw: String): String {
    val wrapper = Regex("^text\\s*=\\s*\"?(.*?)\"?$", RegexOption.DOT_MATCHES_ALL)
    var out = raw.trim()
    while (true) {
        val inner = wrapper.matchEntire(out)?.groupValues?.get(1)?.trim() ?: break
        if (inner == out) break
        out = inner
    }
    return out.replace(Regex("\\s+"), " ").trim()
}

/**
 * Honest status/error banner (docs/COMPONENTS.md §4): body is
 * selectable; the one-tap Copy button is opt-in and renders only when
 * [copyText] is non-null. When [onDismiss] is non-null, a close (X)
 * affordance renders at the message row's right end (48dp target,
 * "Close" label); modal-trapped error banners always pass [onDismiss]
 * because scaffold [AppToasts] sit behind the modal scrim. [action]
 * renders a caller-supplied control row between the message and Copy
 * (for example, the floating engine-fallback banner's side-by-side
 * text actions).
 */
@Composable
fun EssenciaBanner(
    message: String,
    modifier: Modifier = Modifier,
    tone: EssenciaBannerTone = EssenciaBannerTone.Neutral,
    copyText: String? = null,
    onDismiss: (() -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    val clipboard = LocalClipboardManager.current
    val dot: Color = when (tone) {
        EssenciaBannerTone.Error -> colors.error
        EssenciaBannerTone.Warning -> colors.warning
        EssenciaBannerTone.Neutral -> colors.textMuted
    }
    val shape = RoundedCornerShape(ADW_CARD_RADIUS)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface, shape)
            .border(1.dp, colors.dividerSubtle, shape)
            .padding(EssenciaSpacing.md),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .padding(top = EssenciaSpacing.xs)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dot),
            )
            Spacer(modifier = Modifier.padding(horizontal = EssenciaSpacing.xs))
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(
                    text = message,
                    color = if (tone == EssenciaBannerTone.Error) {
                        colors.error
                    } else {
                        colors.textSecondary
                    },
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            if (onDismiss != null) {
                AdwIconButton(
                    icon = UiIcon.Close,
                    contentDescription = "Close",
                    onClick = onDismiss,
                )
            }
        }
        if (action != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            action()
        }
        if (copyText != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            AdwButton(
                label = "Copy",
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    clipboard.setText(AnnotatedString(copyText))
                },
                variant = EssenciaButtonVariant.Ghost,
            )
        }
    }
}

/**
 * Compact tabular-mono status pill (e.g. "AI FALLBACK", "LOCAL").
 * Keep peer-sync labels visually distinct from local capture state
 * by passing different labels; never fake an active state.
 */
@Composable
fun EssenciaStatusChip(
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(colors.surfaceRaised, CircleShape)
            .border(1.dp, colors.dividerSubtle, CircleShape)
            .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (active) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(colors.error),
            )
            Spacer(modifier = Modifier.padding(horizontal = EssenciaSpacing.xs))
        }
        Text(
            text = label,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Copyable pairing fingerprint badge (docs/COMPONENTS.md §4): tabular-mono
 * code on a subtle pill; tap copies the raw fingerprint for side-by-side
 * desktop↔phone comparison.
 */
@Composable
fun EssenciaFingerprintBadge(
    fingerprint: String,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val clipboard = LocalClipboardManager.current
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(colors.surfaceRaised, CircleShape)
            .border(1.dp, colors.dividerStrong, CircleShape)
            .clickable { clipboard.setText(AnnotatedString(fingerprint)) }
            .semantics { contentDescription = "Copy pairing fingerprint" }
            .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = fingerprint,
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
        Spacer(modifier = Modifier.padding(horizontal = EssenciaSpacing.xs))
        Text(
            text = "COPY",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
    }
}

/**
 * Honest determinate progress (docs/COMPONENTS.md §4; desktop
 * `download_progress_fill_style`): a 2dp hairline track with an
 * Essential Yellow fill sized by the real fraction. Never used
 * with invented numbers — pair it with a literal percentage/byte readout.
 */
@Composable
fun EssenciaProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(2.dp)
            .background(colors.surfaceRaised)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(clamped, 0f..1f)
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(clamped)
                .fillMaxHeight()
                .background(colors.essentialYellow),
        )
    }
}

/** One full sweep of the indeterminate capsule, there and back. */
const val INDETERMINATE_PROGRESS_SWEEP_MS = 1400

/** Capsule width as a fraction of the track width. */
const val INDETERMINATE_PROGRESS_SEGMENT_FRACTION = 0.28f

/**
 * Honest indeterminate progress (docs/COMPONENTS.md §4): the same 2dp
 * hairline track as [EssenciaProgressBar], with a 28%-wide Essential
 * Yellow capsule sweeping left→right while [active]. Use ONLY when the
 * real fraction is unknown (single-step stages, not-yet-polled jobs) —
 * never alongside invented numbers. [active] = false renders the quiet
 * bare track (queued state, no motion). The phase is read strictly in
 * the draw phase (`drawBehind`), so frames cost zero recomposition
 * (ADR-0056 law, same as `processingOrbitBorder`). [fixedPhase] pins
 * the capsule for deterministic Paparazzi goldens. Reduced motion
 * (animator duration scale 0) holds a calm centered segment instead of
 * sweeping (same convention as `PicaMascot`/`EssenciaTapeDeck`).
 */
@Composable
fun EssenciaIndeterminateProgressBar(
    modifier: Modifier = Modifier,
    active: Boolean = true,
    fixedPhase: Float? = null,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val reducedMotion = remember(context) { isReducedMotionEnabled(context) }
    // Phase source: pinned for goldens, absent under reduced motion
    // (static centered segment), absent when inactive (quiet track).
    // Only the live infinite transition reads per frame, in the draw
    // phase below.
    val phaseState: State<Float>? = when {
        !active -> null
        fixedPhase != null -> remember(fixedPhase) { mutableFloatStateOf(fixedPhase) }
        reducedMotion -> null
        else -> {
            val transition = rememberInfiniteTransition(
                label = "indeterminateProgress",
            )
            transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = INDETERMINATE_PROGRESS_SWEEP_MS,
                        easing = FastOutSlowInEasing,
                    ),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "indeterminateProgressSweep",
            )
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(2.dp)
            .clip(CircleShape)
            .background(colors.surfaceRaised)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
            }
            .drawBehind {
                if (!active) return@drawBehind
                val segmentWidth = size.width * INDETERMINATE_PROGRESS_SEGMENT_FRACTION
                val travel = (size.width - segmentWidth).coerceAtLeast(0f)
                val x = if (phaseState != null) phaseState.value * travel else travel / 2f
                drawRoundRect(
                    color = colors.essentialYellow,
                    topLeft = Offset(x, 0f),
                    size = Size(segmentWidth, size.height),
                    cornerRadius = CornerRadius(size.height / 2f),
                )
            },
    )
}

/**
 * Inspector processing telemetry strip (docs/COMPONENTS.md §4; desktop
 * `processing_telemetry_card`, 2027-01-01 parity): stage verb + optional
 * tabular counter on top, honest hairline progress below. [progress]
 * non-null renders the determinate [EssenciaProgressBar]; null renders
 * [EssenciaIndeterminateProgressBar] (single-step stages, not-yet-polled
 * runs). Essential Yellow carries progress — the 2dp hairline fill is the
 * single motion cue inside the card (matching Desktop 1:1); the card keeps
 * only its calm static 1dp border (yellow-tinted while [active],
 * `dividerSubtle` when queued). `processingOrbitBorder` stays on Library
 * cards. The [onStop] control stays calm monochrome (never a second
 * Execute). [fixedProgressPhase] pins the hairline sweep for Paparazzi
 * goldens.
 */
@Composable
fun EssenciaProcessingCard(
    label: String,
    counter: String?,
    progress: Float?,
    active: Boolean,
    onStop: (() -> Unit)?,
    modifier: Modifier = Modifier,
    fixedProgressPhase: Float? = null,
) {
    val colors = EssenciaTheme.colors
    val stopShape = RoundedCornerShape(ADW_BUTTON_RADIUS)
    AdwBoxedList(
        modifier = modifier,
        borderColor = if (active) {
            colors.essentialYellow.copy(alpha = 0.25f)
        } else {
            colors.dividerSubtle
        },
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = ADW_ROW_PAD_H,
                vertical = ADW_ROW_PAD_V,
            ),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
            ) {
                // Left group fills the row so Stop pins to the trailing
                // edge (truncation law: the stage verb yields first —
                // inner weight, fill = false, ellipsis — while the mono
                // counter keeps its intrinsic width next to it).
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    Text(
                        text = label,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (counter != null) {
                        Text(
                            text = counter,
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                if (onStop != null) {
                    // Compact monochrome Stop: 36dp visual inside the
                    // 48dp touch floor, surfaceRaised fill + hairline
                    // border. Never Essential Yellow — progress carries
                    // the yellow (Execute budget, compose-design §0.3).
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = "Stop processing"
                            }
                            .clickable(onClick = onStop),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            modifier = Modifier
                                .height(36.dp)
                                .clip(stopShape)
                                .background(colors.surfaceRaised, stopShape)
                                .border(1.dp, colors.dividerStrong, stopShape)
                                .padding(horizontal = EssenciaSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Stop",
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.small,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            if (progress != null) {
                EssenciaProgressBar(
                    progress = progress,
                    modifier = Modifier.clip(CircleShape),
                )
            } else {
                EssenciaIndeterminateProgressBar(
                    active = active,
                    fixedPhase = fixedProgressPhase,
                )
            }
        }
    }
}

private fun isReducedMotionEnabled(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

/**
 * True when [AppToasts.notify]'s in-app pill would actually reach
 * the user: the toast host is composed ([uiConsumers]) *and* an
 * Essencia activity is resumed ([resumedCount]). Compose keeps UI
 * composed while the activity is only stopped, so the consumer
 * count alone lets background-fired feedback pin an invisible pill
 * instead of falling back to a system Toast (field-reported
 * 2026-12-15). Pure — unit-tested.
 */
internal fun toastShowsInApp(resumedCount: Int, uiConsumers: Int): Boolean =
    resumedCount > 0 && uiConsumers > 0

/**
 * Global in-app toast (2026-12-15): one floating card just above
 * the dock for transient/running feedback — the single entry
 * point for every toast in the app. [show] pins a message until
 * [hide]; [notify] is the one-shot form (auto-hides after ~3 s)
 * and falls back to a system Toast when the pill cannot reach the
 * user — no app UI composed or no activity resumed, e.g.
 * accessibility-service / receiver contexts firing while the user
 * is in another app — so feedback is never lost to a backgrounded
 * UI. Rendered by [AppToastHost] in the scaffold; only its
 * Copy/Dismiss buttons consume touches.
 */
object AppToasts {

    /** One showing toast: [text] plus an optional [onDismiss] that
     *  clears the underlying state (e.g. scaffold error/notice) so
     *  dismissing the pill also resets the source of truth.
     *  [showCopy] = false hides the Copy button (2026-12-22: copy
     *  confirmations like "Token copied" must not offer to copy the
     *  confirmation itself); Close stays. [actionLabel]/[onAction]
     *  (2026-12-23 Bucket 2) render one Primary action button
     *  (e.g. "Undo") beside Close instead of Copy. */
    data class ToastRequest(
        val text: String,
        val onDismiss: (() -> Unit)? = null,
        val showCopy: Boolean = true,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null,
    )

    private val _current =
        kotlinx.coroutines.flow.MutableStateFlow<ToastRequest?>(null)
    val current: kotlinx.coroutines.flow.StateFlow<ToastRequest?> =
        _current.asStateFlow()

    @Volatile
    private var uiConsumers = 0

    private val mainHandler = Handler(Looper.getMainLooper())

    internal fun registerUi() {
        uiConsumers++
    }

    internal fun unregisterUi() {
        uiConsumers--
    }

    // Parameter order keeps the trailing-lambda form binding to
    // [onDismiss] (every existing caller passes it as `show(text) { … }`).
    fun show(
        text: String,
        showCopy: Boolean = true,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null,
    ) {
        _current.value = ToastRequest(text, onDismiss, showCopy, actionLabel, onAction)
    }

    /** Hides [text] if it is still the showing message (null = any). */
    fun hide(text: String? = null) {
        val showing = _current.value
        if (showing != null && (text == null || showing.text == text)) {
            _current.value = null
        }
    }

    /** User pressed Dismiss: hide, then run the source cleanup. */
    fun dismissCurrent() {
        val showing = _current.value ?: return
        _current.value = null
        showing.onDismiss?.invoke()
    }

    /** User pressed the action button (2026-12-23 Bucket 2): hide
     *  atomically, then run the action (e.g. trash Undo) so a second
     *  press during the action callback cannot double-fire. */
    fun invokeAction() {
        val showing = _current.value ?: return
        _current.value = null
        showing.onAction?.invoke()
    }

    /** Identity-checked hide for [notify]'s timer: an older timer for
     *  a superseded toast never clears the newer one. */
    private fun hideRequest(request: ToastRequest) {
        if (_current.value === request) {
            _current.value = null
        }
    }

    /**
     * One-shot toast: in-app pill when the UI is visible (host
     * composed AND an activity resumed, see [toastShowsInApp]),
     * else a system Toast. The Toast is posted to the main thread
     * (accessibility/receiver callbacks may fire off-main, and
     * Toast requires a main-thread Looper) with the application
     * context so a Service or Activity is never captured.
     * [actionLabel]/[onAction] and [durationMs] (2026-12-23 Bucket 2)
     * carry a one-tap undo (e.g. "Moved to Trash." / Undo, 5 s).
     */
    fun notify(
        context: Context,
        text: String,
        showCopy: Boolean = true,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
        durationMs: Long = 3_000L,
    ) {
        if (toastShowsInApp(AutoSync.resumedCount, uiConsumers)) {
            val request = ToastRequest(
                text = text,
                showCopy = showCopy,
                actionLabel = actionLabel,
                onAction = onAction,
            )
            _current.value = request
            mainHandler.postDelayed({ hideRequest(request) }, durationMs)
        } else {
            mainHandler.post {
                Toast.makeText(context.applicationContext, text, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/**
 * Floating toast card just above the dock (2026-12-15 maintainer
 * spec): message on top, Copy/Close as equal full-width buttons
 * below — no close icon. Copy puts the message on the clipboard
 * (honest copyable status); Close hides the pill without
 * cancelling any running work behind it. Host registers UI
 * presence for [AppToasts.notify]'s system-Toast fallback.
 */
@Composable
fun AppToastHost(modifier: Modifier = Modifier) {
    val colors = EssenciaTheme.colors
    val clipboard = LocalClipboardManager.current
    val request by AppToasts.current.collectAsState()
    val text = request?.text
    DisposableEffect(Unit) {
        AppToasts.registerUi()
        onDispose { AppToasts.unregisterUi() }
    }
    val shape = RoundedCornerShape(ADW_CARD_RADIUS)
    val shown = text
    // No outer Box: the scaffold places this in its bottom overlay
    // column (above the dock, stacked with the clipboard card).
    AnimatedVisibility(
        visible = shown != null,
        modifier = modifier.fillMaxWidth(),
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
    ) {
            Column(
                modifier = Modifier
                    .clip(shape)
                    .background(colors.surfaceRaised, shape)
                    .border(1.dp, colors.dividerStrong, shape)
                    .padding(EssenciaSpacing.md),
            ) {
                SelectionContainer {
                    Text(
                        text = shown.orEmpty(),
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    val actionLabel = request?.actionLabel
                    val hasAction = actionLabel != null && request?.onAction != null
                    if (hasAction) {
                        // One-tap action (2026-12-23 Bucket 2): Undo
                        // beside Close, equal weights, no Copy.
                        AdwButton(
                            label = actionLabel,
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Primary,
                            onClick = { AppToasts.invokeAction() },
                        )
                        AdwButton(
                            label = "Close",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Secondary,
                            onClick = { AppToasts.dismissCurrent() },
                        )
                    } else {
                        if (request?.showCopy != false) {
                            AdwButton(
                                label = "Copy",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Secondary,
                                onClick = {
                                    clipboard.setText(AnnotatedString(shown.orEmpty()))
                                },
                            )
                        }
                        AdwButton(
                            label = "Close",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Secondary,
                            onClick = { AppToasts.dismissCurrent() },
                        )
                    }
                }
            }
    }
}
