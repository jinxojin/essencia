package dev.essencia.mobile.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** ADR-0097 addendum: long-press shortcut action routing. */
class ShortcutTrampolineTest {

    @Test
    fun routesKnownActions() {
        assertEquals(ShortcutTarget.TEXT, shortcutTargetForAction(ACTION_TEXT_CAPTURE))
        assertEquals(ShortcutTarget.VOICE, shortcutTargetForAction(ACTION_VOICE_CAPTURE))
        assertEquals(ShortcutTarget.SYNC, shortcutTargetForAction(ACTION_SYNC_NOW))
        assertEquals(ShortcutTarget.MEETING, shortcutTargetForAction(ACTION_MEETING_CAPTURE))
    }

    @Test
    fun unknownOrMissingActionsRouteNowhere() {
        assertNull(shortcutTargetForAction(null))
        assertNull(shortcutTargetForAction(""))
        assertNull(shortcutTargetForAction("android.intent.action.MAIN"))
    }
}
