package dev.essencia.mobile.settings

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
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.essencia.mobile.components.AdwActionRow
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwNavigationRow
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.AdwSegmentedRow
import dev.essencia.mobile.components.AdwSwitchRow
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.home.TaskReminderScheduler
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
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
    AdwPreferencesGroup(title = "Accessibility service") {
        AdwActionRow(
            title = "Service status",
            subtitle = when {
                !accessibilityOn ->
                    "Off. Needed for Essential Key and volume shortcut."
                nothingPackages.isNotEmpty() && !singlePressFreed ->
                    "Active. Single press still held by Nothing."
                else ->
                    "Active."
            },
        )
        if (!accessibilityOn) {
            EssenciaDivider()
            AdwRowContainer {
                AdwButton(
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
                        "If disabled, allow restricted settings in App info.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    AdwButton(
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
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))

    // 2. Main configuration: what each Essential Key press does.
    AdwPreferencesGroup(title = "Essential Key presses") {
        AdwNavigationRow(
            title = "Single press",
            subtitle = if (!singleFreed) "Free single press below to assign." else null,
            value = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_SINGLE),
            enabled = singleFreed,
            onClick = { essentialPickerGesture = CaptureAccessibles.GESTURE_SINGLE },
        )
        EssenciaDivider()
        AdwNavigationRow(
            title = "Press and hold",
            value = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_HOLD),
            onClick = { essentialPickerGesture = CaptureAccessibles.GESTURE_HOLD },
        )
        EssenciaDivider()
        AdwNavigationRow(
            title = "Double press",
            value = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_DOUBLE),
            onClick = { essentialPickerGesture = CaptureAccessibles.GESTURE_DOUBLE },
        )
        EssenciaDivider()
        AdwNavigationRow(
            title = "Triple press",
            value = essentialGestureValueLabel(context, essentialActions, CaptureAccessibles.GESTURE_TRIPLE),
            onClick = { essentialPickerGesture = CaptureAccessibles.GESTURE_TRIPLE },
        )
    }
    Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))

    // 3. Every other way to start a capture, in one boxed list.
    val assistKeys = listOf(
        CaptureAccessibles.ASSIST_SCREENSHOT_TEXT,
        CaptureAccessibles.ASSIST_SCREENSHOT_VOICE,
        CaptureAccessibles.ASSIST_OPEN_APP,
    )
    val assistLabels = listOf("Text", "Voice", "Open")
    val selectedAssistIndex = assistKeys.indexOf(assistAction).coerceAtLeast(0)
    AdwPreferencesGroup(title = "Other capture methods") {
        AdwSegmentedRow(
            title = "Assistant action",
            subtitle = "Power button hold action.",
            options = assistLabels,
            selectedIndex = selectedAssistIndex,
            onSelect = { idx ->
                val key = assistKeys[idx]
                onAssistActionChange(key)
                CaptureAccessibles.setAssistAction(context, key)
            },
        )
        EssenciaDivider()
        AdwNavigationRow(
            title = "Default assistant app",
            subtitle = "Turn on Use screenshot in Digital assistant " +
                "settings. Power-button capture then grabs screenshots " +
                "without Accessibility.",
            onClick = {
                try {
                    context.startActivity(
                        Intent(AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                    )
                } catch (e: ActivityNotFoundException) {
                    context.startActivity(Intent(AndroidSettings.ACTION_SETTINGS))
                }
            },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Volume-down shortcut",
            subtitle = "Double-press: text · Hold: voice",
            checked = volumeShortcut,
            onCheckedChange = { enabled ->
                onVolumeShortcutChange(enabled)
                CaptureAccessibles.setVolumeShortcut(context, enabled)
            },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Hold to talk",
            checked = holdToTalk,
            onCheckedChange = { enabled ->
                onHoldToTalkChange(enabled)
                CaptureAccessibles.setHoldToTalk(context, enabled)
            },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Clipboard suggestions",
            checked = clipboardSuggest,
            onCheckedChange = { enabled ->
                onClipboardSuggestChange(enabled)
                CaptureAccessibles.setClipboardSuggestEnabled(context, enabled)
            },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Capture notification",
            subtitle = "Text, Voice, and Tape shortcuts.",
            checked = captureNotif,
            onCheckedChange = { enabled ->
                if (enabled && notifPermissionNeeded) {
                    onRequestCaptureNotifPermission()
                } else {
                    onCaptureNotifChange(enabled)
                }
            },
        )
        EssenciaDivider()
        AdwSwitchRow(
            title = "Task reminders",
            subtitle = "Alert 30 minutes before due.",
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
            EssenciaDivider()
            AdwRowContainer {
                AdwButton(
                    label = "Allow exact alarms",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = openExactAlarmSettings,
                )
            }
        }
    }

    // 4. Optional Nothing-only step, kept last and clearly optional.
    if (nothingPackages.isNotEmpty()) {
        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
        AdwPreferencesGroup(
            title = "Single press (Nothing phones)",
            description = if (singlePressFreed) {
                "Ready."
            } else {
                "Optional. Other presses work without this."
            },
        ) {
            nothingPackages.forEachIndexed { index, state ->
                if (index > 0) EssenciaDivider()
                AdwActionRow(
                    title = state.label,
                    subtitle = if (state.enabled) {
                        "Enabled. Handles single press"
                    } else {
                        "Disabled. Freed"
                    },
                    trailing = {
                        AdwButton(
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
                    },
                )
            }
            if (!singlePressFreed) {
                EssenciaDivider()
                AdwRowContainer {
                    Text(
                        "Disable Essential Space in App info.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Text(
                        "ADB (one-time)",
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.small,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    SettingsMonoPanel(
                        "adb shell pm disable-user --user 0 " +
                            "com.nothing.ntessentialspace\n" +
                            "adb shell pm disable-user --user 0 " +
                            "com.nothing.ntessentialrecorder\n" +
                            "Restore: adb shell pm enable <package>",
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Text(
                        "Also works with Wireless debugging. Keeps app data.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                    )
                }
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
                CaptureAccessibles.ACTION_MEETING,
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
                CaptureAccessibles.ACTION_MEETING,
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
                            painter = EssenciaIcons.painter(UiIcon.Check),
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
