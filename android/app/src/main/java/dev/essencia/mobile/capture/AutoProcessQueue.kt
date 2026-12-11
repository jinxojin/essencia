package dev.essencia.mobile.capture

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Persistent FIFO queue for automatic on-device processing (ADR-0010).
 * Ids are enqueued the moment a capture completes and drained
 * sequentially while the app is in the foreground; the queue survives
 * process death in plain SharedPreferences (capture ids are not
 * secrets). The pure encode/decode/list helpers are unit-tested.
 */
object AutoProcessQueue {

    private const val PREFS_NAME = "essencia_autoprocess"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_QUEUE = "queue"

    /**
     * In-process enqueue signal: bumped on every [enqueue] so a
     * foreground HomeScreen can refresh + drain captures saved by
     * other components (screenshot service, share intake) without
     * polling. Removals do not bump (the processor drives draining).
     */
    val version = MutableStateFlow(0)

    /** Automatic processing is on unless the user turned it off. */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    fun enqueue(context: Context, captureId: String) {
        val queue = decode(prefs(context).getString(KEY_QUEUE, null)).toMutableList()
        enqueueTo(queue, captureId)
        save(context, queue)
        version.value += 1
    }

    fun peek(context: Context): String? =
        decode(prefs(context).getString(KEY_QUEUE, null)).firstOrNull()

    fun remove(context: Context, captureId: String) {
        val queue = decode(prefs(context).getString(KEY_QUEUE, null)).toMutableList()
        queue.remove(captureId)
        save(context, queue)
    }

    fun pending(context: Context): List<String> =
        decode(prefs(context).getString(KEY_QUEUE, null))

    private fun save(context: Context, queue: List<String>) {
        prefs(context).edit().putString(KEY_QUEUE, encode(queue)).commit()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun encode(queue: List<String>): String = queue.joinToString("\n")

    internal fun decode(raw: String?): List<String> =
        raw?.split("\n")?.filter { it.isNotBlank() } ?: emptyList()

    internal fun enqueueTo(queue: MutableList<String>, captureId: String) {
        if (captureId.isNotBlank() && !queue.contains(captureId)) {
            queue.add(captureId)
        }
    }
}
