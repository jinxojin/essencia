package dev.essencia.mobile.library

import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.toArgb
import dev.essencia.mobile.theme.EssenciaColorPalette
import dev.essencia.mobile.theme.UiIcon
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.TapeSegmentFfi
import uniffi.essencia_core.TaskFfi
import java.io.File
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class ShareFormat(
    val label: String,
    val icon: UiIcon,
    val extension: String,
    val mimeType: String,
) {
    IMAGE("Image", UiIcon.ShareImage, "png", "image/png"),
    PDF("PDF", UiIcon.SharePdf, "pdf", "application/pdf"),
    MARKDOWN(
        "Markdown",
        UiIcon.ShareMarkdown,
        "md",
        // text/plain maximizes chooser reach for a .md payload.
        "text/plain",
    ),
    SRT("SRT", UiIcon.ShareMarkdown, "srt", "text/plain"),
    PLAIN_TEXT("Text", UiIcon.Copy, "txt", "text/plain"),
}

internal enum class ImageShareStyle(val label: String) {
    CARD("Card"),
    PHOTO_ONLY("Photo only"),
}

internal enum class ShareExportAction {
    EXPORT_RAW_PHOTO,
    RENDER_CARD_PNG,
}

internal fun resolveImageShareAction(
    hasImageFile: Boolean,
    style: ImageShareStyle,
): ShareExportAction =
    if (hasImageFile && style == ImageShareStyle.PHOTO_ONLY) {
        ShareExportAction.EXPORT_RAW_PHOTO
    } else {
        ShareExportAction.RENDER_CARD_PNG
    }

internal data class ExportTask(
    val title: String,
    val completed: Boolean,
    val dueLabel: String,
)

internal data class ExportLink(
    val title: String,
    val url: String,
    val domain: String,
)

internal data class ShareExportModel(
    val kindLabel: String,
    val timestampLabel: String,
    val dateOnlyLabel: String,
    val title: String,
    val summary: String,
    val bodyParagraphs: List<String>,
    val transcript: String?,
    val tags: List<String>,
    val tasks: List<ExportTask>,
    val links: List<ExportLink>,
    val imageFile: File?,
)

internal data class ExportPalette(
    val matte: Int,
    val card: Int,
    val surfaceRaised: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textMuted: Int,
    val divider: Int,
    val dividerStrong: Int,
    val accentYellow: Int,
    val accentInk: Int,
) {
    companion object {
        fun fromEssenciaPalette(p: EssenciaColorPalette): ExportPalette = ExportPalette(
            matte = p.background.toArgb(),
            card = p.surface.toArgb(),
            surfaceRaised = p.surfaceRaised.toArgb(),
            textPrimary = p.textPrimary.toArgb(),
            textSecondary = p.textSecondary.toArgb(),
            textMuted = p.textMuted.toArgb(),
            divider = p.dividerSubtle.toArgb(),
            dividerStrong = p.dividerStrong.toArgb(),
            accentYellow = p.essentialYellow.toArgb(),
            accentInk = p.essentialYellowInk.toArgb(),
        )

        /** Print-clean light editorial paper palette regardless of app theme. */
        fun editorialPaper(): ExportPalette = ExportPalette(
            matte = AndroidColor.rgb(255, 255, 255),
            card = AndroidColor.rgb(255, 255, 255),
            surfaceRaised = AndroidColor.rgb(244, 244, 244),
            textPrimary = AndroidColor.rgb(20, 20, 20),
            textSecondary = AndroidColor.rgb(102, 102, 102),
            textMuted = AndroidColor.rgb(136, 136, 136),
            divider = AndroidColor.rgb(226, 226, 226),
            dividerStrong = AndroidColor.rgb(204, 204, 204),
            accentYellow = AndroidColor.rgb(212, 166, 0),
            accentInk = AndroidColor.rgb(20, 20, 20),
        )
    }
}

internal data class TagChipPlacement(
    val label: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
)

/**
 * Tape badge gate (ADR-0111 Phase 1, share parity): a voice capture
 * tagged with the canonical `tape` tag (legacy `meeting` spelling stays
 * read-compatible; trimmed, case-insensitive) badges TAPE on its share
 * exports. Typed captures never badge as tape whatever their tags.
 */
internal fun isTapeCapture(kind: String, tags: List<String>): Boolean =
    kind.equals("voice", ignoreCase = true) &&
        tags.any {
            val t = it.trim()
            t.equals("tape", ignoreCase = true) || t.equals("meeting", ignoreCase = true)
        }

