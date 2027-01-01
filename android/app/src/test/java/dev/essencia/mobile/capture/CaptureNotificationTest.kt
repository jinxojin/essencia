package dev.essencia.mobile.capture

import dev.essencia.mobile.widget.ACTION_MEETING_CAPTURE
import dev.essencia.mobile.widget.ACTION_SHADE_SCREENSHOT_TEXT
import dev.essencia.mobile.widget.ACTION_SHADE_SCREENSHOT_VOICE
import dev.essencia.mobile.widget.ShortcutTarget
import dev.essencia.mobile.widget.shortcutTargetForAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Capture notification routing: Text / Voice / Tape activity actions
 * through the trampoline, body tap opens the app. The PendingIntent
 * kinds themselves are pinned by ArchitectureRulesTest (unit tests
 * cannot build real PendingIntents without the framework).
 */
class CaptureNotificationTest {

    @Test
    fun actionRequestCodesAreDisjointFromBodyTap() {
        val codes = listOf(
            CaptureNotification.OPEN_ACTIVITY_REQUEST_CODE,
            CaptureNotification.TEXT_ACTION_REQUEST_CODE,
            CaptureNotification.VOICE_ACTION_REQUEST_CODE,
            CaptureNotification.TAPE_ACTION_REQUEST_CODE,
        )
        assertEquals(0, CaptureNotification.OPEN_ACTIVITY_REQUEST_CODE)
        assertEquals(10, CaptureNotification.TEXT_ACTION_REQUEST_CODE)
        assertEquals(11, CaptureNotification.VOICE_ACTION_REQUEST_CODE)
        assertEquals(12, CaptureNotification.TAPE_ACTION_REQUEST_CODE)
        assertEquals(codes.size, codes.toSet().size)
    }

    @Test
    fun actionsRouteToShadeCaptureAndTapeTargets() {
        assertEquals(
            ShortcutTarget.SHADE_SCREENSHOT_TEXT,
            shortcutTargetForAction(ACTION_SHADE_SCREENSHOT_TEXT),
        )
        assertEquals(
            ShortcutTarget.SHADE_SCREENSHOT_VOICE,
            shortcutTargetForAction(ACTION_SHADE_SCREENSHOT_VOICE),
        )
        assertEquals(
            ShortcutTarget.MEETING,
            shortcutTargetForAction(ACTION_MEETING_CAPTURE),
        )
        assertTrue(ACTION_SHADE_SCREENSHOT_TEXT != ACTION_SHADE_SCREENSHOT_VOICE)
    }
}
