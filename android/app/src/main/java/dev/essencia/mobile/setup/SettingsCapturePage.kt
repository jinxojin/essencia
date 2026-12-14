package dev.essencia.mobile.setup

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Capture settings (ADR-0084 organisation):
 * 1. Accessibility service status (the prerequisite).
 * 2. Essential Key presses (the main configuration).
 * 3. Other capture methods (volume shortcut, hold-to-talk,
 *    clipboard suggestions, assistant action, notification actions).
 * 4. Freeing single press on Nothing phones (optional, last) —
 *    explained as optional because double/triple/press-and-hold
 *    already work without it.
 */
@Composable
internal fun SettingsCapturePage(
    accessibilityOn: Boolean,
    singlePressFreed: Boolean,
    nothingPackages: List<NothingPackageState>,
    volumeShortcut: Boolean,
    onVolumeShortcutChange: (Boolean) -> Unit,
    holdToTalk: Boolean,
    onHoldToTalkChange: (Boolean) -> Unit,
    clipboardSuggest: Boolean,
    onClipboardSuggestChange: (Boolean) -> Unit,
    captureNotif: Boolean,
    notifPermissionNeeded: Boolean,
    onCaptureNotifChange: (Boolean) -> Unit,
    onRequestCaptureNotifPermission: () -> Unit,
    essentialActions: Map<String, String>,
    onEssentialPickerGesture: (String) -> Unit,
    assistAction: String,
    onAssistActionChange: (String) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val singleFreed = nothingPackages.isEmpty() || singlePressFreed

    // 1. Prerequisite status.
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Accessibility service")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            when {
                !accessibilityOn ->
                    "Required for Essential Key presses and the " +
                        "volume-down shortcut. Android will ask you " +
                        "to allow Essencia."
                nothingPackages.isNotEmpty() && !singlePressFreed ->
                    "Enabled. Press-and-hold, double press, and " +
                        "triple press work. Single press is optional " +
                        "and still belongs to Nothing — see the last " +
                        "section if you want to change that."
                else ->
                    "Enabled. Essential Key presses and the " +
                        "volume-down shortcut are available."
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
                    context.startActivity(
                        Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS),
                    )
                },
            )
        }
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))

    // 2. Main configuration: what each Essential Key press does.
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Essential Key presses")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Choose an action for each press pattern. Text and " +
                "Voice open the capture composer with a screenshot; " +
                "Open opens Essencia. Changes apply immediately.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssentialGestureRow(
            label = "Single press",
            valueLabel = essentialActionLabel(
                essentialActions.getValue(CaptureAccessibles.GESTURE_SINGLE),
            ),
            enabled = singleFreed,
            onClick = {
                onEssentialPickerGesture(CaptureAccessibles.GESTURE_SINGLE)
            },
        )
        if (!singleFreed) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Not available until single press is freed in the " +
                    "last section.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.caption,
            )
        }
        EssenciaDivider()
        EssentialGestureRow(
            label = "Press and hold",
            valueLabel = essentialActionLabel(
                essentialActions.getValue(CaptureAccessibles.GESTURE_HOLD),
            ),
            enabled = true,
            onClick = {
                onEssentialPickerGesture(CaptureAccessibles.GESTURE_HOLD)
            },
        )
        EssenciaDivider()
        EssentialGestureRow(
            label = "Double press",
            valueLabel = essentialActionLabel(
                essentialActions.getValue(CaptureAccessibles.GESTURE_DOUBLE),
            ),
            enabled = true,
            onClick = {
                onEssentialPickerGesture(CaptureAccessibles.GESTURE_DOUBLE)
            },
        )
        EssenciaDivider()
        EssentialGestureRow(
            label = "Triple press",
            valueLabel = essentialActionLabel(
                essentialActions.getValue(CaptureAccessibles.GESTURE_TRIPLE),
            ),
            enabled = true,
            onClick = {
                onEssentialPickerGesture(CaptureAccessibles.GESTURE_TRIPLE)
            },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))

    // 3. Every other way to start a capture, in one card.
    EssenciaCard(padding = EssenciaSpacing.md) {
        SettingsCardTitle("Other capture methods")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "Volume keys, the assistant gesture, hold-to-talk, " +
                "clipboard suggestions, and notification actions.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        SettingsSwitchSection(
            title = "Volume-down shortcut",
            description = "Double-press: text. Press-and-hold: " +
                "voice. Single press still adjusts volume.",
            checked = volumeShortcut,
            onCheckedChange = { enabled ->
                onVolumeShortcutChange(enabled)
                CaptureAccessibles.setVolumeShortcut(context, enabled)
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Hold to talk",
            description = "Voice started by holding the Essential " +
                "Key or power button submits when you let go. " +
                "Off = tap send. Text captures are unaffected.",
            checked = holdToTalk,
            onCheckedChange = { enabled ->
                onHoldToTalkChange(enabled)
                CaptureAccessibles.setHoldToTalk(context, enabled)
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Clipboard suggestions",
            description = "When you open Essencia, offer to " +
                "capture copied text or images. Essencia reads " +
                "the clipboard only while it is open — never in " +
                "the background — and never reads clips marked " +
                "sensitive.",
            checked = clipboardSuggest,
            onCheckedChange = { enabled ->
                onClipboardSuggestChange(enabled)
                CaptureAccessibles.setClipboardSuggestEnabled(context, enabled)
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsCardTitle("Assistant action")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "What holding the power button does when Essencia is " +
                "the default assistant.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssenciaPillRow {
            listOf(
                CaptureAccessibles.ASSIST_SCREENSHOT_TEXT to "Text",
                CaptureAccessibles.ASSIST_SCREENSHOT_VOICE to "Voice",
                CaptureAccessibles.ASSIST_OPEN_APP to "Open",
            ).forEach { (key, label) ->
                EssenciaPill(
                    label = label,
                    selected = assistAction == key,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onAssistActionChange(key)
                        CaptureAccessibles.setAssistAction(context, key)
                    },
                )
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssenciaButton(
            label = "Choose default assistant app",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            onClick = {
                try {
                    context.startActivity(
                        Intent(
                            AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
                        ),
                    )
                } catch (e: ActivityNotFoundException) {
                    context.startActivity(Intent(AndroidSettings.ACTION_SETTINGS))
                }
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Capture notification",
            description = "Show text, voice, and open actions " +
                "in the notification shade.",
            checked = captureNotif,
            onCheckedChange = { enabled ->
                if (enabled && notifPermissionNeeded) {
                    onRequestCaptureNotifPermission()
                } else {
                    onCaptureNotifChange(enabled)
                }
            },
        )
    }

    // 4. Optional Nothing-only step, kept last and clearly optional.
    // Nothing to show on devices without Nothing's handlers.
    if (nothingPackages.isNotEmpty()) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaCard(padding = EssenciaSpacing.md) {
            SettingsCardTitle("Single press (Nothing phones)")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                if (singlePressFreed) {
                    "Freed — Essencia can handle single press now. " +
                        "Re-enable a package below to give single " +
                        "press back to Nothing."
                } else {
                    "Optional. By default Nothing's Essential Space " +
                        "handles single press, and Essencia's other " +
                        "press patterns already work. Only free " +
                        "single press if you want Essencia to handle " +
                        "that press too."
                },
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            nothingPackages.forEach { state ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            state.label,
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                        )
                        Text(
                            if (state.enabled) {
                                "Enabled — handles single press"
                            } else {
                                "Disabled — freed"
                            },
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                        )
                    }
                    EssenciaButton(
                        label = "App info",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = {
                            context.startActivity(
                                Intent(
                                    AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:${state.pkg}"),
                                ),
                            )
                        },
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
            if (!singlePressFreed) {
                Text(
                    "To free single press: open App info for " +
                        "Essential Space, then Disable it. If " +
                        "Disable is greyed out: App info → ⋮ menu " +
                        "→ Allow restricted settings, then Disable.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                EssenciaButton(
                    label = "Open Nothing Intelligence toolkit",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = {
                        val toolkit = Intent().apply {
                            component = ComponentName(
                                "com.nothing.essentialintelligence",
                                "com.nothing.essentialintelligence.MainActivity",
                            )
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        try {
                            context.startActivity(toolkit)
                        } catch (e: ActivityNotFoundException) {
                            context.startActivity(
                                Intent(AndroidSettings.ACTION_SETTINGS),
                            )
                        }
                    },
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    "Optional alternative — only needed if App " +
                        "info will not let you disable Essential " +
                        "Space. Press-and-hold, double press, and " +
                        "triple press work without this step.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Text(
                    "Advanced: free it from a computer (ADB, one-time)",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsMonoPanel(
                    "adb shell pm disable-user --user 0 " +
                        "com.nothing.ntessentialspace\n" +
                        "adb shell pm disable-user --user 0 " +
                        "com.nothing.ntessentialrecorder\n" +
                        "Restore: adb shell pm enable <package>",
                )
            }
        }
    }
}