internal fun formatExportKindLabel(kind: String, tags: List<String> = emptyList()): String {
    if (isTapeCapture(kind, tags)) return "TAPE"
    return when (kind.lowercase(Locale.ROOT)) {
        "voice" -> "VOICE NOTE"
        "screenshot" -> "SCREENSHOT"
        "photo", "image" -> "PHOTO"
        "web", "link" -> "WEB"
        else -> "NOTE"
    }
}

/**
 * Structured-summary heading gate (2026-12-30 share handout): the six
 * Tape Mode headings match case-insensitively; any short 2..40-char line
 * ending in ":" counts as a heading only when the next non-blank line is
 * a bullet — a mid-sentence colon or a colon line followed by prose stays
 * plain text.
 */
private val TAPE_SUMMARY_HEADINGS = setOf(
    "key decisions:",
    "key concepts:",
    "key answers:",
    "key points:",
    "open items:",
    "highlights:",
)

/** `- `, `• `, `* ` bullet lines — never `**...**` markdown-bold lines. */
internal fun isSummaryBulletLine(trimmedLine: String): Boolean {
    if (trimmedLine.startsWith("**")) return false
    return trimmedLine.startsWith("- ") ||
        trimmedLine.startsWith("• ") ||
        trimmedLine.startsWith("* ")
}

internal fun isStructuredSummaryHeading(
    trimmedLine: String,
    nextNonBlankTrimmed: String?,
): Boolean =
    TAPE_SUMMARY_HEADINGS.any { trimmedLine.equals(it, ignoreCase = true) } ||
        (trimmedLine.length in 2..40 &&
            !isSummaryBulletLine(trimmedLine) &&
            trimmedLine.endsWith(":") &&
            nextNonBlankTrimmed != null &&
            isSummaryBulletLine(nextNonBlankTrimmed))

/**
 * Raw character offsets of every structured-summary heading line, so the
 * Image Card and PDF renderers bold exactly those ranges. Handles \n and
 * \r\n endings: a range covers its heading line only, never the trailing
 * newline (or its \r). Pure — JVM-tested without Robolectric.
 */
internal fun summaryBoldHeadingRanges(summary: String): List<IntRange> {
    val rawLines = summary.split('\n')
    val trimmedLines = rawLines.map { it.trim() }
    val ranges = mutableListOf<IntRange>()
    var offset = 0
    trimmedLines.forEachIndexed { index, line ->
        val nextNonBlank = trimmedLines.drop(index + 1).firstOrNull { it.isNotEmpty() }
        if (isStructuredSummaryHeading(line, nextNonBlank)) {
            val contentLength = rawLines[index].trimEnd('\r').length
            ranges += offset until offset + contentLength
        }
        offset += rawLines[index].length + 1
    }
    return ranges
}

/** Kinds whose badge implies an attached picture; without a real image
 *  file the badge must not claim SCREENSHOT/PHOTO. */
internal val IMAGE_LIKE_EXPORT_KINDS = setOf("screenshot", "photo", "image")

/**
 * True when [text] is only bracket tokens like `[BLANK_AUDIO]`, `[Music]`,
 * `[Silence]` (one or more, separated by whitespace) and nothing else —
 * the deterministic non-speech markers the ASR emits for pure ambience.
 * Mirrors `is_non_speech_transcript` in essencia-inference pipeline.rs.
 */
internal fun isBracketOnlyNonSpeech(text: String): Boolean {
    var sawBracket = false
    var i = 0
    while (i < text.length) {
        if (text[i] == '[') {
            val close = text.indexOf(']', i + 1)
            if (close < 0) return false
            sawBracket = true
            i = close + 1
        } else {
            if (!text[i].isWhitespace()) return false
            i += 1
        }
    }
    return sawBracket
}

private val EXPORT_DATE_TIME_FMT = DateTimeFormatter.ofPattern("d MMM yyyy · HH:mm", Locale.US)
private val EXPORT_DATE_FMT = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)

internal fun formatExportTimestamp(
    createdAt: String?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): Pair<String, String> {
    val raw = createdAt?.trim().orEmpty()
    if (raw.isEmpty()) return "" to ""
    // Offset timestamps are converted to the device's local zone so the
    // export shows what the user actually saw; naive timestamps stay as-is.
    val parsed = runCatching {
        OffsetDateTime.parse(raw).atZoneSameInstant(zoneId).toLocalDateTime()
    }.getOrNull() ?: runCatching { LocalDateTime.parse(raw.replace(' ', 'T')) }.getOrNull()
    return if (parsed != null) {
        EXPORT_DATE_TIME_FMT.format(parsed).uppercase(Locale.US) to
            EXPORT_DATE_FMT.format(parsed).uppercase(Locale.US)
    } else {
        raw.uppercase(Locale.US) to raw.take(10).uppercase(Locale.US)
    }
}

