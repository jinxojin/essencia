package dev.essencia.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mode preservation across a Search-tab leave (2026-12-24 handout):
 *  while Ask Vault inference is hot, the mode the user left in is
 *  preserved; when idle, the next tab open defaults to Search. */
class SearchModeNavigationTest {

    @Test
    fun hotAskVaultStaysAskVault() {
        assertTrue(
            askModeAfterLeavingSearch(currentAskMode = true, askGenerating = true),
        )
    }

    @Test
    fun hotSearchStaysSearch() {
        assertFalse(
            askModeAfterLeavingSearch(currentAskMode = false, askGenerating = true),
        )
    }

    @Test
    fun idleAskVaultResetsToSearch() {
        assertFalse(
            askModeAfterLeavingSearch(currentAskMode = true, askGenerating = false),
        )
    }

    @Test
    fun idleSearchStaysSearch() {
        assertFalse(
            askModeAfterLeavingSearch(currentAskMode = false, askGenerating = false),
        )
    }
}