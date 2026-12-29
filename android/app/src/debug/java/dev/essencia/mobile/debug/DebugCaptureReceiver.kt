package dev.essencia.mobile.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Debug-only automated capture harness entry point (tools/device_bench).
 *
 * Validates the `dev.essencia.mobile.DEBUG_CAPTURE` broadcast extras
 * and hands the work to [DebugCaptureService] immediately — inference
 * NEVER runs here, and `goAsync()` is never held across a run (that
 * was the ~60s broadcast ANR on dense cold screenshots: the process
 * died before it could write the result JSON).
 *
 * Registered strictly from `src/debug/AndroidManifest.xml` — release
 * builds carry no such surface. Extras: `run_id` (required), `image`,
 * `audio`, `transcript` (absolute paths or names under the pushed
 * `fixtures/` dir — a committed `.txt` transcript seeds the capture
 * before processing), `text`, `model` (catalog model-id override), `tags`
 * (comma-separated capture tags — `tape` routes Map-Reduce),
 * `markers` (comma-separated `[MM:SS] label` highlights for the body),
 * `clear_cache` (boolean — unloads the resident engine + prefix snapshot
 * first for deterministic cold runs).
 */
class DebugCaptureReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val runId = intent.getStringExtra(DebugCaptureService.EXTRA_RUN_ID)
            ?.trim()
            ?.takeIf { id -> id.isNotEmpty() && id.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' || c == '.' } }
        if (runId == null) {
            // Without a run id the result has nowhere honest to land.
            Log.w(TAG, "DEBUG_CAPTURE broadcast without a valid run_id — ignored")
            return
        }

        val serviceIntent = Intent(context, DebugCaptureService::class.java)
            .putExtra(DebugCaptureService.EXTRA_RUN_ID, runId)
        for (extra in listOf(
            DebugCaptureService.EXTRA_IMAGE,
            DebugCaptureService.EXTRA_AUDIO,
            DebugCaptureService.EXTRA_TRANSCRIPT,
            DebugCaptureService.EXTRA_TEXT,
            DebugCaptureService.EXTRA_MODEL,
            DebugCaptureService.EXTRA_TAGS,
            DebugCaptureService.EXTRA_MARKERS,
        )) {
            intent.getStringExtra(extra)?.let { serviceIntent.putExtra(extra, it) }
        }
        if (intent.getBooleanExtra(DebugCaptureService.EXTRA_CLEAR_CACHE, false)) {
            serviceIntent.putExtra(DebugCaptureService.EXTRA_CLEAR_CACHE, true)
        }

        // startForegroundService from a BroadcastReceiver is allowed on
        // Android 12+ in the harness conditions (app foreground, active
        // AccessibilityService session, ...). If the platform refuses
        // it as a background start, fall back to startService and log
        // honestly which path fired; if both fail the runner times out
        // on the missing result instead of hanging silently.
        val foregroundStarted = runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }
        foregroundStarted.onFailure { err ->
            Log.w(TAG, "startForegroundService refused for $runId (${err.message}) — falling back to startService")
            runCatching { context.startService(serviceIntent) }
                .onFailure { fallbackErr ->
                    Log.e(TAG, "startService fallback also failed for $runId — no harness run will occur", fallbackErr)
                }
        }
        Log.i(
            TAG,
            "handed off run $runId to DebugCaptureService " +
                "(${if (foregroundStarted.isSuccess) "startForegroundService" else "startService fallback"})",
        )
    }

    companion object {
        private const val TAG = "DebugCaptureReceiver"
    }
}