package dev.essencia.mobile.trash

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle

/**
 * Trash (M1): soft-deleted captures waiting for an explicit
 * decision — restore to the active list, or delete forever
 * (tombstone stub remains for sync convergence, by design).
 */
@Composable
fun TrashScreen(
    core: CoreHandle,
    onChanged: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val colors = EssenciaTheme.colors
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<CaptureFfi>>(emptyList()) }
    var pendingPurge by remember { mutableStateOf<CaptureFfi?>(null) }
    var refreshTick by remember { mutableStateOf(0) }

    LaunchedEffect(core, refreshTick) {
        items = withContext(Dispatchers.IO) { core.listTrashedCaptures(50u) }
    }

    fun reload() {
        refreshTick++
        onChanged()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (onBack != null) {
            EssenciaButton(
                label = "Back",
                variant = EssenciaButtonVariant.Ghost,
                onClick = onBack,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
        Text(
            "Trash",
            fontSize = EssenciaTypeSizes.xl,
            color = colors.textDisplay,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "Trashed notes stay here until you restore or delete them forever. " +
                "Deleting forever cannot be undone.",
            fontSize = EssenciaTypeSizes.small,
            color = colors.textSecondary,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        if (items.isEmpty()) {
            EssenciaEmptyState(
                title = "Trash is empty",
                body = "Notes you trash will wait here for a second look.",
            )
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(items) { note ->
                    EssenciaCard {
                        Text(
                            note.title.ifBlank { "(untitled)" },
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (note.body.isNotBlank()) {
                            Text(
                                note.body,
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.small,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (note.summary.isNotBlank() && note.summary != note.title) {
                            Text(
                                note.summary,
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.small,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row {
                            EssenciaStatusChip(
                                label = "TRASHED ${note.trashedAt ?: ""}".trim(),
                            )
                            if (note.kind == "voice") {
                                EssenciaStatusChip(
                                    label = "VOICE ${note.audioDuration ?: ""}".trim(),
                                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        // Right-aligned actions, matching NoteCard rhythm.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            EssenciaButton(
                                label = "Restore",
                                variant = EssenciaButtonVariant.Secondary,
                                onClick = {
                                    scope.launch {
                                        try {
                                            withContext(Dispatchers.IO) {
                                                core.restoreCapture(note.id)
                                            }
                                            reload()
                                        } catch (e: Exception) {
                                            // Surfaced by the empty state
                                            // disappearing on next reload;
                                            // restore failures are rare and
                                            // the item simply stays trashed.
                                        }
                                    }
                                },
                            )
                            EssenciaButton(
                                label = "Delete forever",
                                modifier = Modifier.padding(start = EssenciaSpacing.sm),
                                variant = EssenciaButtonVariant.Destructive,
                                onClick = { pendingPurge = note },
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
            }
        }
    }

    pendingPurge?.let { note ->
        EssenciaModalSheet(onDismiss = { pendingPurge = null }) {
            Text(
                "Delete forever?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.md,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${note.title.ifBlank { "(untitled)" }}\" will be permanently " +
                    "deleted on this phone and every paired device. This cannot " +
                    "be undone.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Row {
                EssenciaButton(
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { pendingPurge = null },
                )
                EssenciaButton(
                    label = "Delete forever",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    core.deleteCapture(note.id)
                                }
                            } catch (e: Exception) {
                                // Item remains visible on next reload.
                            }
                            pendingPurge = null
                            reload()
                        }
                    },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                note.id,
                color = colors.textMuted,
                fontSize = EssenciaTypeSizes.caption,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
        }
    }
}
