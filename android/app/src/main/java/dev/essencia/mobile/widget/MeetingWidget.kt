package dev.essencia.mobile.widget

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.service.quicksettings.TileService
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.R
import dev.essencia.mobile.capture.MeetingRecorderController
import dev.essencia.mobile.capture.MeetingRecorderService
import dev.essencia.mobile.capture.formatMeetingTimestamp
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon

/**
 * Pure Meeting widget state (ADR-0111 fast entry), split from the
 * RemoteViews plumbing so JVM tests pin the rendering rules without
 * Robolectric:
 *
 * - idle: title + one Record pill;
 * - recording: Signal Red dot, live Chronometer, marker count when above
 *   zero, and Highlight / Pause / Stop icon pills;
 * - paused: no dot, the Chronometer hides for a static frozen timer plus
 *   a "Paused" label, and the toggle icon flips to Play (Resume).
 */
internal data class MeetingWidgetState(
    val active: Boolean,
    val paused: Boolean,
    val elapsedMs: Long,
    val markerCount: Int,
) {
    /** The Signal Red dot lights for live recording only — never paused. */
    val showsRecordingDot: Boolean get() = active && !paused

    /** The Chronometer runs while recording; paused freezes it. */
    val showsLiveTimer: Boolean get() = active && !paused

    val showsPausedTimer: Boolean get() = active && paused

    val showsMarkerCount: Boolean get() = active && markerCount > 0

    /** Pause while recording, Resume while paused. */
    val toggleLabel: String get() = if (paused) "Resume" else "Pause"

    /** The toggle pill shows the Play glyph while paused (2026-12-28
      *  handout): icon-only pills swap Play/Pause, never labels. */
    val showsPlayIcon: Boolean get() = paused
}

/** Snapshot the live session for [MeetingWidgetProvider]. */
internal fun meetingWidgetState(
    active: Boolean,
    paused: Boolean,
    elapsedMs: Long,
    markerCount: Int,
): MeetingWidgetState = MeetingWidgetState(active, paused, elapsedMs, markerCount)

/** Frozen timer line for the paused state: the elapsed time plus the
 *  state word, in one monospace readout. */
internal fun meetingPausedTimerLabel(elapsedMs: Long): String =
    "${formatMeetingTimestamp(elapsedMs)} Paused"

/** Marker count line: plural-aware, empty at zero so the row hides. */
internal fun meetingMarkerCountLabel(markerCount: Int): String = when {
    markerCount <= 0 -> ""
    markerCount == 1 -> "1 marker"
    else -> "$markerCount markers"
}

/** Widget Record-tap routing (ADR-0111 fast entry): with the mic grant
 *  the tap starts the foreground service directly; without it the tap
 *  opens the app, which asks for the permission and then starts the
 *  same session. The grant check is unconditional (minSdk 31): the old
 *  pre-API-31 bypass is dead code and never runs. Pure — unit-tested. */
internal fun meetingWidgetRecordStartsDirectly(micGranted: Boolean): Boolean = micGranted

/** Asks the system to re-run [MeetingWidgetProvider.onUpdate] for every
 *  placed widget. The service calls this on every session-state change. */
object MeetingWidgetRefresher {
    fun refresh(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(
            ComponentName(context, MeetingWidgetProvider::class.java),
        )
        if (ids.isEmpty()) return
        val intent = Intent(context, MeetingWidgetProvider::class.java)
            .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
        context.sendBroadcast(intent)
    }
}

/**
 * Refresh every Meeting surface after one session-state transition:
 * the homescreen widget and the Quick Settings tile (the tile re-reads
 * its active/paused state in `onStartListening`). Both calls are guarded
 * — a missing widget or a rejected tile refresh never breaks the
 * recording.
 */
object MeetingSurfaceRefresher {
    fun refreshAll(context: Context) {
        val appContext = context.applicationContext
        runCatching { MeetingWidgetRefresher.refresh(appContext) }
        runCatching {
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, dev.essencia.mobile.capture.MeetingTileService::class.java),
            )
        }
    }
}

/**
 * 2x2 homescreen widget for Meeting Mode (ADR-0111 fast entry, ADR-0097):
 * an idle Record pill, and while a session runs a live Chronometer, the
 * marker count, and Highlight / Pause / Stop buttons that drive
 * [MeetingRecorderService] directly through PendingIntents. Every color
 * and background comes from resources (`@color/widget_*`,
 * `drawable-night`), so the launcher re-resolves them on a device flip
 * and the provider records no colors at all.
 */
class MeetingWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val state = meetingWidgetState(
            active = MeetingRecorderService.isSessionActive(),
            paused = MeetingRecorderService.isPaused(),
            elapsedMs = MeetingRecorderService.elapsedMs(),
            markerCount = MeetingRecorderService.markerCount(),
        )
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, widgetViews(context, state))
        }
    }

    private fun widgetViews(context: Context, state: MeetingWidgetState): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_meeting)
        if (state.active) {
            views.setViewVisibility(R.id.widget_meeting_idle, View.GONE)
            views.setViewVisibility(R.id.widget_meeting_actions, View.VISIBLE)
            views.setViewVisibility(
                R.id.widget_meeting_dot,
                if (state.showsRecordingDot) View.VISIBLE else View.GONE,
            )
            // Live timer while recording; the hidden chronometer never
            // ticks while paused — the frozen readout below carries it.
            views.setChronometer(
                R.id.widget_meeting_timer,
                MeetingRecorderService.chronometerBaseMs(),
                null,
                state.showsLiveTimer,
            )
            views.setViewVisibility(
                R.id.widget_meeting_timer,
                if (state.showsLiveTimer) View.VISIBLE else View.GONE,
            )
            views.setTextViewText(
                R.id.widget_meeting_paused_timer,
                if (state.showsPausedTimer) {
                    meetingPausedTimerLabel(state.elapsedMs)
                } else {
                    ""
                },
            )
            views.setViewVisibility(
                R.id.widget_meeting_paused_timer,
                if (state.showsPausedTimer) View.VISIBLE else View.GONE,
            )
            views.setTextViewText(
                R.id.widget_meeting_markers,
                meetingMarkerCountLabel(state.markerCount),
            )
            views.setViewVisibility(
                R.id.widget_meeting_markers,
                if (state.showsMarkerCount) View.VISIBLE else View.GONE,
            )
            // Icon-only toggle (2026-12-28 handout): Play while paused,
            // Pause otherwise. Routed through EssenciaIcons.resource —
            // the non-Compose routing point (ArchitectureRulesTest keeps
            // raw icon drawable ids out of this file).
            views.setImageViewResource(
                R.id.widget_meeting_toggle_icon,
                EssenciaIcons.resource(
                    EssenciaIcons.savedIconPack(context),
                    if (state.paused) UiIcon.Play else UiIcon.Pause,
                ),
            )
            views.setContentDescription(R.id.widget_meeting_toggle, state.toggleLabel)
        } else {
            views.setViewVisibility(R.id.widget_meeting_idle, View.VISIBLE)
            views.setViewVisibility(R.id.widget_meeting_actions, View.GONE)
            // Idle stop: the hidden chronometer never ticks behind the
            // Record pill (the launcher keeps the prior view state).
            views.setChronometer(
                R.id.widget_meeting_timer,
                MeetingRecorderService.chronometerBaseMs(),
                null,
                false,
            )
        }
        // Tap-to-open: the marker line and action row open the meeting
        // sheet (autostart off — a live session just reopens). The header
        // follows the session state: with a live session it reopens the
        // sheet; idle it starts recording directly, like the Record pill.
        views.setOnClickPendingIntent(
            R.id.widget_meeting_header,
            if (state.active) openMeetingIntent(context) else recordIntent(context),
        )
        views.setOnClickPendingIntent(
            R.id.widget_meeting_markers,
            openMeetingIntent(context),
        )
        views.setOnClickPendingIntent(
            R.id.widget_meeting_actions,
            openMeetingIntent(context),
        )
        views.setOnClickPendingIntent(
            R.id.widget_meeting_record,
            recordIntent(context),
        )
        views.setOnClickPendingIntent(
            R.id.widget_meeting_highlight,
            serviceIntent(
                context,
                MeetingRecorderService.ACTION_ADD_MARKER,
                1,
                MeetingRecorderService.EXTRA_LABEL to
                    MeetingRecorderService.MEETING_MARKER_LABEL,
                MeetingRecorderService.EXTRA_HAPTIC to true,
            ),
        )
        views.setOnClickPendingIntent(
            R.id.widget_meeting_toggle,
            serviceIntent(
                context,
                if (state.paused) {
                    MeetingRecorderService.ACTION_RESUME
                } else {
                    MeetingRecorderService.ACTION_PAUSE
                },
                2,
            ),
        )
        views.setOnClickPendingIntent(
            R.id.widget_meeting_stop,
            serviceIntent(context, MeetingRecorderService.ACTION_STOP_AND_SAVE, 3),
        )
        return views
    }

    /**
     * Idle Record pill. With the mic grant the tap starts the foreground
     * service directly; without it the tap opens the app, which asks for
     * the permission and then starts the same session. The grant check
     * runs unconditionally (minSdk 31): a pre-API-31 bypass would hand
     * the service start without the mic grant the service needs.
     */
    private fun recordIntent(context: Context): PendingIntent {
        val granted = meetingWidgetRecordStartsDirectly(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED,
        )
        if (granted) {
            return PendingIntent.getForegroundService(
                context,
                0,
                Intent(context, MeetingRecorderService::class.java)
                    .setAction(MeetingRecorderService.ACTION_START),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        // Launch from the widget (no trampoline): the system morphs the
        // app open from this widget's own bounds, as NextTaskWidget does.
        return PendingIntent.getActivity(
            context,
            0,
            Intent(context, EssenciaActivity::class.java).apply {
                putExtra(EssenciaActivity.EXTRA_MODE, EssenciaActivity.MODE_MEETING)
                putExtra(EssenciaActivity.EXTRA_MEETING_AUTOSTART, true)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /**
     * Tap-to-open intent for the active widget surface: opens the app
     * onto the meeting sheet with autostart off, so a live session just
     * reopens and an empty sheet never starts a second session behind
     * the user's back.
     */
    private fun openMeetingIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            4,
            Intent(context, EssenciaActivity::class.java).apply {
                putExtra(EssenciaActivity.EXTRA_MODE, EssenciaActivity.MODE_MEETING)
                putExtra(EssenciaActivity.EXTRA_MEETING_AUTOSTART, false)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun serviceIntent(
        context: Context,
        action: String,
        requestCode: Int,
        vararg extras: Pair<String, Any>,
    ): PendingIntent {
        val intent = Intent(context, MeetingRecorderService::class.java).setAction(action)
        extras.forEach { (key, value) -> MeetingRecorderController.putExtraTyped(intent, key, value) }
        return PendingIntent.getService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
