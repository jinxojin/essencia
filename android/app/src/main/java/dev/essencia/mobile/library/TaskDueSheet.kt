package dev.essencia.mobile.library

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.ADW_ROW_PAD_H
import dev.essencia.mobile.components.ADW_ROW_PAD_V
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwSwitchRow
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.home.taskDueDateTime
import dev.essencia.mobile.home.taskDueLabel
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import android.text.format.DateFormat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import uniffi.essencia_core.TaskFfi

private val sheetDateFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ENGLISH)

private val sheetTime24hFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

private val sheetTime12hFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)

/**
 * Manual due-date/time editor for a linked task (inspector parity with
 * desktop Quick Capture's due field). A flat [EssenciaModalSheet]: a
 * tappable date row (platform [DatePickerDialog]), an "Add time" switch
 * that reveals a tappable time row ([TimePickerDialog]), a live human
 * preview of the resulting due label, and Clear / Cancel / Set actions
 * (Set is the sheet's single Primary; Clear only when the task has a
 * real due — [taskHasAnyDue]). Dates seed from the task's current
 * structured `dueAt`; the time preserves a stored non-midnight value
 * and otherwise seeds 09:00 ([initialTaskDueTime]); picking writes
 * through [onSave] / [onClear].
 */
@Composable
fun TaskDueSheet(
    task: TaskFfi,
    onDismiss: () -> Unit,
    onSave: (LocalDate, LocalTime?) -> Unit,
    onClear: () -> Unit,
) {
    val context = LocalContext.current
    val colors = EssenciaTheme.colors
    val existing = taskDueDateTime(task)
    // Any due — structured stamp or real free-text label — decides
    // CHANGE vs SET and whether Clear shows (2026-12-21 patch).
    val hasAnyDue = taskHasAnyDue(task)
    var date by remember(task.id) {
        mutableStateOf(existing?.toLocalDate() ?: LocalDate.now())
    }
    var hasTime by remember(task.id) {
        mutableStateOf(
            existing != null && existing.toLocalTime() != LocalTime.MIDNIGHT,
        )
    }
    var time by remember(task.id) {
        mutableStateOf(initialTaskDueTime(existing))
    }
    val previewDue = formatTaskDueAt(date, if (hasTime) time else null)
    val previewLabel =
        taskDueLabel(task.copy(dueAt = previewDue), LocalDateTime.now())
    // System clock preference (2026-12-23 Bucket 4): the time row and
    // the platform picker both follow the OS 12h/24h setting instead
    // of hardcoding 24h.
    val is24Hour = DateFormat.is24HourFormat(context)
    val sheetTimeFormatter =
        if (is24Hour) sheetTime24hFormatter else sheetTime12hFormatter
    val today = LocalDate.now()

    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            text = if (hasAnyDue) "Change due date" else "Set due date",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        // Quick date pills (2026-12-23 Bucket 4): seed the date in one
        // tap; the platform picker stays for any other day.
        Row(horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm)) {
            EssenciaPill(
                label = "Today",
                selected = date == today,
                onClick = { date = today },
                compact = true,
                onSheet = true,
            )
            EssenciaPill(
                label = "Tomorrow",
                selected = date == today.plusDays(1),
                onClick = { date = today.plusDays(1) },
                compact = true,
                onSheet = true,
            )
            EssenciaPill(
                label = "Next week",
                selected = date == today.plusWeeks(1),
                onClick = { date = today.plusWeeks(1) },
                compact = true,
                onSheet = true,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        AdwBoxedList {
            DuePickerRow(
                label = "Date",
                value = date.format(sheetDateFormatter),
                contentDescription = "Pick due date",
            ) {
                DatePickerDialog(
                    context,
                    DatePickerDialog.OnDateSetListener { _, year, month, day ->
                        date = LocalDate.of(year, month + 1, day)
                    },
                    date.year,
                    date.monthValue - 1,
                    date.dayOfMonth,
                ).show()
            }
            EssenciaDivider()
            AdwSwitchRow(
                title = "Add time",
                checked = hasTime,
                onCheckedChange = { hasTime = it },
                modifier = Modifier.semantics {
                    contentDescription = "Add a specific time to the due date"
                },
            )
            if (hasTime) {
                EssenciaDivider()
                DuePickerRow(
                    label = "Time",
                    value = time.format(sheetTimeFormatter),
                    contentDescription = "Pick due time",
                ) {
                    TimePickerDialog(
                        context,
                        TimePickerDialog.OnTimeSetListener { _, hour, minute ->
                            time = LocalTime.of(hour, minute)
                        },
                        time.hour,
                        time.minute,
                        is24Hour,
                    ).show()
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            text = previewLabel,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
        ) {
            if (hasAnyDue) {
                AdwButton(
                    label = "Clear",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = onClear,
                )
            }
            AdwButton(
                label = "Cancel",
                modifier = Modifier.weight(1f),
                variant = EssenciaButtonVariant.Ghost,
                onClick = onDismiss,
            )
            AdwButton(
                label = "Set",
                modifier = Modifier.weight(1f),
                variant = EssenciaButtonVariant.Primary,
                onClick = { onSave(date, if (hasTime) time else null) },
            )
        }
    }
}

/** Tappable label/value row that opens a platform date or time picker;
 *  a 48.dp target with a trailing chevron affordance. */
@Composable
private fun DuePickerRow(
    label: String,
    value: String,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .semantics { this.contentDescription = contentDescription }
            .clickable(onClick = onClick)
            .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
        )
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = value,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.body,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
        Icon(
            painter = EssenciaIcons.painter(UiIcon.ChevronRight),
            contentDescription = null,
            tint = colors.textMuted,
            modifier = Modifier
                .padding(start = EssenciaSpacing.xs)
                .size(16.dp),
        )
    }
}