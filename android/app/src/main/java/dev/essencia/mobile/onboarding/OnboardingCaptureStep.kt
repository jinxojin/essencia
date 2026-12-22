package dev.essencia.mobile.onboarding

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.setup.SettingsCardDescription
import dev.essencia.mobile.setup.SettingsCardTitle
import dev.essencia.mobile.setup.SettingsMonoPanel
import dev.essencia.mobile.setup.isEssentialKeyServiceEnabled
import dev.essencia.mobile.setup.nothingPackageStates
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.widget.CaptureShortcutsWidgetProvider

/** One-time ADB disable for the official Nothing Space/Recorder
 *  handlers (mirrors Settings > Capture's advanced section,
 *  2026-12-22 polish): copyable, restore is `pm enable <package>`. */
private const val NOTHING_ADB_DISABLE_COMMAND =
    "adb shell pm disable-user --user 0 com.nothing.ntessentialspace\n" +
        "adb shell pm disable-user --user 0 com.nothing.ntessentialrecorder"

/**
 * Step 2 — Capture setup (ADR-0108 phase 4): adaptive on the live
 * [nothingPackageStates] probe — Nothing phones get the Essential Key
 * accessibility card (+ the Android 13+ restricted-settings explainer
 * and the optional ADB free-Essential-Space/Recorder section,
 * 2026-12-22 polish), everyone else gets the default-assistant card
 * (+ the optional Quick Capture widget pin when the launcher supports
 * it). A microphone permission card sits below; every live state
 * re-probes on ON_RESUME so returning from system settings reflects
 * reality. Capture works without any of it — Continue is always
 * available.
 */
@Composable
internal fun OnboardingCaptureStep(onContinue: () -> Unit) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    // ON_RESUME re-probe (SetupScreen pattern): every probe below is
    // keyed on this tick, so returning from any system surface re-reads
    // live state instead of showing a stale snapshot.
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val accessibilityOn = remember(resumeTick) { isEssentialKeyServiceEnabled(context) }
    val nothingPackages = remember(resumeTick) { nothingPackageStates(context) }
    val isNothingPhone = nothingPackages.isNotEmpty()
    var micGranted by remember(resumeTick) {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> micGranted = granted }

    SettingsCardTitle("Capture")
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    SettingsCardDescription(
        "Capture happens from outside the app — hotkeys, the share " +
            "sheet, and quick settings. Set it up now or later.",
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

    if (isNothingPhone) {
        EssenciaCard(padding = EssenciaSpacing.md) {
            SettingsCardTitle("Essential Key")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = if (accessibilityOn) {
                    "Enabled. Essential Key presses and the volume-down " +
                        "shortcut are available."
                } else {
                    "Required for Essential Key presses and the volume-" +
                        "down shortcut. Android will ask you to allow " +
                        "Essencia."
                },
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            if (!accessibilityOn) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                EssenciaButton(
                    label = "Open Android Accessibility settings",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS),
                            )
                        } catch (_: ActivityNotFoundException) {
                            // No accessibility surface on this build.
                        }
                    },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    RestrictedSettingsSection()
                }
            }
            // Official Nothing Space / Recorder free section
            // (2026-12-22 polish): Essential Key presses collide with
            // the stock handlers, so highlight the one-time ADB disable
            // (nothing is deleted; 'pm enable' restores either app),
            // with a copyable command + toast. Shown on every Nothing
            // phone — the disable command is idempotent, so it stays an
            // honest one-tap escape hatch even after a partial free.
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Text(
                text = "Free Essential Space & Recorder (optional)",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = "Essencia's Essential Key replaces the official " +
                    "Nothing Space and Recorder shortcuts. To free the " +
                    "key from them, disable both apps for this user from " +
                    "a computer (USB debugging on; nothing is deleted, " +
                    "and 'pm enable' restores either app):",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsMonoPanel(
                NOTHING_ADB_DISABLE_COMMAND + "\nRestore: adb shell pm enable <package>",
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Copy ADB command",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    clipboard.setText(AnnotatedString(NOTHING_ADB_DISABLE_COMMAND))
                    AppToasts.notify(context, "ADB command copied")
                },
            )
        }
    } else {
        EssenciaCard(padding = EssenciaSpacing.md) {
            SettingsCardTitle("Capture shortcuts")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            SettingsCardDescription(
                "Essencia captures through your default assistant action " +
                    "and the share sheet. The Quick Capture widget pins a " +
                    "one-tap capture to your home screen.",
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaButton(
                label = "Choose default assistant app",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    try {
                        context.startActivity(
                            Intent(AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                        )
                    } catch (_: ActivityNotFoundException) {
                        try {
                            context.startActivity(Intent(AndroidSettings.ACTION_SETTINGS))
                        } catch (_: ActivityNotFoundException) {
                            // No settings surface on this build.
                        }
                    }
                },
            )
            if (AppWidgetManager.getInstance(context).isRequestPinAppWidgetSupported()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaButton(
                    label = "Pin Quick Capture widget",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = {
                        AppWidgetManager.getInstance(context).requestPinAppWidget(
                            ComponentName(
                                context,
                                CaptureShortcutsWidgetProvider::class.java,
                            ),
                            null,
                            null,
                        )
                    },
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Microphone")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            if (micGranted) {
                "Allowed — voice notes and transcription record audio."
            } else {
                "Voice notes and transcription need microphone access. " +
                    "Everything else captures without it."
            },
        )
        if (!micGranted) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaButton(
                label = "Allow microphone",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
            )
        }
    }

    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaButton(
        label = "Continue",
        modifier = Modifier.fillMaxWidth(),
        variant = EssenciaButtonVariant.Primary,
        onClick = onContinue,
    )
}

/** Android 13+ restricted-settings explainer: collapsed by default
 *  behind the 48dp chevron toggle (SettingsLocalAiPage DetailsToggleRow
 *  pattern); expanding reveals the note + the App info shortcut. */
@Composable
private fun RestrictedSettingsSection() {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Restricted settings",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.size(EssenciaSpacing.md))
        Box(
            modifier = Modifier
                .size(EssenciaSpacing.xxl)
                .semantics {
                    role = Role.Button
                    contentDescription = if (expanded) {
                        "Hide restricted settings help"
                    } else {
                        "Show restricted settings help"
                    }
                }
                .clip(RoundedCornerShape(EssenciaRadius.medium))
                .background(colors.surfaceRaised)
                .clickable { expanded = !expanded },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(dev.essencia.mobile.R.drawable.ic_chevron_down),
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier
                    .size(24.dp)
                    .graphicsLayer { rotationZ = if (expanded) 180f else 0f },
            )
        }
    }
    if (expanded) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            text = "Sideloaded this APK? Android shows Essencia as a " +
                "restricted setting and greys it out. Open App info, " +
                "enable Allow restricted settings (in the ⋮ menu or at " +
                "the bottom of App info), then return to Accessibility " +
                "settings.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaButton(
            label = "Open Essencia App info",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Ghost,
            onClick = {
                try {
                    context.startActivity(
                        Intent(
                            AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            "package:${context.packageName}".toUri(),
                        ),
                    )
                } catch (_: ActivityNotFoundException) {
                    // No app-details surface on this build.
                }
            },
        )
    }
}