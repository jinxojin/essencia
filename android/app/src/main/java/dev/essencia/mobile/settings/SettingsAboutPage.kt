package dev.essencia.mobile.settings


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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.BuildConfig
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwIconButton
import dev.essencia.mobile.components.AdwNavigationRow
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwPropertyRow
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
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
private const val ESSENCIA_KOFI_URL = "https://ko-fi.com/essencia"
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

    AdwPreferencesGroup(title = "Essencia") {
        AdwPropertyRow(
            label = "Version",
            value = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            mono = true,
        )
        EssenciaDivider()
        AdwNavigationRow(
            title = "Setup guide",
            onClick = onOpenSetupGuide,
        )
        EssenciaDivider()
        AdwRowContainer {
            SettingsCardTitle("App update")
            Spacer(modifier = Modifier.height(2.dp))
            SettingsCardDescription("Manual GitHub check · checksum verified.")
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            AdwButton(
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
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        if (!canInstall) {
                            AdwButton(
                                label = "Allow app installs",
                                modifier = Modifier.fillMaxWidth(),
                                variant = EssenciaButtonVariant.Secondary,
                                onClick = {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:${context.packageName}"),
                                    )
                                    val opened = runCatching {
                                        context.startActivity(intent)
                                    }.isSuccess
                                    if (!opened) status = "Settings did not open."
                                },
                            )
                            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        }
                        if (installing) {
                            AdwButton(
                                label = "Installing…",
                                modifier = Modifier.fillMaxWidth(),
                                variant = EssenciaButtonVariant.Execute,
                                enabled = false,
                                onClick = {},
                            )
                        } else if (confirmReady) {
                            AdwButton(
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
                            AdwButton(
                                label = "Downloading",
                                modifier = Modifier.fillMaxWidth(),
                                variant = EssenciaButtonVariant.Execute,
                                enabled = false,
                                onClick = {},
                            )
                        } else {
                            AdwButton(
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
                modifier = Modifier.heightIn(min = 28.dp),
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
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))

    AdwPreferencesGroup(title = "Open-source licenses") {
        AdwNavigationRow(
            title = "Source code",
            subtitle = "github.com/jinxojin/essencia",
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
        EssenciaDivider()
        AdwNavigationRow(
            title = "Third-party notices",
            subtitle = "GPL-3.0-or-later · UniFFI portions MPL-2.0",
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
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))

    AdwPreferencesGroup(title = "Support Essencia") {
        AdwRowContainer {
            SettingsCardDescription(
                "Essencia is free and open source with no ads or paid " +
                    "features. Voluntary tips help fund development.",
            )
        }
        EssenciaDivider()
        AdwNavigationRow(
            title = "Ko-fi",
            subtitle = "ko-fi.com/essencia",
            onClick = {
                val opened = runCatching {
                    context.startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse(ESSENCIA_KOFI_URL),
                        ),
                    )
                }.isSuccess
                if (!opened) status = "The link did not open."
            },
        )
        EssenciaDivider()
        AdwPropertyRow(
            label = "Bitcoin (on-chain)",
            value = ESSENCIA_BITCOIN_ADDRESS,
            mono = true,
            trailing = {
                AdwIconButton(
                    icon = UiIcon.Copy,
                    contentDescription = "Copy Bitcoin address",
                    onClick = {
                        copyTextToClipboard(
                            context = context,
                            label = "Essencia Bitcoin address",
                            text = ESSENCIA_BITCOIN_ADDRESS,
                            toastMessage = "Bitcoin address copied.",
                        )
                    },
                )
            },
        )
    }
}
