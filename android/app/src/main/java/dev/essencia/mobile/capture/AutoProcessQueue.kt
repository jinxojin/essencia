package dev.essencia.mobile.capture

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Persistent FIFO queue for automatic on-device processing (ADR-0010).
 * Ids are enqueued the moment a capture completes and drained
 * sequentially while the app is in the foreground; the queue survives
 * process death in plain SharedPreferences (capture ids are not
 * secrets). The pure encode/decode/list helpers are unit-tested.
 *
 * Every read-modify-write (enqueue/remove) and every read (peek/
 * pending) runs under the object monitor: capture saves arrive from
 * several threads (screenshot service, share intake, processor), and
 * an unsynchronized read-then-write could drop a concurrent enqueue
 * or resurrect a removed id. The [version] signal is bumped with the
 * atomic `StateFlow.update` CAS, never a non-atomic `value += 1`.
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

    /**
     * Queue-payload storage seam. The `SharedPreferences` backed
     * implementation lives behind [storageFor]; the unit tests drive
     * the synchronized helpers against an in-memory fake so the
     * concurrent enqueue/remove behaviour is testable without
     * Android classes.
     */
    internal interface QueueStorage {
        fun read(): String?

        fun write(raw: String)
    }

    /** Automatic processing is on unless the user turned it off. */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    fun enqueue(context: Context, captureId: String) =
        enqueueVia(storageFor(context), captureId)

    @Synchronized
    internal fun enqueueVia(storage: QueueStorage, captureId: String) {
        val queue = decode(storage.read()).toMutableList()
        enqueueTo(queue, captureId)
        storage.write(encode(queue))
        version.update { it + 1 }
    }

    fun peek(context: Context): String? = peekVia(storageFor(context))

    @Synchronized
    internal fun peekVia(storage: QueueStorage): String? =
        decode(storage.read()).firstOrNull()

    /** Atomically pop the head capture id before native inference starts
     *  so a native crash or OOM mid-run cannot re-trigger a boot loop. */
    fun claimNext(context: Context): String? = claimNextVia(storageFor(context))

    @Synchronized
    internal fun claimNextVia(storage: QueueStorage): String? {
        val queue = decode(storage.read()).toMutableList()
        val head = queue.removeFirstOrNull() ?: return null
        storage.write(encode(queue))
        return head
    }

    fun remove(context: Context, captureId: String) =
        removeVia(storageFor(context), captureId)

    @Synchronized
    internal fun removeVia(storage: QueueStorage, captureId: String) {
        val queue = decode(storage.read()).toMutableList()
        queue.remove(captureId)
        storage.write(encode(queue))
    }

    fun pending(context: Context): List<String> = pendingVia(storageFor(context))

    @Synchronized
    internal fun pendingVia(storage: QueueStorage): List<String> = decode(storage.read())

    internal fun storageFor(context: Context): QueueStorage {
        val store = prefs(context)
        return object : QueueStorage {
            override fun read(): String? = store.getString(KEY_QUEUE, null)

            override fun write(raw: String) {
                store.edit().putString(KEY_QUEUE, raw).commit()
            }
        }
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