/**
 * Rust's pipeline stamps undated tasks with the literal label
 * "No due date" (`NO_DUE_LABEL` in essencia-inference/src/pipeline.rs);
 * normalise blank and that sentinel (case-insensitive) to "" so the
 * export draws NO due pill and omits the "(due: …)" suffix.
 */
internal fun normalizeExportDueLabel(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.equals("No due date", ignoreCase = true)) "" else trimmed
}

/**
 * compose_body (essencia-inference/src/pipeline.rs) stores the transcript
 * inside note.body: voice-only captures keep the transcript as the whole
 * body, typed captures append "\n\nTranscript: <voice>". Strip that
 * duplicate so the spoken text renders once, under TRANSCRIPT, while typed
 * text stays in the body.
 */
internal fun stripEmbeddedTranscript(body: String, transcript: String?): String {
    val cleanTranscript = transcript?.trim()?.takeIf { it.isNotBlank() }
    val trimmed = body.trim()
    return when {
        cleanTranscript == null -> trimmed
        trimmed == cleanTranscript -> ""
        trimmed.endsWith("Transcript: $cleanTranscript") ->
            trimmed.removeSuffix("Transcript: $cleanTranscript").trim()
        else -> trimmed
    }
}

internal fun buildShareExportModel(
    note: CaptureFfi,
    tasks: List<TaskFfi>,
    imageFile: File?,
): ShareExportModel {
    val (timestampLabel, dateOnlyLabel) = formatExportTimestamp(note.createdAt)
    val cleanTitle = note.title.trim().ifBlank { "(untitled)" }
    val cleanSummary = note.summary.trim().takeIf { it.isNotBlank() && it != cleanTitle }.orEmpty()
    val cleanTranscript = note.transcript?.trim()?.takeIf { it.isNotBlank() }
    val resolvedImageFile = imageFile?.takeIf { it.isFile }
    // Bracket-only transcripts ([BLANK_AUDIO], [Music]) carry no spoken
    // words: omit them whenever the capture has real content (an image
    // file or a summary); keep them on empty voice-only stubs so the
    // export is never blank.
    val exportTranscript = cleanTranscript?.takeUnless {
        isBracketOnlyNonSpeech(it) && (resolvedImageFile != null || cleanSummary.isNotEmpty())
    }
    // IMAGE_LIKE kinds without a real image file must not badge as
    // SCREENSHOT/PHOTO — the picture is gone, what remains is voice/note.
    val kindLabel = if (resolvedImageFile == null &&
        note.kind.lowercase(Locale.ROOT) in IMAGE_LIKE_EXPORT_KINDS
    ) {
        if (exportTranscript != null) "VOICE NOTE" else "NOTE"
    } else {
        formatExportKindLabel(note.kind, note.tags)
    }
    val bodyParagraphs = stripEmbeddedTranscript(note.body, note.transcript)
        .split("\n\n")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val cleanTags = note.tags
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase(Locale.ROOT) }
    val exportTasks = tasks.map { task ->
        ExportTask(
            title = task.title.trim().ifBlank { "(untitled task)" },
            completed = task.status == "completed",
            dueLabel = normalizeExportDueLabel(task.dueLabel),
        )
    }
    val exportLinks = note.links.map { link ->
        ExportLink(
            title = link.title.trim(),
            url = link.url.trim(),
            domain = link.domain.trim(),
        )
    }
    return ShareExportModel(
        kindLabel = kindLabel,
        timestampLabel = timestampLabel,
        dateOnlyLabel = dateOnlyLabel,
        title = cleanTitle,
        summary = cleanSummary,
        bodyParagraphs = bodyParagraphs,
        transcript = exportTranscript,
        tags = cleanTags,
        tasks = exportTasks,
        links = exportLinks,
        imageFile = resolvedImageFile,
    )
}

