package dev.essencia.mobile.widget

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.R
import dev.essencia.mobile.capture.MeetingRecorderController
import dev.essencia.mobile.capture.MeetingRecorderService
import dev.essencia.mobile.capture.formatMeetingTimestamp
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon

/**
 * Pure Meeting widget state (ADR-0111 fast entry), split from the
 * RemoteViews plumbing so JVM tests pin the rendering rules without
 * Robolectric:
 *
 * - idle: TAPE dot title, twin-reel emblem, one Record pill;
 * - recording: Signal Red dot, live 24sp Doto timer readout, combined
 *   status/marker dot strip, subtle twin-reel emblem, and Highlight /
 *   Pause / Stop glyph pills;
 * - paused: muted dot, frozen muted timer readout, PAUSED / PAUSED · N
 *   MARKS strip, muted highlight pill when already marked at the current
 *   second, and the toggle glyph flips to Play (Resume).
 */
internal data class MeetingWidgetState(
    val active: Boolean,
    val paused: Boolean,
    val elapsedMs: Long,
    val markerCount: Int,
    val alreadyMarkedAtCurrentSecond: Boolean = false,
) {
    /** The dot stays visible for any active session (red live, muted paused). */
    val showsStatusDot: Boolean get() = active

    /** The Signal Red dot lights for live recording only — never paused. */
    val showsRecordingDot: Boolean get() = active && !paused

    /** The timer readout renders live while recording; paused freezes it. */
    val showsLiveTimer: Boolean get() = active && !paused

    val showsPausedTimer: Boolean get() = active && paused

    val showsMarkerCount: Boolean get() = active && markerCount > 0

    /** Pause while recording, Resume while paused. */
    val toggleLabel: String get() = if (paused) "Resume" else "Pause"

    /** The toggle pill shows the Play glyph while paused. */
    val showsPlayIcon: Boolean get() = paused
}

/** Snapshot the live session for [MeetingWidgetProvider]. */
internal fun meetingWidgetState(
    active: Boolean,
    paused: Boolean,
    elapsedMs: Long,
    markerCount: Int,
    alreadyMarkedAtCurrentSecond: Boolean = false,
): MeetingWidgetState = MeetingWidgetState(
    active = active,
    paused = paused,
    elapsedMs = elapsedMs,
    markerCount = markerCount,
    alreadyMarkedAtCurrentSecond = alreadyMarkedAtCurrentSecond,
)

/** Combined status/marker label rendered in Doto under the timer.
 *  Pure — unit-tested. */
internal fun meetingWidgetStatusLabel(paused: Boolean, markerCount: Int): String = when {
    paused && markerCount <= 0 -> "PAUSED"
    paused && markerCount == 1 -> "PAUSED · 1 MARK"
    paused -> "PAUSED · $markerCount MARKS"
    markerCount == 1 -> "1 MARK"
    markerCount > 1 -> "$markerCount MARKS"
    else -> "REC"
}

/** Active/paused twin-reel tint resource (ADR-0097): primary ink while
 *  recording, muted ink while paused (avoids double-dimming with XML alpha). */
internal fun meetingWidgetReelsColorRes(paused: Boolean): Int =
    if (paused) R.color.widget_muted else R.color.widget_title

/** Active dot color resource (ADR-0097): Signal Red while live,
 *  muted ink while paused. */
internal fun meetingWidgetDotColorRes(paused: Boolean): Int =
    if (paused) R.color.widget_muted else R.color.widget_due_error

/** Highlight pill tint resource (ADR-0097): muted ink when paused
 *  on an already-marked second, primary voice icon ink otherwise. */
internal fun meetingWidgetHighlightColorRes(
    paused: Boolean,
    alreadyMarkedAtCurrentSecond: Boolean,
): Int = if (paused && alreadyMarkedAtCurrentSecond) {
    R.color.widget_muted
} else {
    R.color.widget_voice_icon
}

/** Status strip color resource (ADR-0097): Essential Yellow accent when
 *  actively recording with markers, muted ink otherwise. */
internal fun meetingWidgetStatusColorRes(paused: Boolean, markerCount: Int): Int =
    if (!paused && markerCount > 0) R.color.widget_marker_accent else R.color.widget_muted

/** Timer bitmap color resource (ADR-0097): primary ink while recording,
 *  muted ink while paused. */
internal fun meetingWidgetTimerColorRes(paused: Boolean): Int =
    if (paused) R.color.widget_muted else R.color.widget_title

/** The timer readout text: tabular `MM:SS`, nothing else. */
internal fun meetingTimerLabel(elapsedMs: Long): String = formatMeetingTimestamp(elapsedMs)

