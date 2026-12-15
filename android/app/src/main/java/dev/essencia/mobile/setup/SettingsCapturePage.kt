package dev.essencia.mobile.setup

import android.content.ActivityNotFoundException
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import dev.essencia.mobile.home.TaskReminderScheduler
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Capture settings (ADR-0084 organisation):
 * 1. Accessibility service status (the prerequisite).
 * 2. Essential Key presses (the main configuration).
 * 3. Other capture methods (assistant action first, then volume
 *    shortcut, hold-to-talk, clipboard suggestions, notification,
 *    task reminders).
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

    // Task reminders (ADR-0099): opt-in exact-alarm chain. State is
    // re-read on resume so returning from the system exact-alarm
    // settings re-arms scheduling without a page revisit.
    var taskReminders by remember {
        mutableStateOf(TaskReminderScheduler.isEnabled(context))
    }
    var exactAlarmsAllowed by remember {
        mutableStateOf(TaskReminderScheduler.canScheduleExact(context))
    }
    val openExactAlarmSettings = {
        try {
            context.startActivity(
                Intent(
                    AndroidSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: ActivityNotFoundException) {
            // No settings surface on this build; the switch stays
            // off-scheduled and the button remains the explanation.
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                taskReminders = TaskReminderScheduler.isEnabled(context)
                exactAlarmsAllowed = TaskReminderScheduler.canScheduleExact(context)
                if (taskReminders) TaskReminderScheduler.rescheduleAsync(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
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
                "Open opens Essencia (or your chosen app); Camera, " +
                "Flashlight, Sound mode, and Do not " +
                "disturb run system actions without capturing. " +
                "Changes apply immediately.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssentialGestureRow(
            label = "Single press",
            valueLabel = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_SINGLE),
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
            valueLabel = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_HOLD),
            enabled = true,
            onClick = {
                onEssentialPickerGesture(CaptureAccessibles.GESTURE_HOLD)
            },
        )
        EssenciaDivider()
        EssentialGestureRow(
            label = "Double press",
            valueLabel = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_DOUBLE),
            enabled = true,
            onClick = {
                onEssentialPickerGesture(CaptureAccessibles.GESTURE_DOUBLE)
            },
        )
        EssenciaDivider()
        EssentialGestureRow(
            label = "Triple press",
            valueLabel = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_TRIPLE),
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
            "The assistant gesture, volume keys, hold-to-talk, " +
                "clipboard suggestions, and notification actions.",
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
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
            description = "Holding the Essential Key to start " +
                "voice submits when you let go. Power-button " +
                "voice always tap-sends (holding power can " +
                "restart the phone). Off = tap send. Text " +
                "captures are unaffected.",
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
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        SettingsSwitchSection(
            title = "Task reminders",
            description = "Notify 30 minutes before a task's due " +
                "time, for tasks with a due time only. Off by " +
                "default; needs notification and exact-alarm " +
                "permission.",
            checked = taskReminders,
            onCheckedChange = { enabled ->
                taskReminders = enabled
                TaskReminderScheduler.setEnabled(context, enabled)
                if (enabled) {
                    if (notifPermissionNeeded) {
                        onRequestCaptureNotifPermission()
                    }
                    exactAlarmsAllowed =
                        TaskReminderScheduler.canScheduleExact(context)
                    if (!exactAlarmsAllowed) openExactAlarmSettings()
                }
            },
        )
        if (taskReminders && !exactAlarmsAllowed) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Allow exact alarms",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = openExactAlarmSettings,
            )
        }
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
                Text(
                    "Advanced: free it from a computer (ADB, one-time)",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    "ADB runs commands from a computer. Install " +
                        "Android platform-tools on the computer, " +
                        "then on this phone turn on USB debugging: " +
                        "Settings → System → Developer options → " +
                        "USB debugging (tap Build number seven " +
                        "times in Settings → About phone to show " +
                        "Developer options). Connect the phone by " +
                        "USB, tap Allow when asked, then run:",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsMonoPanel(
                    "adb shell pm disable-user --user 0 " +
                        "com.nothing.ntessentialspace\n" +
                        "adb shell pm disable-user --user 0 " +
                        "com.nothing.ntessentialrecorder\n" +
                        "Restore: adb shell pm enable <package>",
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    "Wireless debugging (in Developer options) " +
                        "works too — pair and connect the computer " +
                        "first; the commands are the same. Nothing " +
                        "is deleted: the apps are only switched " +
                        "off for this user, and the restore " +
                        "command above switches them back on.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                )
            }
        }
    }
}
