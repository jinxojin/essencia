package dev.essencia.mobile.home

import android.content.Context
import java.io.File
import java.util.concurrent.Executor

/**
 * Process-scoped LiteRT-LM driver holder (mirrors Rust's ENGINE_CACHE):
 * the single owner of the experimental [LiteRtEngineDriver] instance,
 * shared by the scaffold-owned [CaptureProcessor] and the debug harness
 * (DebugCaptureService) so the two shells never hold two engines at once.
 *
 * Lifecycle rules (every access is serialized under [lock] — create and
 * reuse run on Dispatchers.IO inside processing, and the native close
 * always runs on a worker, never on the main thread):
 * - [acquire] reuses the resident driver while the active bundle path is
 *   unchanged (warm reuse across sequential harness broadcasts); a
 *   switched bundle (built-in <-> imported `.litertlm`) closes the old
 *   engine before loading the new one;
 * - [release]/[releaseNow] are the terminal teardown (engine switch away
 *   from Experimental, idle unload, harness clear_cache): idempotent, a
 *   released holder holds nothing and the next [acquire] re-inits lazily.
 */
internal object LiteRtDriverHolder {

    private val lock = Any()
    private var driver: LiteRtEngineDriver? = null
    private var modelPath: String? = null
    private var preferGpu: Boolean? = null

    /** Lazy driver for [modelFile] — the ACTIVE bundle (built-in Gemma
      * 4 E2B or the selected imported `.litertlm`), resolved by the
      *  caller. Reused while the bundle path is unchanged; a switch
      *  closes the old engine first. The compiled-cache dir is created
      *  eagerly under the application's cacheDir (Engine.initialize()
      *  writes cache files into it) — app context only, so no caller
      *  context is ever retained. Call off the main thread. */
    fun acquire(
        context: Context,
        modelFile: File,
        preferGpu: Boolean = true,
        sessionFactory: LiteRtSessionFactory = AndroidLiteRtSessionFactory(),
    ): LiteRtEngineDriver {
        val activePath = modelFile.absolutePath
        return synchronized(lock) {
            driver?.let { existing ->
                if (!existing.isClosed) {
                    if (modelPath == activePath && this.preferGpu == preferGpu) {
                        return@synchronized existing
                    }
                    existing.close()
                }
            }
            LiteRtEngineDriver(
                modelFile = modelFile,
                cacheDir = File(context.applicationContext.cacheDir, "litert_cache")
                    .apply { mkdirs() },
                sessionFactory = sessionFactory,
                preferGpu = preferGpu,
            ).also {
                driver = it
                modelPath = activePath
                this.preferGpu = preferGpu
            }
        }
    }

    /** Diagnostics read for the one-tap fallback notice: the resident
      *  driver's last engine error, null when none is held. */
    fun lastError(): String? = synchronized(lock) { driver?.lastError }

    /** Cooperative Stop for the resident driver's capture generation
      *  (inspector Stop): flips the driver's cancel flag without detaching
      *  or closing the engine, and is a no-op when nothing is held. */
    fun requestCaptureCancel() {
        synchronized(lock) { driver?.requestCaptureCancel() }
    }

    /** Terminal release (engine switch, idle unload, dispose): detach
      *  under the lock, then close the native engine on [closeExecutor]
      *  — never on the caller's (main) thread. Idempotent. */
    fun release(closeExecutor: Executor) {
        val pending = detach() ?: return
        closeExecutor.execute { pending.close() }
    }

    /** Terminal release closing on the caller's thread — callers must
      *  be off-main (worker/IO). Idempotent. */
    fun releaseNow() {
        detach()?.close()
    }

    /** Detach under the lock without closing; the caller owns the
      *  returned driver's close. */
    private fun detach(): LiteRtEngineDriver? = synchronized(lock) {
        val pending = driver
        driver = null
        modelPath = null
        preferGpu = null
        pending
    }
}