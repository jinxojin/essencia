package dev.essencia.mobile.capture

/**
 * Meeting highlight markers (ADR-0111 Phase 1 Slice B): the user's
 * `[MM:SS] label` lines that ride in a meeting capture's body (USER
 * group, `stamp`) and never get overwritten by the transcript (ADR-0111
 * invariant 1). Pure functions only — JVM-tested without Robolectric.
 */

/** One highlight marker: a timestamp into the recording plus a label. */
data class MeetingMarker(
    val id: String,
    val timestampMs: Long,
    val label: String,
)

/**
 * Marker timestamp label: `MM:SS` below one hour, `H:MM:SS` at one hour
 * and above (hours are not zero-padded, minutes and seconds are).
 */
fun formatMeetingTimestamp(ms: Long): String {
    val totalSeconds = ms.coerceAtLeast(0L) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

/** One sidecar line: `[MM:SS] label` (the label alone when blank). */
fun formatMarkerLine(marker: MeetingMarker): String {
    val stamp = "[${formatMeetingTimestamp(marker.timestampMs)}]"
    return if (marker.label.isBlank()) stamp else "$stamp ${marker.label.trim()}"
}

/**
 * Body text of a saved meeting note: one `[MM:SS] label` line per marker.
 * This is the user's marker block the AI pass must never overwrite
 * (ADR-0111 invariant 1).
 */
fun formatMarkersBody(markers: List<MeetingMarker>): String =
    markers.joinToString("\n", transform = ::formatMarkerLine)

/** `[MM:SS]` or `[H:MM:SS]` at the start of a trimmed line, then the label. */
private val MARKER_LINE_RE = Regex("""^\[(\d{1,2}:\d{2}(?::\d{2})?)\]\s*(.*)$""")

/**
 * Body text with the bracketed `[MM:SS] label` lines removed (2026-12-28
 * on-device handout): the inspector shows those takes as tappable time
 * pills, so the body render skips the redundant plain lines while the
 * saved data keeps the invariant marker block (ADR-0111 invariant 1).
 * Pure — unit-tested.
 */
fun bodyWithoutMarkerLines(body: String): String =
    body.lineSequence()
        .filterNot { MARKER_LINE_RE.matches(it.trim()) }
        .joinToString("\n")

/**
 * Parse `[MM:SS] label` / `[H:MM:SS] label` lines from note body text
 * (the marker sidecar and a saved meeting body share this format).
 * Lines that do not start with a bracketed timestamp are skipped; ids
 * are positional (`m<line index>`) so a list key stays stable per body.
 */
fun parseTimestampMarkers(body: String): List<MeetingMarker> {
    val markers = mutableListOf<MeetingMarker>()
    body.lineSequence().forEachIndexed { index, rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty()) return@forEachIndexed
        val match = MARKER_LINE_RE.matchEntire(line) ?: return@forEachIndexed
        val parts = match.groupValues[1].split(":").map { it.toLong() }
        val timestampMs = when (parts.size) {
            3 -> ((parts[0] * 60 + parts[1]) * 60 + parts[2]) * 1000L
            2 -> (parts[0] * 60 + parts[1]) * 1000L
            else -> return@forEachIndexed
        }
        markers += MeetingMarker(
            id = "m$index",
            timestampMs = timestampMs,
            label = match.groupValues[2].trim(),
        )
    }
    return markers
}