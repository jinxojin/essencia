package dev.essencia.mobile.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Collections browse completeness (2026-12-21 parity review): the
 * Library stops paging a collection exactly when the loaded pages
 * hold every member — the workspace-wide count is known and matched
 * — and keeps loading while members may still hide on older pages.
 */
class CollectionMembersCompleteTest {

    @Test
    fun completeWhenLoadedMatchesWorkspaceCount() {
        assertTrue(
            collectionMembersComplete(
                collectionId = "col-1",
                expectedCount = 3,
                loadedMatches = 3,
            ),
        )
        assertTrue(
            collectionMembersComplete(
                collectionId = "col-1",
                expectedCount = 0,
                loadedMatches = 0,
            ),
        )
        // Overshoot (count stale low) still counts as complete.
        assertTrue(
            collectionMembersComplete(
                collectionId = "col-1",
                expectedCount = 3,
                loadedMatches = 4,
            ),
        )
    }

    @Test
    fun incompleteWhileMembersMayHideOnOlderPages() {
        assertFalse(
            collectionMembersComplete(
                collectionId = "col-1",
                expectedCount = 3,
                loadedMatches = 2,
            ),
        )
        // Count not loaded yet: never settle on the first page.
        assertFalse(
            collectionMembersComplete(
                collectionId = "col-1",
                expectedCount = null,
                loadedMatches = 5,
            ),
        )
        // No collection picked: the check does not apply.
        assertFalse(
            collectionMembersComplete(
                collectionId = null,
                expectedCount = null,
                loadedMatches = 0,
            ),
        )
    }

    @Test
    fun sparseFilterPagesKeepLoadingUntilViewportCompletes() {
        // Page 1 loads 3 matches with the viewport bottom at index 2:
        // inside the 6-item tail window, so paging continues.
        assertTrue(shouldLoadMoreOnVisible(2, 3, showTrash = false, membersComplete = false))
        // Page 2 adds zero filter matches: the state is unchanged and
        // the restart-on-load keys re-evaluate — still continues.
        assertTrue(shouldLoadMoreOnVisible(2, 3, showTrash = false, membersComplete = false))
        // Page 3 adds 2 matches: still within the tail window.
        assertTrue(shouldLoadMoreOnVisible(2, 5, showTrash = false, membersComplete = false))
    }

    @Test
    fun pagingStopsOnCompletionFullViewportTrashAndEmptyGrid() {
        // Members complete: stop paging.
        assertFalse(shouldLoadMoreOnVisible(2, 3, showTrash = false, membersComplete = true))
        // Full viewport well away from the tail: stop.
        assertFalse(shouldLoadMoreOnVisible(2, 20, showTrash = false, membersComplete = false))
        // Trash view never pages.
        assertFalse(shouldLoadMoreOnVisible(2, 3, showTrash = true, membersComplete = false))
        // Nothing visible yet: no trigger.
        assertFalse(shouldLoadMoreOnVisible(null, 3, showTrash = false, membersComplete = false))
    }
}