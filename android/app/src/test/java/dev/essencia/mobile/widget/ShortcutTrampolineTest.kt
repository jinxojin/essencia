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
        assertEquals(
            ShortcutTarget.SHADE_SCREENSHOT_TEXT,
            shortcutTargetForAction(ACTION_SHADE_SCREENSHOT_TEXT),
        )
        assertEquals(
            ShortcutTarget.SHADE_SCREENSHOT_VOICE,
            shortcutTargetForAction(ACTION_SHADE_SCREENSHOT_VOICE),
        )
    }

    @Test
    fun shadeActionValuesAreStable() {
        // Capture notification + QS tile PendingIntents pin these.
        assertEquals(
            "dev.essencia.mobile.action.SHADE_SCREENSHOT_TEXT",
            ACTION_SHADE_SCREENSHOT_TEXT,
        )
        assertEquals(
            "dev.essencia.mobile.action.SHADE_SCREENSHOT_VOICE",
            ACTION_SHADE_SCREENSHOT_VOICE,
        )
    }

    @Test
    fun unknownOrMissingActionsRouteNowhere() {
        assertNull(shortcutTargetForAction(null))
        assertNull(shortcutTargetForAction(""))
        assertNull(shortcutTargetForAction("android.intent.action.MAIN"))
    }
}
