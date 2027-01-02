package dev.essencia.mobile.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import dev.essencia.mobile.R
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AppToastHost
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.settings.VaultKeyActions
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import uniffi.essencia_core.CoreHandle

/** The four first-install tour steps (ADR-0108 phase 4). Hoisted to the
 *  scaffold so the Step 3 pairing swap (which unmounts this screen) lands
 *  back on the same step. */
internal enum class OnboardingStep { MODEL, CAPTURE, SYNC, MCP }

/** Pure exit-marking rule (ADR-0108 phase 4): only a first-launch Skip or
 *  Finish marks the tour completed. A revisit-mode Close and any Back exit
 *  never touch the persisted flag — the owner explicitly completed before,
 *  and backing out of Step 1 has seen nothing yet. */
internal fun onboardingExitMarksCompleted(revisit: Boolean, skipOrFinish: Boolean): Boolean =
    !revisit && skipOrFinish

/** Pure Skip-advance rule (ADR-0108 phase 4 fix): Skip steps forward one
 *  step at a time on Steps 1–3 and returns null only on the last step —
 *  there the shell exits the tour (first-launch Skip still marks
 *  completed). */
internal fun nextOnboardingStep(step: OnboardingStep): OnboardingStep? =
    OnboardingStep.entries.getOrNull(step.ordinal + 1)

/** Pure exit-safety rule (ADR-0108 phase 4 fix): stop the Local API only
 *  when this tour started it, no authenticated client ever connected, it
 *  is still running/starting, and the exit is not a Finish — Finish keeps
 *  a server the owner started on purpose. */
internal fun shouldStopUnusedMcpOnExit(
    startedInOnboarding: Boolean,
    clientConnected: Boolean,
    runningOrStarting: Boolean,
    finishPreservesServer: Boolean,
): Boolean =
    startedInOnboarding && !clientConnected && runningOrStarting &&
        !finishPreservesServer

/** One floating bottom CTA (2026-12-22 maintainer request): every step's
 *  primary action lives in a single button pinned to the bottom of the
 *  tour — Continue on Steps 1–3, the usual yellow Execute Finish on the
 *  last step. The Models and Sync steps report their specs through an
 *  [OnboardingCta] callback; the shell derives the rest. */
internal data class OnboardingCta(
    val label: String,
    val enabled: Boolean,
    val variant: EssenciaButtonVariant,
    val onClick: () -> Unit,
)

/**
 * Compact 4-step first-install onboarding shell (ADR-0108 phase 4): a
 * 4-segment progress bar + Skip/Close, the step content, and — whenever
 * the scaffold-hoisted [ModelsController] has a download in flight — one
 * slim single-line mono progress bar under the step bar. Zero splash: the
 * shell appears as soon as the workspace opens and the gate says show.
 * Skip advances one step at a time (exiting only from the last step);
 * system Back steps back, and on Step 1 exits without marking. The
 * floating bottom CTA (2026-12-22): Continue on Steps 1–3, yellow
 * Finish on Step 4.
 */
