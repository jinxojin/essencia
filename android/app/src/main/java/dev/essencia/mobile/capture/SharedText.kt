package dev.essencia.mobile.capture

/**
 * Pure helpers for text arriving via the share sheet (M1 capture
 * entry points). Kept Android-free so the rules are JVM-unit-testable.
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
    return firstLine.take(60)
}

/** Body stored for a share capture: trimmed shared text, verbatim otherwise. */
fun sharedTextBody(text: String): String = text.trim()
