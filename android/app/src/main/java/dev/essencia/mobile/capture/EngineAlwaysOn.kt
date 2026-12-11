package dev.essencia.mobile.capture

import android.content.Context

/**
 * "Keep AI engine always on" toggle (ADR-0034): when enabled, the
 * 120 s idle unload (ADR-0011) never drops the resident models while
 * the app process lives — the next process starts at prefill every
 * time. Off (default) is the ADR-0011 behavior. Bounded honestly by
 * process lifetime: Android can still reclaim a cached process.
 * Plain SharedPreferences — no secrets (same pattern as
 * [GesturePrewarm] / [AutoProcessQueue]).
 */
object EngineAlwaysOn {

    private const val PREFS_NAME = "essencia_engine_always_on"
    private const val KEY_ENABLED = "enabled"

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
