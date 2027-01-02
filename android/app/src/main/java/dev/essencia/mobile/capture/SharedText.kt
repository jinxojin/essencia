package dev.essencia.mobile.capture

import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CaptureLinkFfi
import uniffi.essencia_core.CoreHandle

/**
 * Pure helpers for text arriving via the share sheet, clipboard
 * suggestion, and composer text send (M1 capture entry points).
 * Kept Android-free (the uniffi bindings are plain JVM too) so the
 * rules are JVM-unit-testable.
 */

/** Note title derived from shared text: first non-blank line, capped
 *  at 60 chars like the in-app compose fast-path. [fallback] names
 *  the intake path when the text has no usable line (share sheet:
 *  "Shared note"; clipboard: "Clipboard note", ADR-0089). */
fun sharedTextTitle(text: String, fallback: String = "Shared note"): String {
    val firstLine = text.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?: return fallback
    return capCodePoints(firstLine, 60)
}

/** Code-point-safe cap: never splits a surrogate pair the way
 *  [String.take] can at the boundary. */
fun capCodePoints(text: String, maxCodePoints: Int): String {
    if (text.codePointCount(0, text.length) <= maxCodePoints) return text
    return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
}

/** Backstop cap for text arriving from another app (share sheet).
 *  Generous — a long article share fits — but a hostile or buggy
 *  sender cannot hand the vault an unbounded note. Composer-typed
 *  text never passes through here and is never truncated. */
const val MAX_SHARED_TEXT_CODE_POINTS: Int = 100_000

/** Share-sheet text intake bound (see [MAX_SHARED_TEXT_CODE_POINTS]). */
fun capSharedText(text: String): String = capCodePoints(text, MAX_SHARED_TEXT_CODE_POINTS)

/** Backstop cap for one SEND_MULTIPLE image batch. */
const val MAX_SHARED_IMAGE_BATCH: Int = 20

/** Dedupe (first occurrence wins) and cap a shared batch. */
fun <T> capSharedBatch(items: List<T>, max: Int = MAX_SHARED_IMAGE_BATCH): List<T> =
    items.distinct().take(max)

/** Body stored for a share capture: trimmed shared text, verbatim otherwise. */
fun sharedTextBody(text: String): String = text.trim()

/** A standalone web link detected in intake text: the URL verbatim
 *  plus its host for the links[] `domain` field (links are a USER
 *  group, ADR-0005). Offline-first (PRINCIPLES §2): no network
 *  title fetch — the link title stays empty, desktop's AI
 *  extraction fills it on the desktop side. */
data class SharedWebLink(val url: String, val domain: String)

/** Max standalone-URL length accepted as a web capture. */
const val MAX_SHARED_LINK_URL_CHARS: Int = 2048

/**
 * Conservative standalone-URL detection for text intake: the first
 * non-blank line must be exactly an http(s) URL — no trailing text
 * on that line — so prose with an incidental URL fragment stays a
 * note. Non-web schemes (javascript:, file:, ftp:, mailto:), URL
 * fragments without a host, and bare text are rejected. Lines after
 * the URL line are kept as note body text.
 */
fun sharedTextWebLink(text: String): SharedWebLink? {
    val line = text.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?: return null
    if (line.any { it.isWhitespace() }) return null
    // Same URL bound as the Local API link intake: an over-long
    // "URL" line stays a note instead of a web capture.
    if (line.length > MAX_SHARED_LINK_URL_CHARS) return null
    val lower = line.lowercase()
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
    val afterScheme = line.substring(line.indexOf("://") + 3)
    val authority = afterScheme.takeWhile { it != '/' && it != '?' && it != '#' }
    val host = authority.substringAfterLast('@').substringBefore(':')
    if (host.isEmpty()) return null
    return SharedWebLink(url = line, domain = host)
}

/** Title for a web capture: the link's domain — honest offline
 *  derivation (no page-title fetch); AI enrichment can refine it. */
fun sharedTextWebTitle(link: SharedWebLink): String = link.domain

/**
 * Shared text intake for the three text entry paths (share-sheet
 * ACTION_SEND, clipboard suggestion, composer text send): a
 * standalone http(s) URL saves as a kind='web' capture carrying
 * links[]; anything else saves as a note exactly as before. Saves go
 * through CoreHandle only — it mints the id, stamps, and sync-logs
 * (never raw SQLite).
 */
fun saveSharedTextCapture(
    handle: CoreHandle,
    text: String,
    noteTitleFallback: String = "Shared note",
): CaptureFfi {
    val link = sharedTextWebLink(text)
        ?: return handle.saveNote(
            title = sharedTextTitle(text, fallback = noteTitleFallback),
            body = sharedTextBody(text),
            createdAt = null,
        )
    return handle.saveCapture(
        CaptureFfi(
            id = "",
            sourceId = "local",
            kind = "web",
            title = sharedTextWebTitle(link),
            summary = "",
            body = sharedTextBody(text),
            createdAt = null,
            audioPath = null,
            audioAsset = null,
            audioDuration = null,
            transcript = null,
            imageCaption = null,
            imageAsset = null,
            aiStatus = "idle",
            aiDiscardedImage = false,
            tags = emptyList(),
            aiHlc = "",
            aiOriginDevice = "",
            links = listOf(
                CaptureLinkFfi(url = link.url, title = "", domain = link.domain),
            ),
            collectionIds = emptyList(),
            trashedAt = null,
            hlc = "",
            originDevice = "",
            deleted = false,
        ),
    )
}