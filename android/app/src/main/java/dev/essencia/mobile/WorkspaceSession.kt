package dev.essencia.mobile

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import dev.essencia.mobile.home.CAPTURE_PAGE_SIZE
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.home.TaskReminderScheduler
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.identity.DeviceIdentityUnrecoverableException
import dev.essencia.mobile.identity.StoredIdentity
import dev.essencia.mobile.localapi.LocalApiService
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.sync.SyncStateHolder
import dev.essencia.mobile.trash.TRASH_LIST_LIMIT
import dev.essencia.mobile.trash.localTimestampNow
import dev.essencia.mobile.widget.NextTaskWidgetRefresher
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CollectionFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.TaskFfi
import uniffi.essencia_core.generateDeviceIdentity
import uniffi.essencia_core.generateVaultKey
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.generateEndpointSecret
import uniffi.essencia_mobile.newTransportHandle

/** Bounded wait for a running Local API server to finish its teardown
 *  before [WorkspaceSession.adoptVault] wipes the db file underneath
 *  it. */
private const val LOCAL_API_STOP_WAIT_MS = 5_000L

/** Everything the first-launch open produced, kept as UI state. */
private data class OpenWorkspace(
    val core: CoreHandle,
    val deviceId: String,
    val transport: TransportHandle,
    val secretKeyBase64: String,
    val vaultKeyBase64: String,
    val endpointSecretBase64: String,
)

/**
 * One live workspace session for the scaffold: owns the core handle,
 * first-run open, vault adoption, collections, task mutations, and the
 * single derived-state refresh path (trash count + homescreen widget
 * + due-task reminders). UI state lives in Compose state so screens
 * observe the same session without re-hoisting it in the scaffold.
 */
