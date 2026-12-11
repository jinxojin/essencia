package dev.essencia.mobile.capture

/**
 * Pure helpers for text arriving via the share sheet (M1 capture
 * entry points). Kept Android-free so the rules are JVM-unit-testable.
 */

/** Note title derived from shared text: first non-blank line, capped
 *  at 60 chars like the in-app compose fast-path. */
fun sharedTextTitle(text: String): String {
    val firstLine = text.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?: return "Shared note"
    return firstLine.take(60)
}

/** Body stored for a share capture: trimmed shared text, verbatim otherwise. */
fun sharedTextBody(text: String): String = text.trim()
