package dev.essencia.mobile.home

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.essencia.mobile.capture.ClipboardKind
import dev.essencia.mobile.capture.ClipboardReader
import dev.essencia.mobile.capture.ClipboardSuggestion
import dev.essencia.mobile.capture.clipboardSuggestionKey
import dev.essencia.mobile.capture.saveSharedTextCapture
import dev.essencia.mobile.capture.withHandledKey
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.openableDisplayName
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle

/** Display name for a shared image URI, or a generic title. Shared
 *  with the share-sheet image intake in [CaptureProcessor]. */
internal fun sharedImageTitle(context: Context, uri: Uri): String =
    openableDisplayName(context, uri)?.takeIf { it.isNotBlank() } ?: "Shared image"

/**
 * Clipboard suggestion state machine (ADR-0089), extracted from
 * [CaptureProcessor] (Pass 3, behavior-preserving): the foreground-
 * resume probe, Capture/Dismiss with persistent handled-key memory,
 * and the intake save (text through the same path as share-sheet
 * text, an image streamed into the blob store). The scaffold-facing
 * API on [CaptureProcessor] delegates here unchanged.
 */
internal class ClipboardCaptureController(
    private val scope: CoroutineScope,
    private val context: Context,
    private val getHandle: () -> CoreHandle?,
    private val onSaved: suspend (savedId: String) -> Unit,
    private val onFailed: (message: String) -> Unit,
) {
    // Clipboard suggestion (ADR-0089): the current probe result
    // awaiting Capture/Dismiss. Dismissed or captured content is
    // remembered by hashed key — persisted across restarts
    // (recent 100, digests only) so the same clipboard content is
    // never re-suggested; a different clip replaces the suggestion.
    var suggestion by mutableStateOf<ClipboardSuggestion?>(null)
        private set
    private var handledKeys: MutableList<String>? = null
    private var probeSeq = 0

    private fun handledClipboardKeys(): MutableList<String> {
        val existing = handledKeys
        if (existing != null) return existing
        val loaded = CaptureAccessibles.clipboardHandledKeys(context).toMutableList()
        handledKeys = loaded
        return loaded
    }

    private fun rememberHandledClipboard(key: String) {
        val updated = withHandledKey(
            handledClipboardKeys(),
            key,
        )
        handledKeys = updated.toMutableList()
        CaptureAccessibles.setClipboardHandledKeys(context, updated)
    }

    /**
     * Probe the clipboard for a capture suggestion (ADR-0089).
     * Runs on foreground resume (the only moment Android allows
     * the read): a text or image clip becomes a banner suggestion
     * unless it was already dismissed/captured this session.
     * An empty/unreadable clipboard leaves any showing suggestion
     * alone; stale probe results are dropped by sequence.
     */
    fun probeClipboard() {
        if (!CaptureAccessibles.clipboardSuggestEnabled(context)) {
            suggestion = null
            return
        }
        val seq = ++probeSeq
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                ClipboardReader.probe(context)
            } ?: return@launch
            if (seq != probeSeq) return@launch
            val key = clipboardSuggestionKey(found)
            if (key in handledClipboardKeys()) {
                suggestion = null
                return@launch
            }
            val current = suggestion
            if (current != null && clipboardSuggestionKey(current) == key) {
                return@launch
            }
            suggestion = found
        }
    }

    /** Dismiss the suggestion; this content is remembered
     *  (persistently) and not offered again. */
    fun dismissClipboardSuggestion() {
        val current = suggestion ?: return
        rememberHandledClipboard(clipboardSuggestionKey(current))
        suggestion = null
    }

    /** Clear a showing suggestion without marking it handled
     *  (suggestions turned off in Settings, ADR-0089). */
    fun clearClipboardSuggestion() {
        suggestion = null
    }

    /**
     * Capture the showing suggestion: text goes through the same
     * shared intake as share-sheet text (a standalone http(s) URL
     * saves as kind='web' with links[]; other text saves as a note
     * with the title derived from the first line; body is the *full*
     * clipboard text re-read at tap time, falling back to the
     * probe-capped preview), an image streams into the blob store
     * like a shared image. Saving marks the content handled; a
     * failed save restores the suggestion so nothing is silently
     * lost.
     */
    fun captureClipboardSuggestion() {
        val captured = suggestion ?: return
        val current = getHandle() ?: return
        suggestion = null
        val key = clipboardSuggestionKey(captured)
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    when (captured.kind) {
                        ClipboardKind.TEXT -> {
                            val full = ClipboardReader.readFullText(context)
                                ?: captured.text.orEmpty()
                            saveSharedTextCapture(
                                current,
                                full,
                                noteTitleFallback = "Clipboard note",
                            )
                        }
                        ClipboardKind.IMAGE -> {
                            val uri = Uri.parse(captured.imageUriString)
                            val file = File(
                                context.cacheDir,
                                "clipboard-${System.currentTimeMillis()}.img",
                            )
                            try {
                                val input = context.contentResolver.openInputStream(uri)
                                    ?: throw IllegalStateException("could not read clipboard image")
                                input.use { stream ->
                                    file.outputStream().use { stream.copyTo(it) }
                                }
                                current.saveImageCapture(
                                    file.absolutePath,
                                    sharedImageTitle(context, uri),
                                    File(context.filesDir, "blobs").absolutePath,
                                )
                            } finally {
                                runCatching { file.delete() }
                            }
                        }
                    }
                }
                rememberHandledClipboard(key)
                onSaved(saved.id)
                // Silent success (ADR-0067 pattern, requested
                // 2026-12-13): no notice banner — the suggestion
                // disappearing is the confirmation. Errors above
                // still surface.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                suggestion = captured
                onFailed(e.message ?: "failed to save clipboard capture")
            }
        }
    }
}