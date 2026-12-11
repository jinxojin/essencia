package dev.essencia.mobile.capture

import android.content.Context

/**
 * "Warm engine on capture gesture" toggle (ADR-0033), governing the
 * service-side pre-warm fired at Essential Key / volume-shortcut
 * gesture decision time so the model load overlaps capture input.
 * On unless the user turned it off. Turning it off falls back to the
 * ADR-0011 behavior of warming only once the app/workspace is open.
 * Plain SharedPreferences — no secrets (same pattern as
 * [AutoProcessQueue]).
 */
object GesturePrewarm {

    private const val PREFS_NAME = "essencia_gesture_prewarm"
    private const val KEY_ENABLED = "enabled"

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