@Composable
internal fun OnboardingScreen(
    revisit: Boolean,
    step: OnboardingStep,
    onStepChange: (OnboardingStep) -> Unit,
    /** Exits the tour: [markCompleted] persists the completion flag
      *  (see [onboardingExitMarksCompleted]); [finishPreservesServer] is
      *  true only for Step 4's Finish — the scaffold then keeps a server
      *  this tour started, and every other exit lets the exit safety
      *  rule ([shouldStopUnusedMcpOnExit]) stop one. */
    onExit: (markCompleted: Boolean, finishPreservesServer: Boolean) -> Unit,
    /** Scaffold-owned flag: the MCP step set it when the owner started
      *  the server here, so the exit safety check can consult it. */
    mcpStarted: MutableState<Boolean>,
    modelsController: ModelsController,
    core: CoreHandle,
    notesCount: Int,
    onOpenPairing: () -> Unit,
    onDataChanged: () -> Unit,
    /** Scaffold-owned vault-key operations (ADR-0110 §6.3): Step 3's
     *  "Restore recovery key" adopts a restored vault key on this
     *  fresh install; null hides the entry. */
    vaultActions: VaultKeyActions? = null,
) {
    val context = LocalContext.current
    val models by modelsController.state.collectAsState()
    val stepIndex = step.ordinal

    // One-shot message channel (ADR-0108 phase 4 fix): download/import
    // results toast once and clear, so the state never pins a stale
    // banner on a surface that has no inline message slot.
    LaunchedEffect(models.message) {
        val msg = models.message
        if (msg != null) {
            AppToasts.notify(context, msg)
            modelsController.clearMessage()
        }
    }

    BackHandler {
        if (stepIndex > 0) {
            onStepChange(OnboardingStep.entries[stepIndex - 1])
        } else {
            onExit(false, false)
        }
    }

    // Floating bottom CTA (2026-12-22 maintainer request): one button
    // pinned to the bottom of the tour on every step — Continue on
    // Steps 1–3, the usual yellow Execute Finish on Step 4. The Models
    // step reports its install-aware spec through [modelCta]; the shell
    // derives the other steps' specs.
    val modelCta = remember { mutableStateOf<OnboardingCta?>(null) }
    val syncCta = remember { mutableStateOf<OnboardingCta?>(null) }
    val activeCta = when (step) {
        OnboardingStep.MODEL -> modelCta.value
        OnboardingStep.CAPTURE -> OnboardingCta(
            label = "Continue",
            enabled = true,
            variant = EssenciaButtonVariant.Primary,
            onClick = { onStepChange(OnboardingStep.SYNC) },
        )
        OnboardingStep.SYNC -> syncCta.value
        OnboardingStep.MCP -> OnboardingCta(
            label = "Finish",
            enabled = true,
            variant = EssenciaButtonVariant.Execute,
            onClick = {
                // Finish is the owner's deliberate end: a server started
                // on this step survives the exit.
                onExit(onboardingExitMarksCompleted(revisit, true), true)
            },
        )
    }

    // Root Box lets the floating AppToastHost overlay the tour:
    // ScaffoldScreen returns early for Onboarding before its own host,
    // so without this host here AppToasts.show() would never render.
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = EssenciaSpacing.md),
        ) {
        // Step bar: 4-segment indicator + Skip (first launch, all steps)
        // / Close (revisit mode). The Row is pinned at the 48.dp
        // touch-target height so the bar never stretches or collapses
        // around its buttons.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = EssenciaSpacing.xxl),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StepSegmentIndicator(stepIndex = stepIndex, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(EssenciaSpacing.md))
            if (revisit) {
                AdwButton(
                    label = "Close",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { onExit(false, false) },
                )
            } else {
                AdwButton(
                    label = "Skip",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = {
                        // Step-by-step advance (ADR-0108 phase 4 fix):
                        // Skip moves to the next step and exits only
                        // from the last one.
                        val next = nextOnboardingStep(step)
                        if (next != null) {
                            onStepChange(next)
                        } else {
                            onExit(onboardingExitMarksCompleted(revisit, true), false)
                        }
                    },
                )
            }
        }

        // Background download bar: centered, stretched Doto label that
        // fills left-to-right in true Essential Yellow across all themes
        // (no separate progress bar beside it).
        val downloadProgress = models.activeDownloadProgress
        if (downloadProgress != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            DownloadFillLabel(
                text = "Downloading model",
                progress = downloadProgress,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            when (step) {
                OnboardingStep.MODEL -> OnboardingModelStep(
                    controller = modelsController,
                    onContinue = { onStepChange(OnboardingStep.CAPTURE) },
                    onCta = { modelCta.value = it },
                )
                OnboardingStep.CAPTURE -> OnboardingCaptureStep()
                OnboardingStep.SYNC -> OnboardingSyncStep(
                    core = core,
                    notesCount = notesCount,
                    revisit = revisit,
                    onOpenPairing = onOpenPairing,
                    onDataChanged = onDataChanged,
                    onContinue = { onStepChange(OnboardingStep.MCP) },
                    onCta = { syncCta.value = it },
                    vaultActions = vaultActions,
                )
                OnboardingStep.MCP -> OnboardingMcpStep(
                    mcpStarted = mcpStarted,
                    // Auto-finish after the scope selection reaches the
                    // same deliberate end as the floating Finish.
                    onFinish = {
                        onExit(onboardingExitMarksCompleted(revisit, true), true)
                    },
                )
            }
            // Thumb-zone clearance for the floating bottom CTA.
            Spacer(modifier = Modifier.height(EssenciaSpacing.xxxl + EssenciaSpacing.lg))
        }
        }
        // Bottom overlay: toast pill above the floating CTA button.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            AppToastHost(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = EssenciaSpacing.md,
                        vertical = EssenciaSpacing.md,
                    ),
            )
            activeCta?.let { cta ->
                AdwButton(
                    label = cta.label,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = EssenciaSpacing.md)
                        .padding(bottom = EssenciaSpacing.md),
                    variant = cta.variant,
                    enabled = cta.enabled,
                    onClick = cta.onClick,
                )
            }
        }
    }
}

/** 4 equal segments; completed + current steps fill `highlightFill`,
 *  the rest stay `dividerSubtle`. 4.dp stroke heights, no labels. */
@Composable
private fun StepSegmentIndicator(
    stepIndex: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
    ) {
        OnboardingStep.entries.forEachIndexed { index, _ ->
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(EssenciaSpacing.xs)
                    .clip(CircleShape)
                    .background(
                        if (index <= stepIndex) {
                            EssenciaTheme.colors.highlightFill
                        } else {
                            EssenciaTheme.colors.dividerSubtle
                        },
                    ),
            )
        }
    }
}

/** Doto Medium (OFL-1.1), hoisted once: `Font(R.font.…)` resolves a
 *  resource at composition time, so the download fill label must not
 *  re-resolve it on every recomposition. */
private val DotoMediumFamily = FontFamily(Font(R.font.doto_medium))

/** Centered, stretched "Downloading model" label that fills
 *  left-to-right in true Essential Yellow ([colors.essentialYellow],
 *  since `highlightFill` is white in Dark/ExtraDark) as [progress]
 *  advances: a muted base Text with an `essentialYellow` duplicate
 *  clipped in the draw phase over the exact glyph width — never in
 *  composition, never re-measuring. Doto Medium (OFL-1.1). */
@Composable
private fun DownloadFillLabel(
    text: String,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val colors = EssenciaTheme.colors
    val style = TextStyle(
        fontSize = EssenciaTypeSizes.lg,
        letterSpacing = 1.5.sp,
        fontFamily = DotoMediumFamily,
    )
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Box {
            Text(
                text = text,
                color = colors.textMuted,
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
            Text(
                text = text,
                color = colors.essentialYellow,
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                modifier = Modifier.drawWithContent {
                    drawIntoCanvas { canvas ->
                        canvas.save()
                        canvas.clipRect(
                            Rect(
                                left = 0f,
                                top = 0f,
                                right = size.width * progress.coerceIn(0f, 1f),
                                bottom = size.height,
                            ),
                            ClipOp.Intersect,
                        )
                        drawContent()
                        canvas.restore()
                    }
                },
            )
        }
    }
}