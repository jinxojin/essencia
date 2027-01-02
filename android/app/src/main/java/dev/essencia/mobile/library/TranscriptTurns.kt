package dev.essencia.mobile.library

/**
 * One parsed timestamped turn inside a voice/tape transcript.
 * Pure — JVM-tested without Robolectric.
 */
internal data class TranscriptTurn(
    val timestampMs: Long,
    val timestampLabel: String,
    val speaker: String?,
    val text: String,
    val endMs: Long?,
)

// Leading `[MM:SS]` (1+ minute digits, SS 00..59) or `[H:MM:SS]`
// (1+ hour digits, MM 00..59, SS 00..59) at the start of a line.
private val TRANSCRIPT_LINE_REGEX = Regex(
    """^\[(?:(\d+):)?(\d+):([0-5]\d)\]\s*(.*)$""",
)

/**
 * Parse a leading speaker prefix before the first `:` on a timestamped line.
 * Rejects prose-colon lines (URLs, punctuation, > 5 words, > 48 chars).
 */
private fun splitSpeakerAndText(rest: String): Pair<String?, String> {
    val trimmed = rest.trim()
    val colonIdx = trimmed.indexOf(':')
    if (colonIdx <= 0) return null to trimmed
    val candidate = trimmed.substring(0, colonIdx).trim()
    val after = trimmed.substring(colonIdx + 1).trim()
    if (after.isEmpty()) return null to trimmed
    val validLength = candidate.length in 1..48
    val hasForbiddenChar = candidate.any {
        it == '[' || it == ']' || it == '/' || it == '.' || it == '?' || it == '!' || it == ','
    }
    val hasHttp = candidate.contains("http", ignoreCase = true)
    val wordCount = candidate.split(Regex("""\s+""")).count { it.isNotEmpty() }
    return if (validLength && !hasForbiddenChar && !hasHttp && wordCount in 1..5) {
        candidate to after
    } else {
        null to trimmed
    }
}

/**
 * Parse timestamped transcript lines into tappable seek turns.
 * - Accepts `[MM:SS]` and `[H:MM:SS]` (rejecting `[Music]`, `[BLANK_AUDIO]`,
 *   `[00:75]`, or non-timestamp brackets).
 * - Attaches continuation lines without a leading timestamp to the preceding
 *   turn joined by `"\n"`.
 * - Returns `emptyList()` when zero lines start with a valid timestamp so
 *   plain transcripts fall back to the existing plain text view.
 * - Sets `endMs = nextTurn.timestampMs` when strictly greater, else `null`.
 */
internal fun parseTranscriptTurns(transcript: String): List<TranscriptTurn> {
    if (transcript.isBlank()) return emptyList()
    val draft = mutableListOf<TranscriptTurn>()
    for (rawLine in transcript.replace("\r\n", "\n").split('\n')) {
        val line = rawLine.trimEnd()
        val match = TRANSCRIPT_LINE_REGEX.matchEntire(line.trimStart())
        if (match != null) {
            val hoursGroup = match.groupValues[1]
            val minutesVal = match.groupValues[2].toLongOrNull() ?: continue
            val secondsVal = match.groupValues[3].toLongOrNull() ?: continue
            val hoursVal = if (hoursGroup.isNotEmpty()) {
                // In [H:MM:SS], MM must be 00..59.
                if (minutesVal !in 0..59) continue
                hoursGroup.toLongOrNull() ?: continue
            } else {
                0L
            }
            val totalSeconds = hoursVal * 3600L + minutesVal * 60L + secondsVal
            val tsMs = totalSeconds * 1000L
            val label = if (hoursGroup.isNotEmpty()) {
                "%d:%02d:%02d".format(java.util.Locale.ROOT, hoursVal, minutesVal, secondsVal)
            } else {
                "%02d:%02d".format(java.util.Locale.ROOT, minutesVal, secondsVal)
            }
            val (speaker, text) = splitSpeakerAndText(match.groupValues[4])
            draft += TranscriptTurn(
                timestampMs = tsMs,
                timestampLabel = label,
                speaker = speaker,
                text = text,
                endMs = null,
            )
        } else if (draft.isNotEmpty()) {
            val prev = draft.last()
            val merged = if (prev.text.isEmpty()) line.trimStart() else "${prev.text}\n$line"
            draft[draft.lastIndex] = prev.copy(text = merged)
        }
    }
    if (draft.isEmpty()) return emptyList()
    return draft.mapIndexed { index, turn ->
        val next = draft.getOrNull(index + 1)
        val endMs = if (next != null && next.timestampMs > turn.timestampMs) {
            next.timestampMs
        } else {
            null
        }
        turn.copy(
            text = turn.text.trimEnd(),
            endMs = endMs,
        )
    }
}

/**
 * Highest index `i` with `turns[i].timestampMs <= positionMs`, or `null` if
 * [turns] is empty or playback is before the first turn.
 */
internal fun activeTranscriptTurnIndex(
    turns: List<TranscriptTurn>,
    positionMs: Long,
): Int? {
    if (turns.isEmpty()) return null
    var active: Int? = null
    for (i in turns.indices) {
        if (turns[i].timestampMs <= positionMs) {
            active = i
        }
    }
    return active
}
