package dev.essencia.mobile

import dev.essencia.mobile.capture.MAX_SHARED_IMAGE_BATCH
import dev.essencia.mobile.capture.MAX_SHARED_LINK_URL_CHARS
import dev.essencia.mobile.capture.MAX_SHARED_TEXT_CODE_POINTS
import dev.essencia.mobile.capture.SharedWebLink
import dev.essencia.mobile.capture.capCodePoints
import dev.essencia.mobile.capture.capSharedBatch
import dev.essencia.mobile.capture.capSharedText
import dev.essencia.mobile.capture.sharedTextBody
import dev.essencia.mobile.capture.sharedTextTitle
import dev.essencia.mobile.capture.sharedTextWebLink
import dev.essencia.mobile.capture.sharedTextWebTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SharedTextTest {

    @Test
    fun titleIsFirstNonBlankLineCappedAt60() {
        assertEquals("Hello world", sharedTextTitle("\n\n  Hello world  \nsecond line"))
        val longLine = "x".repeat(120)
        assertEquals(60, sharedTextTitle(longLine).length)
        assertEquals("Shared note", sharedTextTitle("   \n\t  "))
        assertEquals("Shared note", sharedTextTitle(""))
    }

    @Test
    fun titleCapNeverSplitsASurrogatePair() {
        // 59 ASCII chars + one astral emoji = 60 code points, 61 chars.
        val line = "x".repeat(59) + "\uD83D\uDE00" + "tail"
        val title = sharedTextTitle(line)
        assertEquals(60, title.codePointCount(0, title.length))
        assertEquals("x".repeat(59) + "\uD83D\uDE00", title)
        assertEquals("abc", capCodePoints("abcdef", 3))
        assertEquals("abc", capCodePoints("abc", 3))
    }

    @Test
    fun sharedTextAndBatchCapsAreBackstops() {
        val huge = "y".repeat(MAX_SHARED_TEXT_CODE_POINTS + 5)
        assertEquals(MAX_SHARED_TEXT_CODE_POINTS, capSharedText(huge).length)
        assertEquals("short", capSharedText("short"))
        val batch = (1..50).map { "uri-$it" } + listOf("uri-1", "uri-2")
        val capped = capSharedBatch(batch)
        assertEquals(MAX_SHARED_IMAGE_BATCH, capped.size)
        assertEquals("uri-1", capped.first())
        assertEquals(listOf("a", "b"), capSharedBatch(listOf("a", "a", "b")))
    }

    @Test
    fun overLongStandaloneUrlStaysANote() {
        val url = "https://example.com/" + "a".repeat(MAX_SHARED_LINK_URL_CHARS)
        assertNull(sharedTextWebLink(url))
        val atCap = "https://example.com/" +
            "a".repeat(MAX_SHARED_LINK_URL_CHARS - "https://example.com/".length)
        assertEquals(atCap, sharedTextWebLink(atCap)?.url)
    }

    @Test
    fun bodyIsTrimmedVerbatim() {
        assertEquals("a\n\nb", sharedTextBody("  a\n\nb  \n"))
    }

    @Test
    fun standaloneHttpAndHttpsUrlsAreDetected() {
        assertEquals(
            SharedWebLink("https://example.com", "example.com"),
            sharedTextWebLink("https://example.com"),
        )
        assertEquals(
            SharedWebLink("http://example.com/a/b?x=1#y", "example.com"),
            sharedTextWebLink("http://example.com/a/b?x=1#y"),
        )
        assertEquals(
            SharedWebLink("https://news.ycombinator.com/item?id=1", "news.ycombinator.com"),
            sharedTextWebLink("  https://news.ycombinator.com/item?id=1  "),
        )
        // Scheme/host casing is accepted; the URL stays verbatim.
        assertEquals(
            SharedWebLink("HTTPS://Example.COM/Path", "Example.COM"),
            sharedTextWebLink("HTTPS://Example.COM/Path"),
        )
        // Userinfo and ports do not leak into the domain.
        assertEquals(
            SharedWebLink("https://user:pass@example.com:8080/x", "example.com"),
            sharedTextWebLink("https://user:pass@example.com:8080/x"),
        )
    }

    @Test
    fun nonWebSchemesAndHostlessFragmentsStayNotes() {
        assertNull(sharedTextWebLink("javascript:alert(1)"))
        assertNull(sharedTextWebLink("file:///etc/passwd"))
        assertNull(sharedTextWebLink("ftp://files.example.com/pub"))
        assertNull(sharedTextWebLink("mailto:someone@example.com"))
        assertNull(sharedTextWebLink("https://"))
        assertNull(sharedTextWebLink("https:///just-a-path"))
        assertNull(sharedTextWebLink("not a url at all"))
        assertNull(sharedTextWebLink(""))
        assertNull(sharedTextWebLink("   \n\t  "))
    }

    @Test
    fun proseWithIncidentalUrlFragmentIsNotAWebCapture() {
        assertNull(sharedTextWebLink("check out https://example.com for details"))
        assertNull(sharedTextWebLink("https://example.com is great"))
        assertNull(sharedTextWebLink("Read this first:\nhttps://example.com"))
        assertNull(sharedTextWebLink("(https://example.com)"))
    }

    @Test
    fun whitespaceAndTrailingNoteLinesAreHandled() {
        assertEquals(
            SharedWebLink("https://example.com", "example.com"),
            sharedTextWebLink("\n\n  https://example.com  \n"),
        )
        val link = sharedTextWebLink("https://example.com\nNice read — buy milk")
        assertNotNull(link)
        assertEquals("https://example.com", link?.url)
        assertEquals("example.com", link?.domain)
        // The trailing note line survives verbatim in the body.
        assertEquals(
            "https://example.com\nNice read — buy milk",
            sharedTextBody("  https://example.com\nNice read — buy milk  "),
        )
    }

    @Test
    fun webTitleIsTheLinkDomain() {
        val link = sharedTextWebLink("https://docs.essencia.dev/guide")
        assertNotNull(link)
        assertEquals("docs.essencia.dev", sharedTextWebTitle(link!!))
    }
}