internal fun layoutTagChips(
    labels: List<String>,
    maxWidth: Float,
    hPad: Float,
    gapX: Float,
    gapY: Float,
    chipHeight: Float,
    measureText: (String) -> Float,
): Pair<List<TagChipPlacement>, Float> {
    if (labels.isEmpty() || maxWidth <= 0f) return emptyList<TagChipPlacement>() to 0f
    val placements = mutableListOf<TagChipPlacement>()
    var x = 0f
    var y = 0f
    for (raw in labels) {
        val label = raw.trim().uppercase(Locale.US)
        if (label.isEmpty()) continue
        val chipW = (measureText(label) + hPad * 2f).coerceAtMost(maxWidth)
        if (x > 0f && x + chipW > maxWidth) {
            x = 0f
            y += chipHeight + gapY
        }
        placements += TagChipPlacement(
            label = label,
            x = x,
            y = y,
            width = chipW,
            height = chipHeight,
        )
        x += chipW + gapX
    }
    val totalHeight = if (placements.isEmpty()) 0f else y + chipHeight
    return placements to totalHeight
}

internal fun computeImageFrameSize(
    srcWidth: Int,
    srcHeight: Int,
    maxWidth: Float,
    maxHeight: Float,
): Pair<Float, Float> {
    if (srcWidth <= 0 || srcHeight <= 0 || maxWidth <= 0f || maxHeight <= 0f) {
        return 0f to 0f
    }
    val scale = minOf(maxWidth / srcWidth.toFloat(), maxHeight / srcHeight.toFloat())
    return (srcWidth * scale) to (srcHeight * scale)
}

internal fun computeCardHeight(
    contentHeight: Float,
    padY: Float,
    minCardHeight: Float,
): Float = maxOf(minCardHeight, contentHeight + padY * 2f)

internal fun shouldBreakBeforeSection(
    y: Float,
    pageBottom: Float,
    headerHeight: Float,
    firstItemHeight: Float,
): Boolean = y + headerHeight + firstItemHeight > pageBottom


internal fun fallbackMarkdown(note: CaptureFfi, tasks: List<TaskFfi>): String =
    buildString {
        append("# ${note.title.ifBlank { "(untitled)" }}\n\n")
        if (note.tags.isNotEmpty()) {
            val clean = note.tags
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase(Locale.ROOT) }
            if (clean.isNotEmpty()) {
                append("Tags: ${clean.joinToString(", ") { "#$it" }}\n\n")
            }
        }
        if (note.summary.isNotBlank()) append("${note.summary}\n\n")
        val body = stripEmbeddedTranscript(note.body, note.transcript)
        if (body.isNotBlank()) append("$body\n\n")
        note.transcript?.takeIf { it.isNotBlank() }?.let {
            append("## Transcript\n\n$it\n\n")
        }
        if (note.links.isNotEmpty()) {
            append("## Links\n\n")
            note.links.forEach { link ->
                val label = link.title.ifBlank { link.domain.ifBlank { link.url } }
                append("- [$label](${link.url})\n")
            }
            append("\n")
        }
        if (tasks.isNotEmpty()) {
            append("## Tasks\n\n")
            tasks.forEach { task ->
                val check = if (task.status == "completed") "x" else " "
                val due = normalizeExportDueLabel(task.dueLabel)
                    .takeIf { it.isNotBlank() }
                    ?.let { " (due: $it)" }
                    .orEmpty()
                append("- [$check] ${task.title}$due\n")
            }
        }
    }

/** Format [ms] as an SRT timestamp: `HH:MM:SS,mmm` (comma millisecond separator). */
internal fun formatSrtTimestamp(ms: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    val totalSeconds = clamped / 1000L
    val millis = clamped % 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d:%02d,%03d".format(Locale.ROOT, hours, minutes, seconds, millis)
}

/** Parse a `MM:SS` or `H:MM:SS` duration label into milliseconds, or `null`. */
internal fun parseDurationLabelToMs(label: String?): Long? {
    val raw = label?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val parts = raw.split(':')
    return when (parts.size) {
        2 -> {
            val m = parts[0].toLongOrNull() ?: return null
            val s = parts[1].toLongOrNull() ?: return null
            if (m < 0 || s !in 0..59) return null
            (m * 60L + s) * 1000L
        }
        3 -> {
            val h = parts[0].toLongOrNull() ?: return null
            val m = parts[1].toLongOrNull() ?: return null
            val s = parts[2].toLongOrNull() ?: return null
            if (h < 0 || m !in 0..59 || s !in 0..59) return null
            (h * 3600L + m * 60L + s) * 1000L
        }
        else -> null
    }
}

private data class RawSrtCue(
    val startMs: Long,
    val endMs: Long?,
    val text: String,
)