/**
 * Widget glyphs that follow the saved icon pack (2026-12-29 polish):
 * Classic keeps the solid silhouettes, Dot Matrix gets the dot twins,
 * and Play/Pause route through [EssenciaIcons]. Pure — unit-tested.
 */
internal enum class MeetingWidgetGlyph {
    Reels,
    Mark,
    Stop,
    Pause,
    Play,
}

/** Pack -> widget glyph resource. The dot twins live in the `widget_*`
 *  drawable namespace (never `ic_*`), preserving `ArchitectureRulesTest`. */
internal fun meetingWidgetGlyphResource(pack: EssenciaIconPack, glyph: MeetingWidgetGlyph): Int =
    when (glyph) {
        MeetingWidgetGlyph.Reels ->
            if (pack == EssenciaIconPack.DotMatrix) {
                R.drawable.widget_tape_reels_dot
            } else {
                R.drawable.widget_tape_reels
            }
        MeetingWidgetGlyph.Mark ->
            if (pack == EssenciaIconPack.DotMatrix) {
                R.drawable.widget_meeting_mark_dot
            } else {
                R.drawable.widget_meeting_mark
            }
        MeetingWidgetGlyph.Stop ->
            if (pack == EssenciaIconPack.DotMatrix) {
                R.drawable.widget_meeting_stop_dot
            } else {
                R.drawable.widget_meeting_stop
            }
        MeetingWidgetGlyph.Pause -> EssenciaIcons.resource(pack, UiIcon.Pause)
        MeetingWidgetGlyph.Play -> EssenciaIcons.resource(pack, UiIcon.Play)
    }

/**
 * The 1 Hz timer tick gate: tick only while a session records, a widget
 * is placed, and the screen is interactive. Pure — unit-tested.
 */
internal fun meetingWidgetTickAllowed(
    active: Boolean,
    paused: Boolean,
    hasPlacedWidgets: Boolean,
    screenInteractive: Boolean,
): Boolean = active && !paused && hasPlacedWidgets && screenInteractive

/** Widget Record-tap routing (ADR-0111 fast entry): mic grant check is
 *  unconditional on all supported API levels (minSdk 31). */
internal fun meetingWidgetRecordStartsDirectly(micGranted: Boolean): Boolean = micGranted

/** Asks the system to re-run [MeetingWidgetProvider.onUpdate] for every
 *  placed widget, and exposes lightweight helpers for the 1 Hz partial
 *  timer tick. */
object MeetingWidgetRefresher {
    fun hasPlacedWidgets(context: Context): Boolean {
        val manager = AppWidgetManager.getInstance(context)
        return manager.getAppWidgetIds(
            ComponentName(context, MeetingWidgetProvider::class.java),
        ).isNotEmpty()
    }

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

    /** Partial 1 Hz update: swaps only `widget_meeting_timer_image`,
     *  its color resource tint, and its content description without
     *  re-inflating the widget card. */
    fun tickTimer(context: Context, elapsedMs: Long) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(
            ComponentName(context, MeetingWidgetProvider::class.java),
        )
        if (ids.isEmpty()) return
        val partial = RemoteViews(context.packageName, R.layout.widget_meeting)
        setMeetingTimerReadout(partial, context, elapsedMs, paused = false)
        ids.forEach { id -> manager.partiallyUpdateAppWidget(id, partial) }
    }
}

/**
 * Refresh every Meeting surface after one session-state transition:
 * the homescreen widget and the Quick Settings tile.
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
 * Thread-safe 1 Hz timer tick (2026-12-29 polish): re-renders only the
 * timer readout through [MeetingWidgetRefresher.tickTimer] while a
 * session records, a widget is placed, and the screen is interactive.
 * Self-cancels when the gate fails; [stop] is idempotent across pause,
 * stop, discard, unexpected stop, and onDestroy.
 */
object MeetingWidgetTicker {
    private const val TICK_MS = 1_000L

    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var scheduled = false

    private val tick = object : Runnable {
        override fun run() {
            val context = synchronized(lock) {
                if (!scheduled) return@run
                appContext
            } ?: return
            val interactive = runCatching {
                context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
            }.getOrDefault(true)
            val allowed = meetingWidgetTickAllowed(
                active = MeetingRecorderService.isSessionActive(),
                paused = MeetingRecorderService.isPaused(),
                hasPlacedWidgets = MeetingWidgetRefresher.hasPlacedWidgets(context),
                screenInteractive = interactive,
            )
            if (!allowed) {
                stop()
                return
            }
            MeetingWidgetRefresher.tickTimer(context, MeetingRecorderService.elapsedMs())
            synchronized(lock) {
                if (scheduled) {
                    handler.postDelayed(this, TICK_MS)
                }
            }
        }
    }