@Stable
internal class WorkspaceSession(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    var handle by mutableStateOf<CoreHandle?>(null)
        private set
    var transport by mutableStateOf<TransportHandle?>(null)
        private set
    var deviceId by mutableStateOf<String?>(null)
        private set
    var secretKeyBase64 by mutableStateOf<String?>(null)
        private set
    var vaultKeyBase64 by mutableStateOf<String?>(null)
        private set
    var endpointSecretBase64 by mutableStateOf<String?>(null)
        private set
    var notes by mutableStateOf<List<CaptureFfi>>(emptyList())
    var collections by mutableStateOf<List<CollectionFfi>>(emptyList())
        private set
    var smartCollectionMembers by mutableStateOf<Map<String, Set<String>>>(emptyMap())
        private set
    // Live member counts per collection (whole workspace, core
    // collectionMemberCounts) — Collections list rows, never loaded
    // pages (2026-12-21 parity review).
    var collectionCounts by mutableStateOf<Map<String, Int>>(emptyMap())
        private set
    var tasks by mutableStateOf<List<TaskFfi>>(emptyList())
        private set
    var trashedCaptureIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var trashCount by mutableStateOf(0)
        private set
    var startupError by mutableStateOf<String?>(null)

    /** True when the stored identity exists but will not decrypt
     *  ([DeviceIdentityUnrecoverableException]): the vault key is gone or
     *  no longer matches its ciphertext. The scaffold shows the blocking
     *  recovery panel instead of an empty workspace — Essencia never
     *  mints a replacement key over captures sealed under the old one. */
    var identityBlocked by mutableStateOf(false)
        private set

    /** First-run workspace open: identity, core, transport, initial page.
     *  Also the recovery retry: a successful open clears a previous
     *  [identityBlocked] so the panel cannot stick over a live vault. */
    suspend fun openWorkspace() {
        identityBlocked = false
        try {
            val result = withContext(Dispatchers.IO) {
                val store = DeviceIdentityStore(context)
                val loaded = store.load() ?: run {
                    val generated = generateDeviceIdentity()
                    val fresh = StoredIdentity(
                        deviceId = generated.deviceId,
                        secretKeyBase64 = generated.secretKeyBase64,
                        vaultKeyBase64 = generateVaultKey(),
                    )
                    store.save(fresh)
                    fresh
                }
                // Pre-slice-6 installs have no endpoint secret yet:
                // mint and persist one without touching the vault.
                val identity = if (loaded.endpointSecretBase64.isEmpty()) {
                    loaded.copy(endpointSecretBase64 = generateEndpointSecret())
                        .also { store.save(it) }
                } else {
                    loaded
                }
                val dbPath = File(context.filesDir, "essencia.db").absolutePath
                val opened = CoreHandle.open(dbPath, identity.deviceId, identity.vaultKeyBase64)
                val transportHandle = newTransportHandle(opened, identity.endpointSecretBase64)
                SyncStateHolder.core = opened
                SyncStateHolder.transport = transportHandle
                // Voice backfill (idempotent): recordings saved
                // before audio_asset hashing hash into blobs/ now,
                // so they can sync as blobs from this session on.
                runCatching {
                    opened.backfillAudioBlobs(
                        File(context.filesDir, "blobs").absolutePath,
                    )
                }
                OpenWorkspace(
                    core = opened,
                    deviceId = identity.deviceId,
                    transport = transportHandle,
                    secretKeyBase64 = identity.secretKeyBase64,
                    vaultKeyBase64 = identity.vaultKeyBase64,
                    endpointSecretBase64 = identity.endpointSecretBase64,
                )
            }
            handle = result.core
            deviceId = result.deviceId
            transport = result.transport
            secretKeyBase64 = result.secretKeyBase64
            vaultKeyBase64 = result.vaultKeyBase64
            endpointSecretBase64 = result.endpointSecretBase64
            notes = withContext(Dispatchers.IO) {
                result.core.listCaptures(CAPTURE_PAGE_SIZE.toUInt())
            }
            // 30-day trash retention sweep at workspace open (ADR-0075),
            // before the count is read. Best-effort: a failed sweep
            // surfaces on the next Trash open instead of blocking launch.
            withContext(Dispatchers.IO) {
                runCatching {
                    result.core.purgeExpiredTrash(localTimestampNow())
                }
            }
            refreshDerived()
        } catch (e: CancellationException) {
            throw e
        } catch (e: DeviceIdentityUnrecoverableException) {
            // Fail closed (2026-12-22 security): the encrypted files stay
            // untouched and the scaffold shows the recovery panel. A
            // fresh identity here would orphan every capture. The panel
            // owns the copy, so no startupError toast stacks on it.
            identityBlocked = true
        } catch (e: Exception) {
            startupError = e.message ?: "core failed to open"
        }
    }

    /** Shared vault-adoption reopen (ADR-0090). */
    fun adoptVault(newVault: String, wipe: Boolean, processor: CaptureProcessor) {
        val currentHandle = handle ?: return
        scope.launch {
            try {
                val reopened = withContext(Dispatchers.IO) {
                    val store = DeviceIdentityStore(context)
                    val current = store.load()
                        ?: error("identity missing")
                    store.save(current.copy(vaultKeyBase64 = newVault))
                    SyncStateHolder.transport?.shutdown()
                    val dbPath = File(
                        context.filesDir,
                        "essencia.db",
                    ).absolutePath
                    if (wipe) {
                        // A running Local API server holds this workspace
                        // open (the shared holder core or a cold-opened
                        // owned handle) — stop it BEFORE the db file is
                        // deleted underneath it, and wait (bounded) for
                        // the teardown to settle so nothing rebinds to the
                        // dying workspace afterwards.
                        val apiStatus = LocalApiStateHolder.status.value
                        if (apiStatus.running || apiStatus.starting) {
                            ContextCompat.startForegroundService(
                                context,
                                Intent(context, LocalApiService::class.java)
                                    .setAction(LocalApiService.ACTION_STOP),
                            )
                        }
                        withTimeoutOrNull(LOCAL_API_STOP_WAIT_MS) {
                            LocalApiStateHolder.status.first {
                                !it.running && !it.starting
                            }
                        }
                        currentHandle.close()
                        listOf(dbPath, "$dbPath-wal", "$dbPath-shm").forEach { path ->
                            File(path).delete()
                        }
                    }
                    val newCore = CoreHandle.open(
                        dbPath,
                        current.deviceId,
                        newVault,
                    )
                    val newTransport = newTransportHandle(
                        newCore,
                        current.endpointSecretBase64,
                    )
                    SyncStateHolder.core = newCore
                    SyncStateHolder.transport = newTransport
                    runCatching {
                        newCore.backfillAudioBlobs(
                            File(context.filesDir, "blobs").absolutePath,
                        )
                    }
                    if (!wipe) currentHandle.close()
                    newCore to newTransport
                }
                handle = reopened.first
                transport = reopened.second
                vaultKeyBase64 = newVault
                processor.refreshNotes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                startupError = e.message ?: "vault adoption failed"
            }
        }
    }

    /**
     * Persist a vault key adopted in place (same live handle) and await the
     * on-disk write. Callers that must roll back a failed rotation (ADR-0110
     * Step 2b) use this: the in-memory key moves only after the identity store
     * accepts the new one, and every failure propagates. Blocking identity I/O
     * stays off the main thread.
     */
    suspend fun persistVaultKeySync(newVault: String) {
        withContext(Dispatchers.IO) {
            val store = DeviceIdentityStore(context)
            // A missing identity is unrecoverable for this write: never save a
            // fresh identity over it, and never leave the caller guessing —
            // the typed failure reaches both the awaiting flows and the
            // fire-and-forget wrapper below.
            val current = store.load()
                ?: throw DeviceIdentityUnrecoverableException("identity missing")
            store.save(current.copy(vaultKeyBase64 = newVault))
        }
        // Only after the identity store accepts the key, so a failed write
        // leaves the session on the old vault (caller rolls back).
        vaultKeyBase64 = newVault
    }

    /** Fire-and-forget variant for callers with nothing to roll back. */
    fun persistVaultKey(newVault: String) {
        scope.launch {
            try {
                persistVaultKeySync(newVault)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeviceIdentityUnrecoverableException) {
                // The session already holds the new vault key in memory;
                // only the on-disk copy is missing. Never overwrite the
                // unreadable identity with a fresh one.
                startupError = e.message
            }
        }
    }

    suspend fun loadCollections() {
        val current = handle ?: return
        collections = withContext(Dispatchers.IO) {
            current.listCollections(200u)
        }
        smartCollectionMembers = withContext(Dispatchers.IO) {
            current.smartCollectionMembers()
        }.associate { it.collectionId to it.captureIds.toSet() }
        loadCollectionCounts()
    }

    /** Live member counts only — for membership changes that leave
     *  the collection list itself untouched (inspector toggles,
     *  trash/restore), so rows stay honest without a full reload. */
    suspend fun loadCollectionCounts() {
        val current = handle ?: return
        collectionCounts = withContext(Dispatchers.IO) {
            current.collectionMemberCounts()
        }.associate { it.collectionId to it.count.toInt() }
    }

    fun createCollection(name: String, processor: CaptureProcessor) {
        val current = handle ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    current.saveCollection(
                        CollectionFfi(
                            id = "",
                            sourceId = "local",
                            name = name,
                            kind = "manual",
                            rule = null,
                            hlc = "",
                            originDevice = "",
                            deleted = false,
                        ),
                    )
                }
                loadCollections()
                AutoSync.schedule(context)
                processor.notice = "Collection created."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not create collection"
            }
        }
    }

    fun renameCollection(
        collection: CollectionFfi,
        name: String,
        processor: CaptureProcessor,
    ) {
        val current = handle ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    current.renameCollection(collection.id, name)
                }
                loadCollections()
                AutoSync.schedule(context)
                processor.notice = "Collection renamed."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not rename collection"
            }
        }
    }

    fun deleteCollection(collection: CollectionFfi, processor: CaptureProcessor) {
        val current = handle ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    current.deleteCollection(collection.id)
                }
                loadCollections()
                processor.refreshNotes()
                AutoSync.schedule(context)
                processor.notice = "Collection deleted."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not delete collection"
            }
        }
    }

    /** Reload For You tasks plus the trashed-capture hide set. */
    suspend fun loadTasks() {
        val current = handle ?: return
        val loaded = withContext(Dispatchers.IO) {
            val loadedTasks = current.listTasks(100u)
            val hidden = current.listTrashedCaptures(TRASH_LIST_LIMIT).map { it.id }.toSet()
            loadedTasks to hidden
        }
        tasks = loaded.first
        trashedCaptureIds = loaded.second
        refreshDerived()
    }

    /**
     * Single derived-state refresh path: trash count (TRASH_LIST_LIMIT),
     * homescreen next-task widget, and due-task reminders always move
     * together so no call site updates one and forgets another.
     */
    suspend fun refreshDerived() {
        val current = handle ?: return
        trashCount = withContext(Dispatchers.IO) {
            current.listTrashedCaptures(TRASH_LIST_LIMIT).size
        }
        NextTaskWidgetRefresher.refresh(context)
        TaskReminderScheduler.rescheduleAsync(context)
    }

    /** Complete an open task / reopen a completed one, shared by For You
     *  and the capture inspector. [beatDelayMs] plays the row's visual
     *  check-off beat first (2026-12-24 audit): the delay runs in this
     *  scaffold-owned scope, so the toggle still lands when the row
     *  leaves composition mid-beat (tab switch, scroll-off, reorder,
     *  close) — a row-scoped delay used to drop it silently. */
    fun toggleTask(
        task: TaskFfi,
        processor: CaptureProcessor,
        onUpdated: suspend (TaskFfi) -> Unit = {},
        beatDelayMs: Long = 0L,
    ) {
        val current = handle ?: return
        scope.launch {
            try {
                if (beatDelayMs > 0) delay(beatDelayMs)
                val updated = withContext(Dispatchers.IO) {
                    current.setTaskStatus(
                        task.id,
                        if (task.status == "completed") "upcoming" else "completed",
                    )
                }
                tasks = tasks.map { if (it.id == updated.id) updated else it }
                onUpdated(updated)
                AutoSync.schedule(context)
                refreshDerived()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not update task"
            }
        }
    }

    fun deleteTask(
        task: TaskFfi,
        processor: CaptureProcessor,
        onDeleted: suspend () -> Unit = {},
    ) {
        val current = handle ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    current.deleteTask(task.id)
                }
                tasks = tasks.filter { it.id != task.id }
                onDeleted()
                processor.refreshNotes()
                AutoSync.schedule(context)
                refreshDerived()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not delete task"
            }
        }
    }

    /** Persist an already-built task record edit (manual due-date/time,
     *  inspector parity): core `saveTask` stamps + sync-logs it, then the
     *  task list, derived state (widget + reminders), and a debounced
     *  silent auto-sync all refresh together. [onUpdated] reloads the
     *  inspector parity context so the sheet reflects the new due. */
    fun saveTask(
        updated: TaskFfi,
        processor: CaptureProcessor,
        onUpdated: suspend (TaskFfi) -> Unit = {},
    ) {
        val current = handle ?: return
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    current.saveTask(updated)
                }
                tasks = tasks.map { if (it.id == saved.id) saved else it }
                onUpdated(saved)
                AutoSync.schedule(context)
                refreshDerived()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not update task"
            }
        }
    }
}
