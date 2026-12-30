package dev.essencia.mobile.components

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pass 1.6: floating `[New]` pill beside Search | Ask Vault. */
class BottomBarTest {

    @Test
    fun newChatPillVisibleOnlyWhenChatExistsAndCallbackWired() {
        assertTrue(showNewChatPill(showNewChat = true, onNewChat = {}))
        assertFalse(showNewChatPill(showNewChat = false, onNewChat = {}))
        assertFalse(showNewChatPill(showNewChat = true, onNewChat = null))
        assertFalse(showNewChatPill(showNewChat = false, onNewChat = null))
    }

    @Test
    fun newChatVocabularyUsesNewNotClear() {
        assertEquals("New", NEW_CHAT_LABEL)
        assertEquals("New chat", NEW_CHAT_CONTENT_DESCRIPTION)
    }

    @Test
    fun newChatPillDefaultsKeepCallersCompatibleAndWiresReset() {
        val source = locateSource("BottomBar.kt")
        // Defaulted params keep existing callers/screenshot tests intact.
        assertTrue(source.contains("showNewChat: Boolean = false"))
        assertTrue(source.contains("onNewChat: (() -> Unit)? = null"))
        val switcher = source.substringAfter("fun SearchModeSwitcher(")
        val beforeCapsule = switcher.substringBefore("EssenciaSegmentedCapsule")
        // Gap lives inside the animated block; outer Row has no spacedBy.
        assertFalse(beforeCapsule.contains("Arrangement.spacedBy"))
        assertTrue(beforeCapsule.contains("showNewChatPill(showNewChat, onNewChat)"))
        assertTrue(beforeCapsule.contains("onNewChat?.invoke()"))
        assertTrue(beforeCapsule.contains("expandHorizontally"))
        assertTrue(beforeCapsule.contains("shrinkHorizontally"))
    }

    private fun locateSource(fileName: String): String {
        var dir: File? = System.getProperty("user.dir")?.let(::File)
        while (dir != null) {
            val candidates = listOf(
                File(dir, "src/main/java/dev/essencia/mobile/components/$fileName"),
                File(dir, "android/app/src/main/java/dev/essencia/mobile/components/$fileName"),
                File(dir, "app/src/main/java/dev/essencia/mobile/components/$fileName"),
            )
            val hit = candidates.firstOrNull { it.isFile }
            if (hit != null) return hit.readText()
            dir = dir.parentFile
        }
        error("could not locate $fileName from ${System.getProperty("user.dir")}")
    }
}