    /** Start the tick (idempotent, thread-safe). */
    fun start(context: Context) {
        synchronized(lock) {
            if (scheduled) return
            appContext = context.applicationContext
            scheduled = true
            handler.postDelayed(tick, TICK_MS)
        }
    }

    /** Cancel the tick and clear the context (idempotent, thread-safe). */
    fun stop() {
        synchronized(lock) {
            scheduled = false
            appContext = null
            handler.removeCallbacks(tick)
        }
    }
}

/** Render the 24sp Doto timer readout and resource tint into [views]. */
internal fun setMeetingTimerReadout(
    views: RemoteViews,
    context: Context,
    elapsedMs: Long,
    paused: Boolean,
) {
    val label = meetingTimerLabel(elapsedMs)
    val contentDesc = if (paused) "$label, Paused" else label
    val tintRes = meetingWidgetTimerColorRes(paused)
    val bitmap = WidgetDotTextRenderer.render(
        context = context,
        text = label,
        textSizeSp = 24f,
        maxWidthDp = 120f,
    )
    if (bitmap == null) {
        views.setTextViewText(R.id.widget_meeting_timer, label)
        views.setColor(R.id.widget_meeting_timer, "setTextColor", tintRes)
        views.setContentDescription(R.id.widget_meeting_timer, contentDesc)
        views.setViewVisibility(R.id.widget_meeting_timer, View.VISIBLE)
        views.setViewVisibility(R.id.widget_meeting_timer_image, View.GONE)
    } else {
        views.setImageViewBitmap(R.id.widget_meeting_timer_image, bitmap)
        views.setColorStateList(
            R.id.widget_meeting_timer_image,
            "setImageTintList",
            tintRes,
        )
        views.setContentDescription(R.id.widget_meeting_timer_image, contentDesc)
        views.setViewVisibility(R.id.widget_meeting_timer_image, View.VISIBLE)
        views.setViewVisibility(R.id.widget_meeting_timer, View.GONE)
    }
}

