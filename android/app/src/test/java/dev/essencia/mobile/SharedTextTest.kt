package dev.essencia.mobile

import dev.essencia.mobile.capture.sharedTextBody
import dev.essencia.mobile.capture.sharedTextTitle
import org.junit.Assert.assertEquals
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
    fun bodyIsTrimmedVerbatim() {
        assertEquals("a\n\nb", sharedTextBody("  a\n\nb  \n"))
    }
}
