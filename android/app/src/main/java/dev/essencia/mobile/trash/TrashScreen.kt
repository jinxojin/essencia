package dev.essencia.mobile.trash

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.AdwBoxedList
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwHeaderBar
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.PicaMascotPose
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
import uniffi.essencia_core.TaskFfi

/** Shared page cap for trash list reads (scaffold count + Trash screen). */
internal const val TRASH_LIST_LIMIT = 500u

private val LOCAL_TIMESTAMP_FORMATTER: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

/**
 * Current local time in the floating `YYYY-MM-DDTHH:MM:SS` shape the
 * core's trash retention sweep expects (ADR-0075). Shared with the
 * scaffold's startup sweep.
 */
internal fun localTimestampNow(): String =
    java.time.LocalDateTime.now().format(LOCAL_TIMESTAMP_FORMATTER)

/**
 * Trash: soft-deleted captures waiting for an explicit decision —
 * restore to the active list, delete forever, empty the whole trash,
 * or age out via the 30-day retention sweep on load (ADR-0075;
 * tombstone stubs remain for sync convergence, by design). Opened from
 * Settings > Storage as a full-screen swap; system Back returns to
 * Settings via the scaffold's BackHandler (ADR-0035). Cards mirror
 * the Library/Search anatomy (ADR-0030/0034): SemiBold title with
 * the mono stamp at its right, hug-content preview; tapping a card
 * opens the trash-tailored inspector (Restore / Delete permanently),
 * the same sheet the Library Trash pill opens.
 */
@Composable
fun TrashScreen(
    core: CoreHandle,
    onChanged: () -> Unit,
    onBack: (() -> Unit)? = null,
    now: java.time.Instant = java.time.Instant.now(),
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<CaptureFfi>>(emptyList()) }
    // All tasks, for the inspector's linked-task rows: a trashed
    // capture keeps its tasks visible HERE (desktop parity) even
    // though active lists hide them while trashed.
    var allTasks by remember { mutableStateOf<List<TaskFfi>>(emptyList()) }
    // Tapping a row opens the same trash-tailored inspector as
    // the Library Trash pill (Restore / Delete permanently).
    var selected by remember { mutableStateOf<CaptureFfi?>(null) }
    var pendingEmptyTrash by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(core, refreshTick) {
        // 30-day retention sweep first (ADR-0075): anything trashed
        // over 30 days ago is purged forever before the list loads,
        // so expired items never render. The scaffold count refreshes
        // when the sweep actually removed something. A failing vault
        // read surfaces as the error toast instead of crashing the
        // effect's coroutine (cancellation still propagates).
        try {
            val loaded = withContext(Dispatchers.IO) {
                val purged = runCatching {
                    core.purgeExpiredTrash(localTimestampNow())
                }.getOrDefault(0u)
                Triple(purged, core.listTrashedCaptures(TRASH_LIST_LIMIT), core.listTasks(500u))
            }
            items = loaded.second
            allTasks = loaded.third
            if (loaded.first > 0u) onChanged()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "could not load the trash"
        }
    }

    fun reload() {
        refreshTick++
        onChanged()
    }

    fun restoreCapture(note: CaptureFfi) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { core.restoreCapture(note.id) }
                error = null
                selected = null
                reload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "could not restore this note"
            }
        }
    }

    fun deleteCaptureForever(note: CaptureFfi) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { core.deleteCapture(note.id) }
                error = null
                selected = null
                reload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "could not delete this note forever"
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (onBack != null) {
            AdwHeaderBar(
                title = "Trash",
                onBack = onBack,
                horizontalPadding = EssenciaSpacing.md,
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(
                    start = EssenciaSpacing.md,
                    end = EssenciaSpacing.md,
                    top = EssenciaSpacing.md,
                ),
        ) {
            Text(
                "Trashed notes stay here until you restore them or delete " +
                    "them forever. Essencia deletes them permanently after 30 " +
                    "days. Deleting forever cannot be undone.",
                fontSize = EssenciaTypeSizes.small,
                color = colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            LaunchedEffect(error) {
                error?.let { AppToasts.show(it) { error = null } }
            }
            if (items.isNotEmpty()) {
                AdwButton(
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
                    mascot = PicaMascotPose.Trash,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = EssenciaSpacing.xl),
                ) {
                    items(items, key = { it.id }) { note ->
                        AdwBoxedList(modifier = Modifier.clickable { selected = note }) {
                            AdwRowContainer {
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
                                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                                    Text(
                                        preview,
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.small,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    }
                }
            }
        }
    }

    // Same trash-tailored inspector as the Library Trash pill:
    // Restore, or Delete permanently behind its confirm sheet.
    selected?.let { note ->
        dev.essencia.mobile.library.CaptureInspectorSheet(
            note = note,
            processing = false,
            processEnabled = false,
            imageFile = note.imageAsset?.let {
                java.io.File(context.filesDir, "blobs/$it")
            },
            audioFile = dev.essencia.mobile.library.resolvePlayableAudio(
                note.audioPath,
                note.audioAsset,
                java.io.File(context.filesDir, "blobs"),
            ),
            onProcess = {},
            onTrash = null,
            onRestore = { restoreCapture(note) },
            onDeleteForever = { deleteCaptureForever(note) },
            tasks = allTasks.filter { it.captureId == note.id },
            onClose = { selected = null },
        )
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
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = { pendingEmptyTrash = false },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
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
