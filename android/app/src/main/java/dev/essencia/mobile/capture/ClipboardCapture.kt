package dev.essencia.mobile.capture

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle

/**
 * Clipboard capture probe (ADR-0089), the mobile form of the
 * desktop's focus auto-probe: when Essencia is opened/focused, the
 * primary clip is read and offered as a dismissible suggestion.
 * Android 10+ restricts clipboard reads to the foreground app (or
 * the default IME), so the probe only ever runs while Essencia is
 * on screen — there is no background clipboard monitoring.
 *
 * Pure helpers below are Android-free and JVM-unit-testable.
 */

/** Probe cap (chars) mirroring desktop `CLIPBOARD_PROBE_CHAR_CAP`:
 *  a huge clipboard never flows whole into UI state. The *capture*
 *  re-reads the full text at tap time (see CaptureProcessor). */
const val CLIPBOARD_PROBE_CHAR_CAP = 4096

/** Banner preview cap (chars), mirroring desktop's display budget. */
const val CLIPBOARD_PREVIEW_DISPLAY_CHARS = 240

/** Trims and char-caps clipboard text for the probe; null for
 *  empty/whitespace-only. Char-based (code points), so multibyte
 *  text is never split mid-character. */
fun normalizeClipboardText(text: String): String? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.codePointCount(0, trimmed.length) <= CLIPBOARD_PROBE_CHAR_CAP) {
        return trimmed
    }
    val end = trimmed.offsetByCodePoints(0, CLIPBOARD_PROBE_CHAR_CAP)
    return trimmed.substring(0, end)
}

/** Banner preview text: capped at the display budget with an ASCII
 *  ellipsis once exceeded (desktop parity). */
fun clipboardPreviewDisplay(text: String): String {
    if (text.codePointCount(0, text.length) <= CLIPBOARD_PREVIEW_DISPLAY_CHARS) {
        return text
    }
    val end = text.offsetByCodePoints(0, CLIPBOARD_PREVIEW_DISPLAY_CHARS)
    return text.substring(0, end) + "..."
}

/** What the probe found on the clipboard: text (probe-capped) or an
 *  image content URI. */
enum class ClipboardKind { TEXT, IMAGE }

data class ClipboardSuggestion(
    val kind: ClipboardKind,
    /** Probe-capped text; non-null iff [kind] is TEXT. */
    val text: String? = null,
    /** Image content URI string; non-null iff [kind] is IMAGE. */
    val imageUriString: String? = null,
)

/** How many handled-clipboard keys persist across restarts
 *  (ADR-0089 amendment): enough that re-copying an already
 *  captured/dismissed snippet is not re-suggested, bounded so
 *  the pref stays tiny. */
const val CLIPBOARD_HANDLED_CAP = 100

/**
 * Dedup key for a suggestion: SHA-256 hex of kind + content.
 * Persisted across launches (see CaptureAccessibles) so captured
 * or dismissed content is never re-suggested — the hash means
 * clipboard plaintext is never written to storage. Desktop
 * dedups in memory only; persistence is the requested mobile
 * strengthening (2026-12-13).
 */
fun clipboardSuggestionKey(suggestion: ClipboardSuggestion): String {
    val raw = when (suggestion.kind) {
        ClipboardKind.TEXT -> "text:${suggestion.text.orEmpty()}"
        ClipboardKind.IMAGE -> "image:${suggestion.imageUriString.orEmpty()}"
    }
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/** Newest-first handled-key list with [key] moved to the front
 *  and the [CLIPBOARD_HANDLED_CAP] bound applied. Pure. */
fun withHandledKey(existing: List<String>, key: String): List<String> =
    (listOf(key) + existing.filter { it != key }).take(CLIPBOARD_HANDLED_CAP)

/**
 * ClipDescription.EXTRA_IS_SENSITIVE (API 33) as a literal so both the
 * reader check and the sensitive writer below are safe to run on every
 * API level without a version gate. Android 13+ hides flagged clips
 * from clipboard previews and other apps; older levels ignore the extra.
 */
internal const val CLIP_EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

/**
 * Android clipboard reads. Every entry point stays quiet (null) on
 * failure — an unavailable/empty clipboard is not an error state.
 * Clips flagged sensitive (password managers, API 33+) are never
 * read at all: no suggestion, no preview, no capture.
 */
object ClipboardReader {

    fun probe(context: Context): ClipboardSuggestion? {
        val clip = primaryClip(context) ?: return null
        if (isSensitive(clip.description)) return null
        val description = clip.description
        // Text only when the clip advertises a text type — coerceToText
        // on an image clip can otherwise hand back the URI string.
        val textMime = description != null &&
            (description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML))
        if (textMime) {
            val text = coerceText(context, clip)?.let { normalizeClipboardText(it) }
            if (text != null) {
                return ClipboardSuggestion(ClipboardKind.TEXT, text = text)
            }
        }
        // getItemAt throws on an item-less clip (empty clipboard
        // edge): the probe runs uncaught on every foreground
        // resume, so guard it like the other clip reads.
        val uri = try {
            clip.getItemAt(0)?.uri
        } catch (e: Exception) {
            null
        } ?: return null
        val mime = try {
            description?.getMimeType(0)
                ?: context.contentResolver.getType(uri)
        } catch (e: Exception) {
            null
        }
        return if (mime?.startsWith("image/") == true) {
            ClipboardSuggestion(ClipboardKind.IMAGE, imageUriString = uri.toString())
        } else {
            null
        }
    }

    /** Full (uncapped) trimmed clipboard text for the capture body,
     *  re-read at tap time while Essencia still holds focus. */
    fun readFullText(context: Context): String? {
        val clip = primaryClip(context) ?: return null
        if (isSensitive(clip.description)) return null
        return coerceText(context, clip)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun primaryClip(context: Context) = try {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager
        manager?.primaryClip
    } catch (e: Exception) {
        null
    }

    private fun coerceText(context: Context, clip: android.content.ClipData): String? =
        try {
            // coerceToText lives on the item, not the ClipData.
            clip.getItemAt(0)?.coerceToText(context)?.toString()
        } catch (e: Exception) {
            null
        }

    private fun isSensitive(description: ClipDescription?): Boolean = try {
        description?.extras?.getBoolean(CLIP_EXTRA_IS_SENSITIVE, false) == true
    } catch (e: Exception) {
        false
    }
}

/**
 * Android clipboard writes for secrets: the Local API bearer token and
 * the ESSA2 pairing code (which carries the vault key). The clip is
 * flagged [CLIP_EXTRA_IS_SENSITIVE] so Android 13+ keeps it out of
 * clipboard previews and other apps' history. The write is honest about
 * failure: a null clipboard service returns false and the caller keeps
 * its own "not copied" state.
 */
object ClipboardWriter {

    /** Writes [text] as a sensitive plain-text clip. False on failure. */
    fun writeSensitiveText(context: Context, text: String): Boolean {
        val manager = try {
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        } catch (e: Exception) {
            null
        } ?: return false
        return try {
            val clip = ClipData.newPlainText("Essencia", text)
            val extras = PersistableBundle()
            extras.putBoolean(CLIP_EXTRA_IS_SENSITIVE, true)
            clip.description.extras = extras
            manager.setPrimaryClip(clip)
            true
        } catch (e: Exception) {
            false
        }
    }
}