/**
 * Build an SRT subtitle file string for a capture.
 * - Primary source: non-blank [tapeSegments] sorted by `(startMs, seq)`.
 *   Prefixes `"$speakerLabel: $text"` when `speakerLabel` is non-blank.
 * - Fallback source: [parseTranscriptTurns] over [transcript]. Final cue
 *   ends at [durationMs] if strictly greater than its start, else `start + 5_000L`.
 * - Enforces strictly monotonic non-overlapping cues (`start >= prevEnd`,
 *   `end > start`, and `end <= nextStart` when a later cue starts later).
 * - Returns `null` when zero cues exist.
 */
internal fun buildCaptureSrt(
    transcript: String?,
    tapeSegments: List<TapeSegmentFfi>,
    durationMs: Long?,
): String? {
    val segmentCues = tapeSegments
        .filter { it.text.isNotBlank() }
        .sortedWith(compareBy({ it.startMs }, { it.seq }))
        .map { seg ->
            val cleanText = seg.text.trim()
            val label = seg.speakerLabel.trim()
            val body = if (label.isNotEmpty()) "$label: $cleanText" else cleanText
            val start = seg.startMs.toLong().coerceAtLeast(0L)
            val end = seg.endMs.toLong().takeIf { it > start }
            RawSrtCue(startMs = start, endMs = end, text = body)
        }

    val rawCues = if (segmentCues.isNotEmpty()) {
        segmentCues
    } else {
        val turns = transcript?.let(::parseTranscriptTurns).orEmpty()
        turns.mapNotNull { turn ->
            val cleanText = turn.text.trim()
            if (cleanText.isEmpty()) return@mapNotNull null
            val body = if (!turn.speaker.isNullOrBlank()) {
                "${turn.speaker.trim()}: $cleanText"
            } else {
                cleanText
            }
            RawSrtCue(startMs = turn.timestampMs.coerceAtLeast(0L), endMs = turn.endMs, text = body)
        }
    }

    if (rawCues.isEmpty()) return null

    val out = StringBuilder()
    var prevEnd = 0L
    rawCues.forEachIndexed { index, cue ->
        val start = maxOf(cue.startMs, prevEnd)
        val fallbackEnd = if (durationMs != null && durationMs > start) {
            durationMs
        } else {
            start + 5_000L
        }
        var end = cue.endMs?.takeIf { it > start } ?: fallbackEnd
        val nextStart = rawCues.getOrNull(index + 1)?.startMs
        if (nextStart != null && nextStart > start && end > nextStart) {
            end = nextStart
        }
        if (end <= start) {
            end = start + 1_000L
        }
        if (index > 0) out.append('\n')
        out.append(index + 1).append('\n')
        out.append(formatSrtTimestamp(start))
            .append(" --> ")
            .append(formatSrtTimestamp(end))
            .append('\n')
        out.append(cue.text).append('\n')
        prevEnd = end
    }
    return out.toString()
}

/**
 * Clean UTF-8 plain text export with zero Markdown syntax (`#`, `**`, `*`, `` ` ``,
 * `[x](y)`): title, timestamp line, summary (if non-blank and != title),
 * deduped body paragraphs, transcript (if non-blank), tags, and links.
 */
internal fun buildCapturePlainText(model: ShareExportModel): String = buildString {
    appendLine(model.title)
    if (model.timestampLabel.isNotBlank()) {
        appendLine(model.timestampLabel)
    }
    if (model.summary.isNotBlank() && model.summary != model.title) {
        appendLine()
        appendLine(model.summary)
    }
    if (model.bodyParagraphs.isNotEmpty()) {
        appendLine()
        appendLine(model.bodyParagraphs.joinToString("\n\n"))
    }
    if (!model.transcript.isNullOrBlank()) {
        appendLine()
        appendLine("TRANSCRIPT")
        appendLine(model.transcript)
    }
    if (model.tasks.isNotEmpty()) {
        appendLine()
        appendLine("TASKS")
        model.tasks.forEach { task ->
            val state = if (task.completed) "Done" else "Open"
            val due = task.dueLabel.takeIf { it.isNotBlank() }?.let { " (due: $it)" }.orEmpty()
            appendLine("$state: ${task.title}$due")
        }
    }
    if (model.links.isNotEmpty()) {
        appendLine()
        appendLine("LINKS")
        model.links.forEach { link ->
            val label = link.title.ifBlank { link.domain }
            if (label.isNotBlank() && label != link.url) {
                appendLine("$label - ${link.url}")
            } else {
                appendLine(link.url)
            }
        }
    }
    if (model.tags.isNotEmpty()) {
        appendLine()
        appendLine("TAGS")
        appendLine(model.tags.joinToString(", "))
    }
}.trimEnd() + "\n"
