package dev.essencia.mobile.setup

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.essencia.mobile.R
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.home.TaskReminderScheduler
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    onEssentialActionChange: (String, String) -> Unit,
    assistAction: String,
    onAssistActionChange: (String) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    // Essential Key action picker (ADR-0037): one sheet per gesture,
    // plus the installed-app picker opened from OPEN_CUSTOM_APP.
    var essentialPickerGesture by remember { mutableStateOf<String?>(null) }
    // Open-app picker (2026-12-14): choosing OPEN_CUSTOM_APP in the
    // gesture picker opens this installed-apps sheet on top.
    var appPickerGesture by remember { mutableStateOf<String?>(null) }
    var appSearchDraft by remember { mutableStateOf("") }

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    "Installed outside Google Play? If Essencia is " +
                        "greyed out as a restricted setting, open " +
                        "App info below, enable Allow restricted " +
                        "settings (in the ⋮ menu or at the bottom of " +
                        "App info), then return to Accessibility " +
                        "settings.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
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
                essentialPickerGesture = CaptureAccessibles.GESTURE_SINGLE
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
                essentialPickerGesture = CaptureAccessibles.GESTURE_HOLD
            },
        )
        EssenciaDivider()
        EssentialGestureRow(
            label = "Double press",
            valueLabel = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_DOUBLE),
            enabled = true,
            onClick = {
                essentialPickerGesture = CaptureAccessibles.GESTURE_DOUBLE
            },
        )
        EssenciaDivider()
        EssentialGestureRow(
            label = "Triple press",
            valueLabel = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_TRIPLE),
            enabled = true,
            onClick = {
                essentialPickerGesture = CaptureAccessibles.GESTURE_TRIPLE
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
                    fontWeight = FontWeight.SemiBold,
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
    // Essential Key action picker (ADR-0037): one sheet per gesture,
    // check mark on the current action. Single press additionally
    // offers "Follow assistant action" (the pre-configuration default).
    essentialPickerGesture?.let { gesture ->
        val options = if (gesture == CaptureAccessibles.GESTURE_SINGLE) {
            listOf(
                CaptureAccessibles.ACTION_ASSISTANT,
                CaptureAccessibles.ACTION_SCREENSHOT_TEXT,
                CaptureAccessibles.ACTION_SCREENSHOT_VOICE,
                CaptureAccessibles.ACTION_OPEN_APP,
                CaptureAccessibles.ACTION_CAMERA,
                CaptureAccessibles.ACTION_FLASHLIGHT,
                CaptureAccessibles.ACTION_SOUND_MODE,
                CaptureAccessibles.ACTION_DND,
                CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
                CaptureAccessibles.ACTION_NONE,
            )
        } else {
            listOf(
                CaptureAccessibles.ACTION_SCREENSHOT_TEXT,
                CaptureAccessibles.ACTION_SCREENSHOT_VOICE,
                CaptureAccessibles.ACTION_OPEN_APP,
                CaptureAccessibles.ACTION_CAMERA,
                CaptureAccessibles.ACTION_FLASHLIGHT,
                CaptureAccessibles.ACTION_SOUND_MODE,
                CaptureAccessibles.ACTION_DND,
                CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
                CaptureAccessibles.ACTION_NONE,
            )
        }
        EssenciaModalSheet(onDismiss = { essentialPickerGesture = null }) {
            Text(
                essentialGestureLabel(gesture),
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            options.forEach { action ->
                val selected = essentialActions[gesture] == action
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable {
                            if (action == CaptureAccessibles.ACTION_OPEN_CUSTOM_APP) {
                                appPickerGesture = gesture
                            } else {
                                CaptureAccessibles.setEssentialGestureAction(
                                    context,
                                    gesture,
                                    action,
                                )
                                onEssentialActionChange(gesture, action)
                                essentialPickerGesture = null
                            }
                        }
                        .semantics {
                            contentDescription = essentialActionLabel(action)
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        essentialActionLabel(action),
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = if (selected) {
                            FontWeight.SemiBold
                        } else {
                            FontWeight.Normal
                        },
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) {
                        Icon(
                            painter = painterResource(
                                R.drawable.ic_check,
                            ),
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }

    // Open-app picker (2026-12-14): installed launchable apps for
    // one gesture's OPEN_CUSTOM_APP action, opened on top of the
    // gesture picker. Essencia itself is excluded (plain Open).
    appPickerGesture?.let { gesture ->
        InstalledAppPickerSheet(
            searchDraft = appSearchDraft,
            onSearchDraftChange = { appSearchDraft = it },
            onDismiss = { appPickerGesture = null },
            onSelected = { pkg ->
                CaptureAccessibles.setEssentialGestureAction(
                    context,
                    gesture,
                    CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
                )
                CaptureAccessibles.setOpenAppPackage(
                    context,
                    gesture,
                    pkg,
                )
                onEssentialActionChange(
                    gesture,
                    CaptureAccessibles.ACTION_OPEN_CUSTOM_APP,
                )
                appPickerGesture = null
                essentialPickerGesture = null
                appSearchDraft = ""
            },
        )
    }
}

@Composable
private fun InstalledAppPickerSheet(
    searchDraft: String,
    onSearchDraftChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSelected: (String) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val apps by produceState<List<Pair<String, String>>?>(
        initialValue = null,
        context,
    ) {
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val launchIntent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(launchIntent, 0)
                .mapNotNull { resolve ->
                    val pkg = resolve.activityInfo.packageName
                    if (pkg == context.packageName) {
                        null
                    } else {
                        resolve.loadLabel(pm).toString() to pkg
                    }
                }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }
        }
    }
    val installed = apps
    val filteredApps = if (installed == null) {
        emptyList()
    } else if (searchDraft.isBlank()) {
        installed
    } else {
        installed.filter { (label, pkg) ->
            label.contains(searchDraft, ignoreCase = true) ||
                pkg.contains(searchDraft, ignoreCase = true)
        }
    }
    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            "Open app",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            "Choose the app this press opens.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaTextField(
            value = searchDraft,
            onValueChange = onSearchDraftChange,
            placeholder = "Search apps",
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp),
        ) {
            if (installed == null) {
                Text(
                    "Loading apps…",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            } else {
                LazyColumn {
                    items(filteredApps, key = { it.second }) { (label, pkg) ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelected(pkg) }
                                .padding(vertical = EssenciaSpacing.sm),
                        ) {
                            Text(
                                label,
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                pkg,
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    }
}
