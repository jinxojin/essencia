package dev.essencia.mobile.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AppToasts.notify]'s visibility gate (field-reported 2026-12-15):
 * the in-app pill needs both a composed toast host AND a resumed
 * activity, otherwise background-fired feedback (accessibility key
 * gestures, notification actions from another app) lands on an
 * invisible pill instead of the system-Toast fallback.
 */
class AppToastsTest {

    @Test
    fun inAppPillNeedsResumedActivityAndComposedUi() {
        assertTrue(toastShowsInApp(resumedCount = 1, uiConsumers = 1))
        assertTrue(toastShowsInApp(resumedCount = 2, uiConsumers = 1))
        // Backgrounded: Compose keeps the host composed while the
        // activity is merely stopped — pill would be invisible.
        assertFalse(toastShowsInApp(resumedCount = 0, uiConsumers = 1))
        // Foreground but no toast host composed (e.g. a screen
        // without AppToastHost): system Toast instead.
        assertFalse(toastShowsInApp(resumedCount = 1, uiConsumers = 0))
        assertFalse(toastShowsInApp(resumedCount = 0, uiConsumers = 0))
    }
}
