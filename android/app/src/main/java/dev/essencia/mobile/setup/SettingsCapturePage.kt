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

@Composable
internal fun SettingsCapturePage(
    accessibilityOn: Boolean,
    singlePressFreed: Boolean,
    nothingPackages: List<NothingPackageState>,
    volumeShortcut: Boolean,
    onVolumeShortcutChange: (Boolean) -> Unit,
    holdToTalk: Boolean,
    onHoldToTalkChange: (Boolean) -> Unit,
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

    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsCardTitle("Essential Key & hotkeys")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            if (accessibilityOn && singlePressFreed) {
                "On, single press freed below. What each press " +
                    "does is configurable in Essential Key presses."
            } else if (accessibilityOn) {
                "On. Single press stays with Essential Space until " +
                    "freed below; all press actions are configurable."
            } else {
                "Off. Enable Essencia in Android Accessibility " +
                    "settings for Essential Key and volume shortcuts. " +
                    "Single press stays with Essential Space."
            },
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaButton(
            label = "Open accessibility settings",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            onClick = {
                context.startActivity(
                    Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS),
                )
            },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsSwitchSection(
            title = "Volume-down shortcut",
            description = "Double-press: text. Long-press: voice. " +
                "Single press still adjusts volume.",
            checked = volumeShortcut,
            onCheckedChange = { enabled ->
                onVolumeShortcutChange(enabled)
                CaptureAccessibles.setVolumeShortcut(context, enabled)
            },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsCardTitle("Free the single press")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            when {
                nothingPackages.isEmpty() ->
                    "Nothing Essential handlers not found on this device."
                singlePressFreed ->
                    "Freed — single press now follows your Assistant action below."
                else ->
                    "Nothing OS owns the single press (Essential Space). " +
                        "Free it below so Essencia gets it too; double, " +
                        "triple, and long press already work."
            },
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaButton(
            label = "Open Intelligence toolkit",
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
                    context.startActivity(Intent(AndroidSettings.ACTION_SETTINGS))
                }
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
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
                            "Enabled (owns single press)"
                        } else {
                            "Disabled — freed"
                        },
                        color = colors.textMuted,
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
                                android.net.Uri.parse("package:${state.pkg}"),
                            ),
                        )
                    },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
        Text(
            "If Disable is greyed out: App info → ⋮ menu → Allow " +
                "restricted settings, then Disable. Restore with " +
                "Enable on the same page.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        SettingsMonoPanel(
            "Desktop ADB alternative (one-time):\n" +
                "adb shell pm disable-user --user 0 " +
                "com.nothing.ntessentialspace\n" +
                "adb shell pm disable-user --user 0 " +
                "com.nothing.ntessentialrecorder\n" +
                "Restore: adb shell pm enable <package>",
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsCardTitle("Essential Key presses")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        SettingsCardDescription(
            "What each Essential Key press does. Changes apply right away.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        // Single press only reaches Essencia once
        // Essential Space is freed (card above);
        // on non-Nothing devices nothing blocks it.
        val singleFreed = nothingPackages.isEmpty() || singlePressFreed
        EssentialGestureRow(
            label = "Single press",
            valueLabel = essentialActionLabel(
                essentialActions.getValue(
                    CaptureAccessibles.GESTURE_SINGLE,
                ),
            ),
            enabled = singleFreed,
            onClick = {
                onEssentialPickerGesture(CaptureAccessibles.GESTURE_SINGLE)
            },
        )
        if (!singleFreed) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Stays with Essential Space until freed above.",
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
            )
        }
        EssenciaDivider()
        EssentialGestureRow(
            label = "Press and hold",
            valueLabel = essentialActionLabel(
                essentialActions.getValue(
                    CaptureAccessibles.GESTURE_HOLD,
                ),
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
                essentialActions.getValue(
                    CaptureAccessibles.GESTURE_DOUBLE,
                ),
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
                essentialActions.getValue(
                    CaptureAccessibles.GESTURE_TRIPLE,
                ),
            ),
            enabled = true,
            onClick = {
                onEssentialPickerGesture(CaptureAccessibles.GESTURE_TRIPLE)
            },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsSwitchSection(
            title = "Hold to talk",
            description = "Voice started by holding the " +
                "Essential Key or power button submits " +
                "the moment you let go. Off = tap send. " +
                "Text captures are unaffected.",
            checked = holdToTalk,
            onCheckedChange = { enabled ->
                onHoldToTalkChange(enabled)
                CaptureAccessibles.setHoldToTalk(
                    context, enabled,
                )
            },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsCardTitle("Assistant action")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "What the default-assistant gesture (hold power) does.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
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
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaButton(
            label = "Set as default assistant",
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
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsSwitchSection(
            title = "Capture notification",
            description = "Ongoing text, voice, and open " +
                "actions in your notification shade.",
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
}
