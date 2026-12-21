package dev.essencia.mobile.debug

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.home.LiteRtEngineDriver
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.LiteRtImport
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.engineForModelFile
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.EngineConfigFfi
import uniffi.essencia_mobile.ProcessCaptureRequestFfi
import uniffi.essencia_mobile.clearPrefixCache
import uniffi.essencia_mobile.lastDebugRunTelemetry
import uniffi.essencia_mobile.newTransportHandle
import uniffi.essencia_mobile.resetDebugRunTelemetry
import uniffi.essencia_mobile.setPrefixCacheDir

/**
 * Debug-only serial execution host for the automated capture harness
 * (tools/device_bench).
 *
 * The DEBUG_CAPTURE BroadcastReceiver only validates its extras and
 * hands the intent here — inference never runs inside `onReceive`, so
 * the Android ~60s `goAsync()` broadcast deadline can never ANR the
 * process on dense cold vision+LLM cases. Queued intents run strictly
 * sequentially behind [runMutex] (FIFO), so back-to-back broadcasts
 * (cold→warm pairs) never run two llama.cpp inferences concurrently
 * and prefix-cache ordering is preserved.
 *
 * Each run goes through the REAL pipeline: the scaffold-owned
 * [CaptureProcessor.resolveSelection] plus the shared
 * `TransportHandle.processAndApplyCapture` (llama.cpp, Stable) or
 * `processAndApplyCaptureWithDriver` (LiteRT-LM, Experimental) — zero
 * duplicated extraction logic. The engine is resolved through the
 * single top-level [engineForModelFile] routing helper from the
 * persisted engine config ([dev.essencia.mobile.models.EngineConfigStore])
 * plus the optional `model` extra (catalog GGUF id, [LiteRtPreset.ID],
 * or an installed `.litertlm` bundle name under `models/litert/`).
 * Results are written atomically under
 * `<filesDir>/debug_harness/results/<run_id>.json` with real telemetry
 * from `lastDebugRunTelemetry()` (never fabricated values), then the
 * temporary capture and blob files are permanently deleted so sweeps
 * never pollute the user's Library.
 *
 * The service re-asserts a minimal low-importance foreground
 * notification on every start (dataSync type, matching the main
 * manifest's FOREGROUND_SERVICE_DATA_SYNC permission) and stops itself
 * once the queue drains. Registered strictly from
 * `src/debug/AndroidManifest.xml` — release builds carry no such
 * surface.
 */
class DebugCaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Queued + in-flight run count; the last one to finish stops us.
    private val pending = AtomicInteger(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Debug harness",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must reach the foreground state promptly after
        // startForegroundService, for every start command (the
        // foreground notification is exempt from POST_NOTIFICATIONS,
        // so an ungranted permission only hides it — never fails us).
        runCatching {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        }.onFailure { Log.e(TAG, "debug harness startForeground failed", it) }

        if (intent == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val runId = intent.getStringExtra(EXTRA_RUN_ID)
            ?.trim()
            ?.takeIf { id -> id.isNotEmpty() && id.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' || c == '.' } }
        if (runId == null) {
            // Without a run id the result has nowhere honest to land.
            Log.w(TAG, "DEBUG_CAPTURE intent without a valid run_id — ignored")
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        pending.incrementAndGet()
        scope.launch {
            try {
                runMutex.withLock {
                    runCase(applicationContext, intent, runId)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "debug harness run $runId failed", t)
                // A failing result write (e.g. an unwritable results dir)
                // must never turn into an uncaught FATAL EXCEPTION.
                runCatching { writeResult(applicationContext, runId, errorResult(runId, t.message ?: t.toString())) }
                    .onFailure { Log.e(TAG, "failed to write error result for $runId", it) }
            } finally {
                if (pending.decrementAndGet() == 0) {
                    // Only this start may stop the service; a newer
                    // queued start keeps it alive (stopSelfResult is
                    // a no-op once a newer startId exists).
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Only reached when the queue has drained (or the system kills
        // us); cancel any stragglers. The process-scoped LiteRT-LM
        // driver deliberately stays warm (companion object) so
        // sequential broadcasts keep Gemma 4 E2B resident between
        // stopSelfResult() restarts — it is released on clear_cache,
        // engine switch, or process kill (am force-stop).
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runCase(context: Context, intent: Intent, runId: String) {
        // PID continuity log: sequential broadcasts (cold→warm pairs) run
        // in one process unless the OS kills it between cases, so
        // logcat shows the pid per case — a "warm" case hitting the disk
        // tier is then distinguishable as an LMKD kill/restart (pid
        // changed) vs an in-app unload bug (pid identical).
        Log.i(TAG, "run $runId start pid=${android.os.Process.myPid()}")
        // App-owned internal storage: shell-owned external dirs give the
        // app UID EACCES on `adb push`ed fixtures, so everything lives
        // under filesDir/debug_harness and is transferred with run-as.
        val harnessDir = File(context.filesDir, HARNESS_DIR)
        val fixturesDir = File(harnessDir, "fixtures")
        val externalFixturesDir = context.getExternalFilesDir(null)
            ?.let { File(it, HARNESS_DIR) }
            ?.let { File(it, "fixtures") }
        val identity = DeviceIdentityStore(context).load()
            ?: throw IllegalStateException(
                "device identity missing — open the app once before running the harness",
            )
        val dbPath = File(context.filesDir, "essencia.db").absolutePath
        val core = CoreHandle.open(dbPath, identity.deviceId, identity.vaultKeyBase64)
        val transport = newTransportHandle(core, identity.endpointSecretBase64)
        var captureId: String? = null
        var blobHashes = listOf<String>()
        try {
            val imagePath = resolveInput(intent.getStringExtra(EXTRA_IMAGE), fixturesDir, externalFixturesDir, "image")
            val audioPath = resolveInput(intent.getStringExtra(EXTRA_AUDIO), fixturesDir, externalFixturesDir, "audio")
            val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
            val modelOverride = intent.getStringExtra(EXTRA_MODEL)?.trim()?.takeIf { it.isNotEmpty() }
            val clearCache = intent.getBooleanExtra(EXTRA_CLEAR_CACHE, false)

            // Real selection logic (CPU gate, bench threads, engine
            // config, reasoning gate) from the scaffold-owned processor;
            // the request/apply step below is the same shared pipeline
            // body `CaptureProcessor.processNote` calls.
            var notes: List<CaptureFfi> = emptyList()
            val processor = CaptureProcessor(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                context = context,
                getHandle = { core },
                getTransport = { transport },
                getNotes = { notes },
                setNotes = { notes = it },
            )
            val selection = processor.resolveSelection()

            // Optional model override: a ModelCatalog GGUF id (file
            // installed under filesDir/models/, size-checked — mirrors
            // ModelRegistry.resolvedModelPath's catalog branch), the
            // built-in LiteRtPreset.ID, or an installed `.litertlm`
            // bundle name under models/litert/. An unknown GGUF id is
            // reported honestly and the active selection stays in force;
            // a requested LiteRT-LM override whose bundle is missing is
            // an honest error (throws below), never a silent downgrade.
            val modelsDir = File(context.filesDir, "models")
            var textModelPath = selection.textModelPath
            var speechModelPath = selection.speechModelPath
            var visionProjectorPath = selection.visionProjectorPath
            var overrideResolved = false
            var overrideRoutingName: String? = null
            var overrideLiteRtBundle: File? = null
            var overrideRequestedLiteRt = false
            if (modelOverride != null) {
                val catalog = ModelCatalog.modelById(modelOverride)
                val file = catalog?.let {
                    File(ModelRegistry(context).modelsDir(), it.fileName)
                }
                if (catalog != null && file != null && file.isFile &&
                    file.length() == catalog.sizeBytes
                ) {
                    when (catalog.task) {
                        ModelTask.TEXT -> textModelPath = file.absolutePath
                        ModelTask.SPEECH -> speechModelPath = file.absolutePath
                        ModelTask.VISION -> visionProjectorPath = file.absolutePath
                    }
                    overrideResolved = true
                    overrideRoutingName = catalog.fileName
                } else if (LiteRtImport.sanitizeActivePresetId(modelOverride) == modelOverride) {
                    // Requested LiteRT-LM override: the built-in Gemma
                    // 4 E2B id or a strictly-named installed bundle.
                    // sanitizeActivePresetId falls back to the built-in
                    // id for anything that is not a bare .litertlm name,
                    // so typos (e.g. "typo-gguf") never enter this
                    // branch and never masquerade as custom bundles.
                    val resolution = resolveLiteRtOverride(modelsDir, modelOverride)
                    overrideRequestedLiteRt = true
                    overrideRoutingName = resolution.routingName
                    val bundle = resolution.bundle
                    if (bundle != null) {
                        overrideLiteRtBundle = bundle
                        overrideResolved = true
                    } else {
                        // A requested-but-missing bundle is an honest
                        // error (ok=false JSON via the onStartCommand
                        // guard) — never a silent fallback to the
                        // persisted preset or llama.cpp.
                        throw IllegalStateException(
                            if (modelOverride == LiteRtPreset.ID) {
                                "Gemma 4 E2B (Experimental) is not downloaded — " +
                                    "download it in Settings > Local Models first"
                            } else {
                                "the requested LiteRT-LM bundle '$modelOverride' is missing — " +
                                    "install it under models/litert/"
                            },
                        )
                    }
                }
            }

            // Engine routing — single source of truth: the top-level
            // engineForModelFile(fileName) helper decides from the ACTIVE
            // model file name (never a duplicated extension check). No
            // override: the persisted engine config resolves its bundle
            // (built-in preset id -> pinned file name, imported bundle ->
            // its file name); the llama.cpp branch routes from the
            // resolved text model's file name.
            val routingFileName = when {
                overrideRoutingName != null -> overrideRoutingName
                selection.engineConfig.engine == InferenceEngine.LITERT_EXPERIMENTAL ->
                    if (selection.engineConfig.activeLiteRtPresetId == LiteRtPreset.ID) {
                        LiteRtPreset.FILE_NAME
                    } else {
                        selection.engineConfig.activeLiteRtPresetId
                    }
                else -> File(selection.textModelPath).name
            }
            val engine = engineForModelFile(routingFileName)
            Log.i(TAG, "run $runId engine=$engine pid=${android.os.Process.myPid()}")
            // The ACTIVE bundle for the experimental branch. A requested
            // override never falls back to the persisted preset (a
            // missing one already threw above — running the wrong
            // bundle would be dishonest); with no override the persisted
            // preset resolves its bundle. Null is an honest
            // missing-model state, never a silent downgrade.
            val liteRtActiveFile = if (engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                if (overrideRequestedLiteRt) {
                    overrideLiteRtBundle
                } else {
                    LiteRtImport.activeModelFile(
                        modelsDir,
                        selection.engineConfig.activeLiteRtPresetId,
                    )
                }
            } else {
                null
            }
            if (engine == InferenceEngine.LITERT_EXPERIMENTAL && liteRtActiveFile == null) {
                // A missing bundle is an honest error for the sweep (the
                // app offers a one-tap fallback in production, but the
                // harness has nowhere to tap) — never a silent downgrade
                // to llama.cpp or a fabricated result.
                throw IllegalStateException(
                    if (selection.engineConfig.activeLiteRtPresetId == LiteRtPreset.ID) {
                        "Gemma 4 E2B (Experimental) is not downloaded — " +
                            "download it in Settings > Local Models first"
                    } else {
                        "the selected LiteRT-LM model is missing — " +
                            "install its .litertlm bundle under models/litert/"
                    },
                )
            }

            // Point the native engine at the app-owned disk tier before
            // the run (invisible + automatic; no capture-logic change).
            setPrefixCacheDir(File(context.cacheDir, "prefix_cache").apply { mkdirs() }.absolutePath)
            if (clearCache) {
                // Deterministic cold run: drop the resident engine and
                // the prefix snapshot inside ENGINE_CACHE before the run.
                transport.unloadProcessingEngine()
                // Disk-tier reset (the only caller of the debug hook):
                // wipe cacheDir/prefix_cache/*.bin too, so the cold case
                // genuinely re-seeds the snapshot from scratch.
                clearPrefixCache()
                // Cold parity for the experimental branch too: the
                // process-scoped LiteRT-LM driver is dropped with its
                // compiled session cache (next run re-initializes).
                closeLiteRtDriver()
            }

            // Save the fixture as a temporary capture through the same
            // fast paths the composer uses, then process it.
            val blobDir = File(context.filesDir, "blobs").absolutePath
            var saved: CaptureFfi? = null
            if (imagePath != null) {
                saved = core.saveImageCapture(imagePath, "", blobDir)
            }
            if (audioPath != null) {
                val durationMs = wavDurationMs(File(audioPath))
                saved = if (saved != null) {
                    core.attachAudioToCapture(saved.id, audioPath, durationMs.toULong(), blobDir)
                } else {
                    core.saveVoiceNote("", audioPath, durationMs.toULong(), blobDir)
                }
            }
            if (text.isNotBlank()) {
                saved = if (saved != null) {
                    core.setCaptureText(saved.id, "", text)
                } else {
                    core.saveNote("", text, null)
                }
            }
            val capture = saved ?: throw IllegalArgumentException(
                "no text/image/audio extra — nothing to process",
            )
            captureId = capture.id

            // Fresh telemetry before every run (stale llama.cpp values
            // from an earlier case must never leak into a LiteRT-LM
            // result), then the real pipeline run.
            resetDebugRunTelemetry()
            val request = ProcessCaptureRequestFfi(
                captureId = capture.id,
                blobDir = blobDir,
                textModelPath = textModelPath,
                textThreads = selection.textThreads.toUInt(),
                textThreadsBatch = selection.textThreadsBatch.toUInt(),
                speechModelPath = speechModelPath,
                visionProjectorPath = visionProjectorPath,
                engineConfig = EngineConfigFfi(
                    nCtx = selection.engineConfig.contextTokens.toUInt(),
                    maxTokens = selection.engineConfig.maxTokens.toUInt(),
                    temperature = selection.engineConfig.temperature,
                    extraInstructions = selection.engineConfig.extraInstructions,
                    enableReasoning = selection.engineConfig.enableReasoning &&
                        selection.reasoningAllowed,
                    autoDiscardScreenshots = selection.engineConfig.autoDiscardScreenshots,
                ),
            )
            val started = System.nanoTime()
            val outcome = if (engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                // RAM honesty (mirrors CaptureProcessor): drop the
                // resident llama.cpp engines before LiteRT-LM loads its
                // bundle, then run the shared pipeline through the
                // process-scoped driver bridge.
                runCatching { transport.unloadProcessingEngine() }
                transport.processAndApplyCaptureWithDriver(
                    request,
                    liteRtDriverOrCreate(context, liteRtActiveFile!!),
                )
            } else {
                // Stable path unchanged — but free the experimental
                // engine's memory first if it was previously active.
                closeLiteRtDriver()
                transport.processAndApplyCapture(request)
            }
            val wallMs = (System.nanoTime() - started) / 1_000_000
            // Read unconditionally after the run: resetDebugRunTelemetry()
            // above already cleared stale values, so every field is this
            // run's own (null = stage did not run). Stage 1 gate telemetry
            // (screen_type/discard_reason/ocr_*) is real on BOTH engines;
            // prefill/decode/prefix stays llama.cpp-only below — a
            // LiteRT-LM run never reads (or leaks) values from an earlier
            // llama.cpp case.
            val telemetry = lastDebugRunTelemetry()

            // Read the updated capture + its tasks back for the report.
            val updated = core.getCapture(capture.id)
            val tasks = core.inspectorContext(capture.id).tasks
            // Cleanup targets: attached blobs plus the deliberately
            // preserved hash of an auto-discarded screenshot.
            blobHashes = listOfNotNull(
                updated?.imageAsset,
                updated?.audioAsset,
                outcome.discardedImageHash,
            )

            val engineLabel = if (engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                "litert-lm"
            } else {
                "llama.cpp"
            }
            val modelName = if (engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                liteRtActiveFile!!.name
            } else {
                ModelRegistry(context).resolvedModelName(ModelTask.TEXT) ?: textModelPath
            }
            val result = JSONObject()
            result.put(EXTRA_RUN_ID, runId)
            result.put("ok", true)
            result.put("error", JSONObject.NULL)
            result.put("engine", engineLabel)
            result.put("model", modelName)
            result.put("model_override", modelOverride ?: JSONObject.NULL)
            result.put("model_override_resolved", overrideResolved)
            result.put("wall_ms", wallMs)
            val stage1 = JSONObject()
            stage1.putOpt("screen_type", telemetry.screenType)
            stage1.putOpt("discard_reason", telemetry.discardReason)
            stage1.putOpt("ocr_chars", telemetry.ocrChars?.toLong())
            stage1.putOpt("ocr_seeded_whisper", telemetry.ocrSeededWhisper)
            result.put("stage1_gate", stage1)
            val whisper = JSONObject()
            whisper.putOpt("transcript", updated?.transcript)
            whisper.put("audio", audioPath != null)
            result.put("whisper", whisper)
            val stage2 = JSONObject()
            stage2.putOpt("title", updated?.title)
            stage2.putOpt("summary", updated?.summary)
            stage2.putOpt("body", updated?.body)
            stage2.putOpt("image_caption", updated?.imageCaption)
            stage2.put("tags", JSONArray(updated?.tags ?: emptyList<String>()))
            stage2.put("mode", outcome.mode)
            stage2.put("ai_status", outcome.aiStatus)
            stage2.put("ai_discarded_image", outcome.aiDiscardedImage)
            stage2.put("tasks_created", outcome.tasksCreated)
            val taskArray = JSONArray()
            for (task in tasks) {
                val entry = JSONObject()
                entry.put("title", task.title)
                entry.put("due_label", task.dueLabel)
                entry.put("status", task.status)
                taskArray.put(entry)
            }
            stage2.put("tasks", taskArray)
            result.put("stage2_output", stage2)
            val timings = JSONObject()
            if (engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                // The LiteRT-LM bridge exposes no prefill/decode/prefix
                // telemetry: honest NULLs + "n/a" (wall_ms above is the
                // only real timing for this engine).
                timings.put("prefix_cache_hit", JSONObject.NULL)
                timings.put("prefix_cache_source", "n/a")
            } else {
                // ULong would fall through org.json's Object overload and
                // serialize as a quoted string ("10653"); .toLong() keeps
                // the scoreboard numbers real integers.
                timings.putOpt("prefill_ms", telemetry.prefillMs?.toLong())
                timings.putOpt("decode_ms", telemetry.decodeMs?.toLong())
                timings.putOpt("prompt_tokens", telemetry.promptTokens?.toLong())
                timings.putOpt("generated_tokens", telemetry.generatedTokens?.toLong())
                timings.putOpt("prefix_cache_hit", telemetry.prefixCacheHit)
                timings.putOpt("prefix_cache_source", telemetry.prefixCacheSource)
            }
            // Stage 2 extraction attempt count (0 = short-circuit, 1 =
            // fast path, 2 = grammar retry) — honest on both engines;
            // .toLong() keeps org.json from serializing the ULong as a
            // quoted string (same reason as the timing fields above).
            timings.putOpt("stage2_attempts", telemetry.stage2Attempts?.toLong())
            result.put("timings", timings)
            writeResult(context, runId, result)
        } finally {
            // Cleanup: permanently delete the harness capture and the
            // blob files it copied (only when no other active capture
            // references the same content hash), so automated sweeps
            // never clutter the user's Library.
            runCatching {
                val id = captureId
                if (id != null) {
                    core.deleteCapture(id)
                }
                for (hash in blobHashes) {
                    val referenced = core.listCaptures(BLOB_SCAN_LIMIT)
                        .any { it.imageAsset == hash || it.audioAsset == hash }
                    if (!referenced) {
                        File(File(context.filesDir, "blobs"), hash).delete()
                    }
                }
            }
            runCatching { transport.shutdown() }
            runCatching { core.close() }
        }
    }

    /** Resolve an extra to an existing file: absolute path, or a name
      * under the app-owned internal `fixtures/` dir, falling back to
      * the legacy shell-pushed external dir. A requested-but-missing
      * file is an honest error, never a silent downgrade to a different
      * input kind. */
    private fun resolveInput(
        extra: String?,
        internalFixturesDir: File,
        externalFixturesDir: File?,
        kind: String,
    ): String? {
        val raw = extra?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val direct = File(raw)
        if (direct.isFile) return direct.absolutePath
        for (dir in listOfNotNull(internalFixturesDir, externalFixturesDir)) {
            val candidate = File(dir, raw)
            if (candidate.isFile) return candidate.absolutePath
        }
        throw IllegalArgumentException("$kind fixture not found: $raw")
    }

    private fun writeResult(context: Context, runId: String, json: JSONObject) {
        val resultsDir = File(context.filesDir, "$HARNESS_DIR/results")
        if (!resultsDir.isDirectory && !resultsDir.mkdirs()) {
            throw IOException("could not create results dir: $resultsDir")
        }
        val target = File(resultsDir, "$runId.json")
        val tmp = File(resultsDir, "$runId.json.tmp")
        tmp.writeText(json.toString(2))
        if (!tmp.renameTo(target)) {
            target.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun errorResult(runId: String, message: String): JSONObject {
        val json = JSONObject()
        json.put(EXTRA_RUN_ID, runId)
        json.put("ok", false)
        json.put("error", message)
        return json
    }

    /** RIFF/WAV data-chunk duration in milliseconds; 0 when the file
      * is absent or not a readable WAVE (honest zero, never guessed). */
    private fun wavDurationMs(file: File): Long {
        if (!file.isFile) return 0
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 12) return 0
                val head = ByteArray(12)
                raf.readFully(head)
                if (String(head, 0, 4) != "RIFF" || String(head, 8, 4) != "WAVE") return 0
                var byteRate = 0
                var dataBytes = 0L
                while (raf.filePointer + 8 <= raf.length()) {
                    val chunk = ByteArray(8)
                    raf.readFully(chunk)
                    val size = readLe32(chunk, 4).toLong() and 0xFFFFFFFFL
                    val remaining = raf.length() - raf.filePointer
                    when (String(chunk, 0, 4)) {
                        "fmt " -> {
                            val fmt = ByteArray(size.coerceAtMost(64).toInt())
                            raf.readFully(fmt)
                            if (size >= 16) byteRate = readLe32(fmt, 8)
                            val extra = size - 16
                            if (extra > 0) raf.skipBytes(extra.coerceAtMost(remaining - fmt.size).toInt())
                        }
                        "data" -> {
                            dataBytes = size
                            raf.skipBytes(size.coerceAtMost(remaining).toInt())
                        }
                        else -> raf.skipBytes(size.coerceAtMost(remaining).toInt())
                    }
                }
                if (byteRate > 0) dataBytes * 1000 / byteRate else 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun readLe32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun buildNotification(): android.app.Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Essencia debug harness")
            .setContentText("Running capture benchmark…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun JSONObject.putOpt(key: String, value: String?) {
        put(key, value ?: JSONObject.NULL)
    }

    private fun JSONObject.putOpt(key: String, value: Long?) {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
    }

    private fun JSONObject.putOpt(key: String, value: Boolean?) {
        put(key, value ?: JSONObject.NULL)
    }

    companion object {
        private const val TAG = "DebugCaptureService"
        private const val CHANNEL_ID = "dev.essencia.mobile.debug.harness"
        private const val NOTIFICATION_ID = 0x4442_4350 // "DBCP"
        private const val HARNESS_DIR = "debug_harness"
        const val EXTRA_RUN_ID = "run_id"
        const val EXTRA_IMAGE = "image"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_TEXT = "text"
        const val EXTRA_MODEL = "model"
        const val EXTRA_CLEAR_CACHE = "clear_cache"

        /** Bound for the blob-reference scan during cleanup. */
        private const val BLOB_SCAN_LIMIT = 500u

        // -- Experimental LiteRT-LM driver lifecycle ----------------------
        // Process-scoped (mirrors Rust's ENGINE_CACHE): the warm driver
        // and the FIFO mutex outlive individual service instances so
        // sequential broadcasts (stopSelfResult() → next start) keep
        // Gemma 4 E2B resident; only clear_cache, engine switch, or a
        // process kill (am force-stop) releases it.

        // FIFO lock: serializes queued runs in broadcast order (cold→warm).
        private val runMutex = Mutex()

        // Process-scoped LiteRT-LM driver (experimental branch only):
        // reused across runs while the active bundle path is unchanged;
        // closed on clear_cache, engine switch, or process kill (RAM
        // honesty — deliberately never on onDestroy).
        private var liteRtDriver: LiteRtEngineDriver? = null
        private var liteRtDriverModelPath: String? = null

        /** Lazy process-scoped driver for [activeFile] (same lifecycle as
          *  CaptureProcessor's): reused across runs while the active bundle
          *  path is unchanged; a switched bundle closes the old engine
          *  first. The compiled-cache dir is created eagerly under the
          *  application's cacheDir (Engine.initialize() writes cache files
          *  into it) — app context only, so no Service context is ever
          *  retained across the process-scoped lifetime. */
        internal fun liteRtDriverOrCreate(context: Context, activeFile: File): LiteRtEngineDriver {
            val activePath = activeFile.absolutePath
            liteRtDriver?.let { existing ->
                if (!existing.isClosed) {
                    if (liteRtDriverModelPath == activePath) return existing
                    existing.close()
                }
            }
            return LiteRtEngineDriver(
                modelFile = activeFile,
                cacheDir = File(context.applicationContext.cacheDir, "litert_cache").apply { mkdirs() },
            ).also {
                liteRtDriver = it
                liteRtDriverModelPath = activePath
            }
        }

        /** Terminal release of the experimental engine (clear_cache,
          *  engine switch, process kill): idempotent, frees its model
          *  memory. */
        fun closeLiteRtDriver() {
            liteRtDriver?.close()
            liteRtDriver = null
            liteRtDriverModelPath = null
        }

        /** Outcome of a LiteRT-LM model override against [modelsDir]: the
          *  bundle file when present, plus the routing file name that
          *  decides the engine even while the bundle is missing (the
          *  caller turns that into an honest error, never a silent
          *  downgrade to llama.cpp or the persisted preset). */
        internal data class LiteRtOverrideResolution(
            val bundle: File?,
            val routingName: String,
        )

        /** Pure override resolution: the built-in [LiteRtPreset.ID] pins
          *  [LiteRtPreset.FILE_NAME]; any other bare `.litertlm` name
          *  (already validated by [LiteRtImport.sanitizeActivePresetId],
          *  which falls back to the built-in id for non-`.litertlm`
          *  typos) keeps its own name and looks under `models/litert/`.
          *  A missing file yields `bundle = null` with the requested
          *  routing name intact. Unit-tested on the JVM. */
        internal fun resolveLiteRtOverride(
            modelsDir: File,
            modelOverride: String,
        ): LiteRtOverrideResolution {
            if (modelOverride == LiteRtPreset.ID) {
                return LiteRtOverrideResolution(
                    bundle = LiteRtImport.activeModelFile(modelsDir, LiteRtPreset.ID),
                    routingName = LiteRtPreset.FILE_NAME,
                )
            }
            return LiteRtOverrideResolution(
                bundle = File(LiteRtPreset.storageDir(modelsDir), modelOverride)
                    .takeIf { it.isFile },
                routingName = modelOverride,
            )
        }
    }
}