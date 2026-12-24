package dev.essencia.mobile.setup


import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.BuildConfig
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.update.AppUpdater
import dev.essencia.mobile.update.InstallConfirmationStore
import dev.essencia.mobile.update.ReleaseInfo
import dev.essencia.mobile.update.isUpdateAvailable
import dev.essencia.mobile.update.pickApkAsset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Strong ease-out for the install block's entrance (essencia-design-eng). */
private val UpdateEaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

/** Public on-chain support address (2026-12-24 handout): voluntary
 *  Bitcoin tips only, quiet Secondary chrome — never an accent CTA,
 *  and never a FUNDING.yml entry (GitHub rejects raw addresses). */
private const val ESSENCIA_BITCOIN_ADDRESS =
    "bc1qzl5k6fcvt8ddu87gcuz34vhrfs0yzym0mnxhqf"

/**
 * About + in-app self-update (ADR-0092): manual, foreground-only
 * checks against public GitHub releases. Nothing polls in the
 * background; the user taps Check, verifies the checksum-backed
 * download, and confirms the system installer dialog.
 */
@Composable
internal fun SettingsAboutPage(onOpenSetupGuide: () -> Unit) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    EssenciaCard(padding = EssenciaSpacing.md) {
        Text(
            "Essencia",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.md,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
        // Menu-style placeholder description removed 2026-12-22
        // (post-sync polish): the version sits directly above and the
        // license lives in its own card below.
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))

    // Setup guide (ADR-0108 phase 4): the first-install tour stays
    // reachable here in revisit mode — every step skippable, nothing is
    // re-marked completed, and the persisted Local API scopes are never
    // touched by the guide.
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Setup guide")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Open the first-run setup guide for local models, " +
                "capture, sync pairing, and Local API. You can " +
                "skip any step.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssenciaButton(
            label = "Open setup guide",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            onClick = onOpenSetupGuide,
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))

    var busy by remember { mutableStateOf(false) }
    // Download-phase flag (2026-12-23 maintainer request): the button
    // itself carries the busy state ("Downloading" label + yellow
    // fill); the status line below never shows a percentage.
    var downloading by remember { mutableStateOf(false) }
    var available by remember { mutableStateOf<ReleaseInfo?>(null) }
    var status by remember {
        mutableStateOf(
            InstallConfirmationStore.failureMessage?.let {
                "Install failed: $it"
            } ?: "Not checked yet.",
        )
    }
    var canInstall by remember { mutableStateOf(AppUpdater.canRequestInstalls(context)) }
    // Set when the PackageInstaller callback stores its confirmation
    // intent. The (turned-yellow) Install button launches it on tap —
    // launching from the callback lands the system dialog behind
    // this app (background-activity-launch rules, 2026-12-14).
    var confirmReady by remember {
        mutableStateOf(InstallConfirmationStore.pendingConfirmation != null)
    }
    // True from the Install tap until the system installer dialog
    // resolves: the button stays yellow "Installing…" instead of
    // reverting to Download while the dialog is up (micro-jank
    // field-reported 2026-12-14). A cancelled dialog resumes us
    // into ON_RESUME below, which clears it back to Download; a
    // confirmed install replaces our process, resetting state.
    var installing by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        InstallConfirmationStore.listener = {
            confirmReady = true
            busy = false
            status = "Ready. Tap Install."
        }
        InstallConfirmationStore.successListener = {
            installing = false
            status = "Updated."
        }
        InstallConfirmationStore.failureListener = {
            // PackageInstaller reported a failure (see
            // UpdateInstallReceiver): drop out of the install
            // buttons and surface the installer's message instead
            // of hanging on "Installing…" forever.
            busy = false
            installing = false
            confirmReady = false
            status = "Install failed: " +
                (InstallConfirmationStore.failureMessage ?: "unknown error")
        }
        onDispose {
            InstallConfirmationStore.listener = null
            InstallConfirmationStore.successListener = null
            InstallConfirmationStore.failureListener = null
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canInstall = AppUpdater.canRequestInstalls(context)
                if (installing) {
                    // Resume alone proves nothing: confirming in the
                    // system dialog resumes us too, seconds before the
                    // STATUS_SUCCESS broadcast. Only declare cancellation
                    // after a grace window with no success signal
                    // (field-reported: successful updates showed
                    // "Install cancelled.").
                    scope.launch {
                        kotlinx.coroutines.delay(8_000)
                        if (installing && !InstallConfirmationStore.installSucceeded) {
                            installing = false
                            status = "Install cancelled."
                        }
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun checkForUpdate() {
        InstallConfirmationStore.failureMessage = null
        busy = true
        available = null
        status = "Checking releases…"
        scope.launch(Dispatchers.IO) {
            try {
                val release = AppUpdater.fetchRelease()
                val update = isUpdateAvailable(
                    release,
                    BuildConfig.ESSENCIA_BUILD_TIME_MS,
                    installedDigest = AppUpdater.installedApkSha256(context),
                )
                withContext(Dispatchers.Main) {
                    busy = false
                    if (update) {
                        available = release
                        val sizeMb = (pickApkAsset(release.assets)?.sizeBytes ?: 0) / 1_000_000.0
                        status = "Update available: ${release.tagName} " +
                            "(%.1f MB)".format(sizeMb)
                    } else {
                        status = "This is the latest published build."
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Any failure (network, parse, unexpected) is status
                // text, never a crash (2026-12-14 field crash).
                withContext(Dispatchers.Main) {
                    busy = false
                    status = e.message ?: "Check failed."
                }
            }
        }
    }

    fun downloadAndInstall(release: ReleaseInfo) {
        InstallConfirmationStore.take()
        InstallConfirmationStore.installSucceeded = false
        InstallConfirmationStore.failureMessage = null
        confirmReady = false
        installing = false
        busy = true
        downloading = true
        // The download progress rides the button ("Downloading" label
        // + yellow fill); the status line below stays empty — the
        // percentage readout was removed 2026-12-23 (maintainer
        // request).
        status = ""
        scope.launch(Dispatchers.IO) {
            try {
                val apk = AppUpdater.downloadApk(context, release)
                withContext(Dispatchers.Main) {
                    downloading = false
                    canInstall = AppUpdater.canRequestInstalls(context)
                    if (!canInstall) {
                        busy = false
                        status = "Downloaded ${release.tagName}. " +
                            "Allow installs below, then tap Download " +
                            "and install again."
                    } else {
                        status = "Verifying with the system installer… " +
                            "then tap Install. Verification can " +
                            "take a few seconds; if nothing appears, " +
                            "check Settings > Apps > Essencia > Install " +
                            "unknown apps."
                    }
                }
                if (AppUpdater.canRequestInstalls(context)) {
                    AppUpdater.installApk(context, apk)
                    // Keep busy=true through the verification window:
                    // clearing it here reverted the button to an
                    // enabled "Download and install" for seconds
                    // until the confirmation callback flipped it
                    // yellow (visible flicker + re-download risk).
                    // The listener clears busy when Install is ready;
                    // failures land in catch below and clear there.
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Any failure (download, checksum, install session,
                // unexpected) is status text, never a crash.
                withContext(Dispatchers.Main) {
                    busy = false
                    downloading = false
                    status = e.message ?: "Update failed."
                }
            }
        }
    }

    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("App update")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Check public GitHub releases only when you tap Check " +
                "for updates. Essencia verifies the APK checksum " +
                "before the installer opens.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        // Status text lives BELOW the button stack (moved
        // 2026-12-14): above the buttons, every status change
        // (1 line -> 4 lines -> 1 line) resized its slot and pushed
        // both buttons up/down together. Below them, text growth
        // only extends the card downward — buttons never move.
        // Busy label swap (2026-12-23 maintainer request, amends the
        // constant-label rule for this button): the download phase
        // swaps the label to "Downloading" and fills the button
        // yellow — the one Execute on this screen; the status line
        // below carries post-download and error text only.
        EssenciaButton(
            label = "Check for updates",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            enabled = !busy,
            onClick = { checkForUpdate() },
        )
        val release = available
        AnimatedVisibility(
            visible = release != null,
            enter = fadeIn(tween(200, easing = UpdateEaseOut)) +
                expandVertically(tween(200, easing = UpdateEaseOut)),
            exit = fadeOut(tween(150)) + shrinkVertically(tween(150)),
        ) {
            if (release != null) {
              Column {
                // Stacked full-width button pairs are separated by
                // lg (2026-12-14): md read as glued. The Column is
                // load-bearing — bare children of AnimatedVisibility
                // overlap instead of stacking, which silently ate
                // every Spacer here (zero gap on device, 2026-12-14).
                Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                if (!canInstall) {
                    EssenciaButton(
                        label = "Allow app installs",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Secondary,
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${context.packageName}"),
                            )
                            // External activities can be absent
                            // (2026-12-23 Bucket 4): report honestly,
                            // never crash the page.
                            val opened = runCatching {
                                context.startActivity(intent)
                            }.isSuccess
                            if (!opened) status = "Settings did not open."
                        },
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                }
                // ONE button for the whole step (2026-12-14): it
                // starts as Primary "Download and install", turns
                // yellow "Downloading" while the download runs, and
                // once the installer session is ready to confirm,
                // becomes the yellow Execute "Install" in place — no
                // separate Confirm button below it. BAL rules still
                // require the tap (never auto-launch the intent).
                if (installing) {
                    EssenciaButton(
                        label = "Installing…",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Execute,
                        enabled = false,
                        onClick = {},
                    )
                } else if (confirmReady) {
                    EssenciaButton(
                        label = "Install",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Execute,
                        onClick = {
                            val confirmation = InstallConfirmationStore.take()
                            confirmReady = false
                            if (confirmation != null) {
                                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                val opened = runCatching {
                                    context.startActivity(confirmation)
                                }.isSuccess
                                if (opened) {
                                    installing = true
                                    status = "Installing… confirm in the system dialog."
                                } else {
                                    status = "The installer did not open."
                                }
                            }
                        },
                    )
                } else if (downloading) {
                    EssenciaButton(
                        label = "Downloading",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Execute,
                        enabled = false,
                        onClick = {},
                    )
                } else {
                    EssenciaButton(
                        label = "Download and install",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Primary,
                        enabled = !busy,
                        onClick = { downloadAndInstall(release) },
                    )
                }
              }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Box(
            modifier = Modifier.heightIn(min = 36.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            SelectionContainer {
                Text(
                    text = status,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
            }
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))

    // Open-source disclosure (ADR-0100, MPL §3.2(a)): recipients of
    // the APK are told here — not only on the release page — that
    // Essencia is GPL-3.0-or-later, that the UniFFI portions are
    // MPL-2.0 (further distributable under MPL-2.0 or GPL-3.0),
    // and where the source form of everything is obtained. The
    // full notices text ships as a release asset; these buttons
    // open the same file and the repository in the browser.
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Open-source licenses")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Essencia uses the GPL-3.0-or-later license. Open " +
                "Third-party notices for MPL-2.0 terms and UniFFI " +
                "source links.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaButton(
            label = "Third-party notices",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            onClick = {
                val opened = runCatching {
                    context.startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse(
                                "https://github.com/jinxojin/essencia/blob/master/THIRD_PARTY_NOTICES.md",
                            ),
                        ),
                    )
                }.isSuccess
                if (!opened) status = "The link did not open."
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaButton(
            label = "Source code",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            onClick = {
                val opened = runCatching {
                    context.startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://github.com/jinxojin/essencia"),
                        ),
                    )
                }.isSuccess
                if (!opened) status = "The link did not open."
            },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))

    // Quiet voluntary support (2026-12-24 handout): the one Bitcoin
    // address with tap-to-copy, Secondary chrome only. The copy toast
    // is independent of the App update card's status state.
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Support Essencia")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Essencia is free and open source with no ads or paid " +
                "features. If you want to support development, you " +
                "can send a voluntary Bitcoin tip.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Text(
            "BITCOIN (ON-CHAIN)",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        val addressShape = RoundedCornerShape(EssenciaRadius.small)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(addressShape)
                .background(colors.surfaceRaised, addressShape)
                .border(1.dp, colors.dividerSubtle, addressShape)
                .padding(EssenciaSpacing.md),
        ) {
            SelectionContainer {
                Text(
                    text = ESSENCIA_BITCOIN_ADDRESS,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.small,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaButton(
            label = "Copy Bitcoin address",
            variant = EssenciaButtonVariant.Secondary,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(
                        ClipData.newPlainText(
                            "Essencia Bitcoin address",
                            ESSENCIA_BITCOIN_ADDRESS,
                        ),
                    )
                AppToasts.notify(
                    context = context,
                    text = "Bitcoin address copied.",
                    showCopy = false,
                )
            },
        )
    }
}
