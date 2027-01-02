package dev.essencia.mobile

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.localapi.LocalApiStateHolder
import dev.essencia.mobile.sync.AutoSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.InspectorContextFfi
import uniffi.essencia_mobile.LocalApiMutationKindFfi

/**
 * Scaffold data plumbing extracted from ScaffoldScreen (Pass 3,
 * behavior-preserving): the Local API mutation reload fan-out
 * (ADR-0106), the AutoSync inbound refresh listener, and the
 * inspector note/context resolution plus edit handlers. The scaffold
 * keeps only the composition hooks (LaunchedEffect / DisposableEffect)
 * and the UI; every handler body lives here.
 */
internal class InspectorState(
    private val scope: CoroutineScope,
    private val context: Context,
    private val session: WorkspaceSession,
    private val processor: CaptureProcessor,
) {
    /** Inspector note resolved from loaded pages or a by-id fetch. */
    var fetchedNote by mutableStateOf<CaptureFfi?>(null)

    /** Inspector parity context (ADR-0086): linked tasks and derived
     *  smart-collection state, resolved over the whole workspace. */
    var inspectorContext by mutableStateOf<InspectorContextFfi?>(null)

    /** Monotonic counter bumped when an inbound AutoSync batch applies
     *  peer writes, so open Tape/Settings views refresh speaker chips
     *  and Voice ID profiles live without closing. */
    var inboundSyncTick by mutableIntStateOf(0)
        private set

    /**
     * Local API mutations (ADR-0106): the foreground service debounces
     * the Rust observer events into one batch per ~250ms window and
     * records one notification per distinct family. Reload exactly
     * what each family can change — Capture -> notes + tasks +
     * collections, Task -> tasks, Collection -> collections + notes
     * (smart memberships).
     */
    suspend fun collectMutations() {
        LocalApiStateHolder.mutations.collect { kind ->
            try {
                when (kind) {
                    LocalApiMutationKindFfi.CAPTURE -> {
                        processor.refreshNotes()
                        session.loadTasks()
                        session.loadCollections()
                        // Keep the Library Trash pill count fresh on
                        // MCP trashes (2026-12-23 sweep): no tab-swipe
                        // reload exists any more.
                        processor.refreshTrashedNotes()
                    }
                    LocalApiMutationKindFfi.TASK -> session.loadTasks()
                    LocalApiMutationKindFfi.COLLECTION -> {
                        session.loadCollections()
                        processor.refreshNotes()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error =
                    e.message ?: "could not refresh after local API write"
            }
        }
    }

    /**
     * Inbound auto-sync refresh: when a silent AutoSync session
     * applies Desktop writes (applied/blobs > 0, dispatched on the
     * main thread by AutoSync), reload captures, tasks, collections
     * and the trash count so the UI updates without a manual restart.
     * `handleProvider` reads the latest handle (the scaffold wires it
     * through rememberUpdatedState); unregistration is explicit.
     */
    fun registerInboundListener(handleProvider: () -> CoreHandle?) {
        AutoSync.setInboundUpdateListener {
            val handle = handleProvider() ?: return@setInboundUpdateListener
            scope.launch {
                try {
                    processor.refreshNotes()
                    session.loadCollections()
                    session.loadTasks()
                    // Foreground sync trashes move the Library Trash
                    // pill count (2026-12-23 sweep).
                    processor.refreshTrashedNotes()
                    val openId = fetchedNote?.id
                    if (openId != null && session.notes.none { it.id == openId }) {
                        val refreshed = withContext(Dispatchers.IO) {
                            handle.getCapture(openId)
                        }
                        if (fetchedNote?.id == openId) {
                            fetchedNote = refreshed
                        }
                    }
                    inboundSyncTick++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    processor.error =
                        e.message ?: "could not refresh after sync"
                }
            }
        }
    }

    fun unregisterInboundListener() {
        AutoSync.setInboundUpdateListener(null)
    }

    /**
     * Inspector resolution (ADR-0076): loaded pages first, then
     * a by-id fetch — For You task sources and FTS search
     * results can name captures beyond the loaded pages.
     */
    suspend fun resolveNote(
        inspectorId: String?,
        notes: List<CaptureFfi>,
        handle: CoreHandle?,
    ) {
        val id = inspectorId ?: run {
            fetchedNote = null
            return
        }
        val loaded = notes.firstOrNull { it.id == id }
        if (loaded != null) {
            fetchedNote = loaded
        } else if (fetchedNote?.id != id) {
            val current = handle ?: return
            fetchedNote = withContext(Dispatchers.IO) {
                current.getCapture(id)
            }
        }
    }

    /** Inspector parity context (ADR-0086) load; a failure clears the
     *  context and surfaces the error banner. */
    suspend fun loadInspectorContext(inspectorId: String?, handle: CoreHandle?) {
        val id = inspectorId
        val current = handle
        if (id == null || current == null) {
            inspectorContext = null
            return
        }
        try {
            inspectorContext = withContext(Dispatchers.IO) {
                current.inspectorContext(id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            inspectorContext = null
            processor.error = e.message ?: "could not load capture details"
        }
    }

    /** Reload the parity context after a task mutation (the scaffold's
     *  toggleTask/deleteTask callbacks). */
    suspend fun reloadInspectorContext(captureId: String) {
        val current = session.handle
        if (current != null) {
            inspectorContext = withContext(Dispatchers.IO) {
                current.inspectorContext(captureId)
            }
        }
    }

    /** Re-fetch the open inspector note and its parity context after a
     *  manual Process or Reprocess run finishes. No-op if another capture
     *  (or none) is open. */
    suspend fun refreshOpenInspector(captureId: String) {
        if (fetchedNote?.id != captureId) return
        val current = session.handle ?: return
        try {
            val refreshed = withContext(Dispatchers.IO) {
                current.getCapture(captureId)
            }
            if (fetchedNote?.id != captureId) return
            fetchedNote = refreshed
            reloadInspectorContext(captureId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            processor.error = e.message ?: "could not refresh capture details"
        }
    }

    /** Live transcript update from Tape speaker actions (rename, remember,
     *  merge) so reopening or searching reflects the rewritten transcript. */
    fun onTranscriptUpdated(captureId: String, transcript: String) {
        fetchedNote = fetchedNote
            ?.takeIf { it.id == captureId }
            ?.copy(transcript = transcript)
            ?: fetchedNote
        scope.launch {
            processor.refreshNotes()
        }
    }

    /** Inspector edit save: write title/body, refresh the library and
     *  the parity context, and debounce a silent LAN auto-sync. */
    fun saveEdit(note: CaptureFfi, title: String, body: String, handle: CoreHandle?) {
        val current = handle
        if (current != null) {
            scope.launch {
                try {
                    val updated = withContext(Dispatchers.IO) {
                        current.setCaptureText(
                            note.id,
                            title,
                            body,
                        )
                    }
                    fetchedNote = updated
                    processor.refreshNotes()
                    AutoSync.schedule(context)
                    inspectorContext = withContext(Dispatchers.IO) {
                        current.inspectorContext(note.id)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    processor.error = e.message ?: "could not save capture"
                }
            }
        }
    }
}