/**
 * 2x2 homescreen widget for Tape Mode (ADR-0111 fast entry, ADR-0097):
 * idle TAPE dot title + centered 72x32 pack-aware twin-reel emblem +
 * RECORD dot pill, morphing while active to a live Signal Red dot, 24sp
 * Doto timer readout, combined status/marker dot strip, and
 * pack-consistent Add marker / Pause / Stop glyph pills. Every tint is
 * recorded as a color resource id (no baked ARGB).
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
            alreadyMarkedAtCurrentSecond = MeetingRecorderService.isCurrentSecondMarked(),
        )
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, widgetViews(context, state))
        }
    }

    private fun widgetViews(context: Context, state: MeetingWidgetState): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_meeting)
        val pack = EssenciaIcons.savedIconPack(context)
        if (state.active) {
            views.setViewVisibility(R.id.widget_meeting_idle, View.GONE)
            views.setViewVisibility(R.id.widget_meeting_actions, View.VISIBLE)
            views.setViewVisibility(R.id.widget_meeting_dot, View.VISIBLE)
            views.setColorStateList(
                R.id.widget_meeting_dot,
                "setImageTintList",
                meetingWidgetDotColorRes(state.paused),
            )
            setMeetingTimerReadout(views, context, state.elapsedMs, state.paused)

            val statusText = meetingWidgetStatusLabel(state.paused, state.markerCount)
            val statusTint = meetingWidgetStatusColorRes(state.paused, state.markerCount)
            val statusBitmap = WidgetDotTextRenderer.render(
                context = context,
                text = statusText,
                textSizeSp = 11.5f,
                maxWidthDp = 124f,
            )
            if (statusBitmap == null) {
                views.setTextViewText(R.id.widget_meeting_status, statusText)
                views.setColor(R.id.widget_meeting_status, "setTextColor", statusTint)
                views.setViewVisibility(R.id.widget_meeting_status, View.VISIBLE)
                views.setViewVisibility(R.id.widget_meeting_status_image, View.GONE)
            } else {
                views.setImageViewBitmap(R.id.widget_meeting_status_image, statusBitmap)
                views.setColorStateList(
                    R.id.widget_meeting_status_image,
                    "setImageTintList",
                    statusTint,
                )
                views.setContentDescription(R.id.widget_meeting_status_image, statusText)
                views.setViewVisibility(R.id.widget_meeting_status_image, View.VISIBLE)
                views.setViewVisibility(R.id.widget_meeting_status, View.GONE)
            }

            views.setImageViewResource(
                R.id.widget_meeting_active_reels,
                meetingWidgetGlyphResource(pack, MeetingWidgetGlyph.Reels),
            )
            views.setColorStateList(
                R.id.widget_meeting_active_reels,
                "setImageTintList",
                meetingWidgetReelsColorRes(state.paused),
            )

            views.setImageViewResource(
                R.id.widget_meeting_highlight_icon,
                meetingWidgetGlyphResource(pack, MeetingWidgetGlyph.Mark),
            )
            views.setColorStateList(
                R.id.widget_meeting_highlight_icon,
                "setImageTintList",
                meetingWidgetHighlightColorRes(
                    paused = state.paused,
                    alreadyMarkedAtCurrentSecond = state.alreadyMarkedAtCurrentSecond,
                ),
            )
            views.setImageViewResource(
                R.id.widget_meeting_toggle_icon,
                meetingWidgetGlyphResource(
                    pack,
                    if (state.paused) MeetingWidgetGlyph.Play else MeetingWidgetGlyph.Pause,
                ),
            )
            views.setImageViewResource(
                R.id.widget_meeting_stop_icon,
                meetingWidgetGlyphResource(pack, MeetingWidgetGlyph.Stop),
            )
            views.setContentDescription(R.id.widget_meeting_toggle, state.toggleLabel)
        } else {
            views.setViewVisibility(R.id.widget_meeting_idle, View.VISIBLE)
            views.setViewVisibility(R.id.widget_meeting_actions, View.GONE)
            val tapeLabel = context.getString(R.string.widget_meeting_label)
            val titleBitmap = WidgetDotTextRenderer.render(
                context = context,
                text = tapeLabel,
                textSizeSp = 17f,
                maxWidthDp = 120f,
            )
            if (titleBitmap == null) {
                views.setTextViewText(R.id.widget_meeting_title, tapeLabel)
                views.setViewVisibility(R.id.widget_meeting_title, View.VISIBLE)
                views.setViewVisibility(R.id.widget_meeting_title_image, View.GONE)
            } else {
                views.setImageViewBitmap(R.id.widget_meeting_title_image, titleBitmap)
                views.setColorStateList(
                    R.id.widget_meeting_title_image,
                    "setImageTintList",
                    R.color.widget_title,
                )
                views.setViewVisibility(R.id.widget_meeting_title_image, View.VISIBLE)
                views.setViewVisibility(R.id.widget_meeting_title, View.GONE)
            }

            views.setImageViewResource(
                R.id.widget_meeting_reels,
                meetingWidgetGlyphResource(pack, MeetingWidgetGlyph.Reels),
            )
            views.setColorStateList(
                R.id.widget_meeting_reels,
                "setImageTintList",
                R.color.widget_title,
            )

            val recordBitmap = WidgetDotTextRenderer.render(
                context = context,
                text = context.getString(R.string.widget_meeting_record_desc),
                textSizeSp = 13.5f,
                maxWidthDp = 96f,
            )
            if (recordBitmap == null) {
                views.setViewVisibility(R.id.widget_meeting_record_text, View.VISIBLE)
                views.setViewVisibility(R.id.widget_meeting_record_label, View.GONE)
            } else {
                views.setImageViewBitmap(R.id.widget_meeting_record_label, recordBitmap)
                views.setColorStateList(
                    R.id.widget_meeting_record_label,
                    "setImageTintList",
                    R.color.widget_voice_icon,
                )
                views.setViewVisibility(R.id.widget_meeting_record_label, View.VISIBLE)
                views.setViewVisibility(R.id.widget_meeting_record_text, View.GONE)
            }
        }
        views.setOnClickPendingIntent(
            R.id.widget_meeting_header,
            if (state.active) openMeetingIntent(context) else recordIntent(context),
        )
        views.setOnClickPendingIntent(
            R.id.widget_meeting_status_image,
            openMeetingIntent(context),
        )
        views.setOnClickPendingIntent(
            R.id.widget_meeting_active_reels,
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
        return PendingIntent.getActivity(
            context,
            0,
            Intent(context, EssenciaActivity::class.java).apply {
                putExtra(EssenciaActivity.EXTRA_MODE, EssenciaActivity.MODE_MEETING)
                putExtra(EssenciaActivity.EXTRA_MEETING_AUTOSTART, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun openMeetingIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            4,
            Intent(context, EssenciaActivity::class.java).apply {
                putExtra(EssenciaActivity.EXTRA_MODE, EssenciaActivity.MODE_MEETING)
                putExtra(EssenciaActivity.EXTRA_MEETING_AUTOSTART, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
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
