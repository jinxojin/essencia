package dev.essencia.mobile.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardCaptureTest {

    @Test
    fun normalizeTrimsAndRejectsBlank() {
        assertEquals("hi", normalizeClipboardText("  hi \n"))
        assertNull(normalizeClipboardText("   "))
        assertNull(normalizeClipboardText(""))
    }

    @Test
    fun normalizeCapsAtProbeBudgetOnCodePointBoundary() {
        val long = "x".repeat(CLIPBOARD_PROBE_CHAR_CAP + 10)
        val capped = normalizeClipboardText(long).orEmpty()
        assertEquals(CLIPBOARD_PROBE_CHAR_CAP, capped.codePointCount(0, capped.length))

        val multibyte = "é".repeat(CLIPBOARD_PROBE_CHAR_CAP + 5)
        val cappedMulti = normalizeClipboardText(multibyte).orEmpty()
        assertEquals(
            CLIPBOARD_PROBE_CHAR_CAP,
            cappedMulti.codePointCount(0, cappedMulti.length),
        )
        assertTrue(cappedMulti.isNotEmpty())
    }

    @Test
    fun previewDisplayCapsAtBudgetWithEllipsis() {
        assertEquals("short snippet", clipboardPreviewDisplay("short snippet"))
        val exact = "a".repeat(CLIPBOARD_PREVIEW_DISPLAY_CHARS)
        assertEquals(exact, clipboardPreviewDisplay(exact))
        val over = "a".repeat(CLIPBOARD_PREVIEW_DISPLAY_CHARS + 1)
        val shown = clipboardPreviewDisplay(over)
        assertEquals(CLIPBOARD_PREVIEW_DISPLAY_CHARS + 3, shown.length)
        assertTrue(shown.endsWith("..."))
    }

    @Test
    fun suggestionKeysSeparateKindsAndContent() {
        val textA = ClipboardSuggestion(ClipboardKind.TEXT, text = "one")
        val textACopy = ClipboardSuggestion(ClipboardKind.TEXT, text = "one")
        val textB = ClipboardSuggestion(ClipboardKind.TEXT, text = "two")
        val image = ClipboardSuggestion(
            ClipboardKind.IMAGE,
            imageUriString = "content://media/images/1",
        )
        assertEquals(clipboardSuggestionKey(textA), clipboardSuggestionKey(textACopy))
        assertTrue(clipboardSuggestionKey(textA) != clipboardSuggestionKey(textB))
        assertTrue(clipboardSuggestionKey(textA) != clipboardSuggestionKey(image))
        // Keys are digests: persisted handled keys never contain
        // the clipboard plaintext itself.
        assertTrue(clipboardSuggestionKey(textA).matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun withHandledKeyDedupsAndCapsNewestFirst() {
        val one = withHandledKey(emptyList(), "a")
        assertEquals(listOf("a"), one)
        val two = withHandledKey(one, "b")
        assertEquals(listOf("b", "a"), two)
        // Re-remembering moves the key to the front, no duplicate.
        assertEquals(listOf("a", "b"), withHandledKey(two, "a"))
        val many = (1..(CLIPBOARD_HANDLED_CAP + 5)).fold(emptyList<String>()) { acc, i ->
            withHandledKey(acc, "k$i")
        }
        assertEquals(CLIPBOARD_HANDLED_CAP, many.size)
        assertEquals("k${CLIPBOARD_HANDLED_CAP + 5}", many.first())
    }

    @Test
    fun clipboardTitleUsesFirstLineOrFallback() {
        assertEquals(
            "Hello world",
            sharedTextTitle("\n\nHello world\nsecond", fallback = "Clipboard note"),
        )
        assertEquals(
            "Clipboard note",
            sharedTextTitle("  \n\t ", fallback = "Clipboard note"),
        )
        assertEquals(60, sharedTextTitle("x".repeat(120)).length)
    }

    @Test
    fun sensitiveExtraKeyMatchesPlatformLiteral() {
        // The writer and the reader must share one key, and it must be
        // the platform literal (API 33+), spelled as a string so both
        // run on every API level without a version gate.
        assertEquals(
            "android.content.extra.IS_SENSITIVE",
            CLIP_EXTRA_IS_SENSITIVE,
        )
    }
}
