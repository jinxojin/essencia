package dev.essencia.mobile.trash

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.EssenciaBackHeader
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.library.captureCardMetaDate
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle

/**
 * Current local time in the floating `YYYY-MM-DDTHH:MM:SS` shape the
 * core's trash retention sweep expects (ADR-0075). Shared with the
 * scaffold's startup sweep.
 */
internal fun localTimestampNow(): String =
    java.time.LocalDateTime.now().format(
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
    )

/**
 * Trash: soft-deleted captures waiting for an explicit decision —
 * restore to the active list, delete forever, empty the whole trash,
 * or age out via the 30-day retention sweep on load (ADR-0075;
 * tombstone stubs remain for sync convergence, by design). Opened from
 * Settings > Storage as a full-screen swap; system Back returns to
 * Settings via the scaffold's BackHandler (ADR-0035). Cards mirror
 * the Library/Search anatomy (ADR-0030/0034): SemiBold title with
 * the mono stamp at its right, hug-content preview, right-aligned
 * actions.
 */
@Composable
fun TrashScreen(
    core: CoreHandle,
    onChanged: () -> Unit,
    onBack: (() -> Unit)? = null,
    now: java.time.Instant = java.time.Instant.now(),
) {
    val colors = EssenciaTheme.colors
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<CaptureFfi>>(emptyList()) }
    var pendingPurge by remember { mutableStateOf<CaptureFfi?>(null) }
    var pendingEmptyTrash by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(core, refreshTick) {
        // 30-day retention sweep first (ADR-0075): anything trashed
        // over 30 days ago is purged forever before the list loads,
        // so expired items never render. The scaffold count refreshes
        // when the sweep actually removed something.
        val loaded = withContext(Dispatchers.IO) {
            val purged = runCatching {
                core.purgeExpiredTrash(localTimestampNow())
            }.getOrDefault(0u)
            purged to core.listTrashedCaptures(50u)
        }
        items = loaded.second
        if (loaded.first > 0u) onChanged()
    }

    fun reload() {
        refreshTick++
        onChanged()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                start = EssenciaSpacing.md,
                end = EssenciaSpacing.md,
                top = EssenciaSpacing.md,
            ),
    ) {
        if (onBack != null) {
            EssenciaBackHeader(groupLabel = "Storage", onBack = onBack)
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
        Text(
            "Trashed notes stay here until you restore them, delete them " +
                "forever, or 30 days pass — then they are deleted forever " +
                "automatically. Deleting forever cannot be undone.",
            fontSize = EssenciaTypeSizes.small,
            color = colors.textSecondary,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        error?.let { msg ->
            EssenciaBanner(message = msg, tone = EssenciaBannerTone.Error)
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
        if (items.isNotEmpty()) {
            EssenciaButton(
                label = "Empty trash",
                variant = EssenciaButtonVariant.Destructive,
                modifier = Modifier.fillMaxWidth(),
                onClick = { pendingEmptyTrash = true },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
        if (items.isEmpty()) {
            EssenciaEmptyState(
                title = "Trash is empty",
                body = "Notes you trash will wait here for a second look.",
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = EssenciaSpacing.xl),
            ) {
                items(items, key = { it.id }) { note ->
                    EssenciaCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(
                                EssenciaSpacing.sm,
                            ),
                        ) {
                            Text(
                                note.title.ifBlank { "(untitled)" },
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = captureCardMetaDate(
                                    note.createdAt, note.hlc, now,
                                ),
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                style = androidx.compose.ui.text.TextStyle(
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 1,
                                modifier = Modifier.padding(top = EssenciaSpacing.xs),
                            )
                        }
                        val preview = note.summary.ifBlank { note.body }
                        if (preview.isNotBlank()) {
                            Text(
                                preview,
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.small,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        // Right-aligned actions, matching card rhythm.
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
                                            error = null
                                            reload()
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            error = e.message
                                                ?: "could not restore this note"
                                        }
                                    }
                                },
                            )
                            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                            EssenciaButton(
                                label = "Delete forever",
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
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${note.title.ifBlank { "(untitled)" }}\" will be permanently " +
                    "deleted on this phone and every paired device. This cannot " +
                    "be undone.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                EssenciaButton(
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { pendingPurge = null },
                )
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                EssenciaButton(
                    label = "Delete forever",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    core.deleteCapture(note.id)
                                }
                                error = null
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message
                                    ?: "could not delete this note forever"
                            }
                            pendingPurge = null
                            reload()
                        }
                    },
                )
            }
        }
    }

    if (pendingEmptyTrash) {
        EssenciaModalSheet(onDismiss = { pendingEmptyTrash = false }) {
            Text(
                "Empty trash?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                if (items.size == 1) {
                    "1 trashed capture will be permanently deleted on this " +
                        "phone and every paired device. This cannot be undone."
                } else {
                    "${items.size} trashed captures will be permanently " +
                        "deleted on this phone and every paired device. " +
                        "This cannot be undone."
                },
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                EssenciaButton(
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { pendingEmptyTrash = false },
                )
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                EssenciaButton(
                    label = "Empty trash",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { core.emptyTrash() }
                                error = null
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message ?: "could not empty the trash"
                            }
                            pendingEmptyTrash = false
                            reload()
                        }
                    },
                )
            }
        }
    }
}
