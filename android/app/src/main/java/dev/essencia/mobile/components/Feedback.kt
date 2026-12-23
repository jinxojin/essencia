package dev.essencia.mobile.components

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.flow.asStateFlow

/** Banner tones. Error uses Signal Red as an accent dot only. */
enum class EssenciaBannerTone {
    Neutral,
    Warning,
    Error,
}

/**
 * Honest status/error banner (docs/COMPONENTS.md §4): body is
 * selectable and a one-tap Copy button puts [copyText] (defaulting
 * to [message]) on the clipboard — errors must always be copyable.
 * When [onDismiss] is non-null, a close (X) affordance renders at
 * the message row's right end (48dp target, "Dismiss" label); the
 * caller owns clearing the underlying state. The scaffold banner
 * passes it because its notices are never auto-cleared (ADR-0068);
 * in-screen banners omit it and leave with their screen. [action]
 * (2026-12-22) renders a caller-supplied control row between the
 * message and Copy — the floating engine-fallback banner keeps its
 * side-by-side text actions inside the same banner: "Use llama.cpp
 * (Stable)" Primary at weight 1.5 and "Close" Ghost at 1.0 (the
 * documented unequal-pair exception); that banner omits the × in
 * favour of the text Close.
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
    val shape = RoundedCornerShape(EssenciaRadius.medium)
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
                Box(
                    modifier = Modifier
                        .size(EssenciaSpacing.xxl)
                        .clip(CircleShape)
                        .clickable { onDismiss() }
                        .semantics { contentDescription = "Close" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(
                            dev.essencia.mobile.R.drawable.ic_close,
                        ),
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier.size(EssenciaSpacing.lg),
                    )
                }
            }
        }
        if (action != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            action()
        }
        EssenciaButton(
            label = "Copy",
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                clipboard.setText(AnnotatedString(copyText ?: message))
            },
            variant = EssenciaButtonVariant.Ghost,
        )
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
    val shape = RoundedCornerShape(EssenciaRadius.medium)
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
                        EssenciaButton(
                            label = actionLabel,
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Primary,
                            onClick = { AppToasts.invokeAction() },
                        )
                        EssenciaButton(
                            label = "Close",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Secondary,
                            onClick = { AppToasts.dismissCurrent() },
                        )
                    } else {
                        if (request?.showCopy != false) {
                            EssenciaButton(
                                label = "Copy",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Secondary,
                                onClick = {
                                    clipboard.setText(AnnotatedString(shown.orEmpty()))
                                },
                            )
                        }
                        EssenciaButton(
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
