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
import dev.essencia.mobile.home.LiteRtDriverHolder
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
        // driver deliberately stays warm in [LiteRtDriverHolder] so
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
        // Audio lookup fallback: tape WAVs are pushed under either the
        // internal `debug_harness/fixtures/` dir or the legacy
        // shell-pushed `debug_harness/fixtures/audio/` dir — a bare file
        // name must resolve in both without the runner rewriting the case.
        val audioFixturesDirs = listOfNotNull(
            fixturesDir,
            externalFixturesDir,
            externalFixturesDir?.parentFile?.let { File(it, "fixtures/audio") },
            File(fixturesDir, "audio"),
        )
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
            val imagePath = resolveInput(
                intent.getStringExtra(EXTRA_IMAGE),
                listOf(fixturesDir, externalFixturesDir),
                "image",
            )
            val audioPath = resolveInput(
                intent.getStringExtra(EXTRA_AUDIO),
                audioFixturesDirs,
                "audio",
            )
            // Transcript-fed tape bench run: a committed `.txt`
            // transcript resolves under the internal `fixtures/` dir,
            // its `transcripts/` subdir, or the external dir. The text
            // seeds the capture's AI transcript field below (the
            // pipeline then reuses it instead of calling Whisper).
            val transcriptPath = resolveInput(
                intent.getStringExtra(EXTRA_TRANSCRIPT),
                transcriptCandidateDirs(fixturesDir, externalFixturesDir),
                "transcript",
            )
            val transcriptText = readTranscriptText(transcriptPath?.let(::File))
            val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
            val tags = parseCsvTags(intent.getStringExtra(EXTRA_TAGS))
            val markersBody = formatMarkersBody(intent.getStringExtra(EXTRA_MARKERS))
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
                        // Embeddings (ADR-0109 phase 3) serve hybrid
                        // search, never a capture slot — the override
                        // resolves to a file that routes nowhere.
                        ModelTask.EMBEDDING -> Unit
                        ModelTask.DIARIZATION -> Unit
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
                LiteRtDriverHolder.releaseNow()
            }

            // Save the fixture as a temporary capture through the same
            // fast paths the composer uses, then process it.
            val blobDir = File(context.filesDir, "blobs").absolutePath
            val audioDurationMs = audioPath?.let { wavDurationMs(File(it)) } ?: 0L
            // Tape Mode (ADR-0111 §3): a `tape` (or legacy `meeting`) tag
            // routes the run through Map-Reduce, and that routing reads
            // the stored tags — so the tag and the `[MM:SS]` marker body
            // must land BEFORE the pipeline runs, never after.
            val tapeRequested = tags.any { it.equals("tape", ignoreCase = true) || it.equals("meeting", ignoreCase = true) }
            var saved: CaptureFfi? = null
            var meetingSaved = false
            if (audioPath != null && tapeRequested && imagePath == null) {
                // Same single core write MeetingRecorderService uses on
                // Stop: canonical `tape` tag + marker body + audio blob.
                saved = core.saveMeetingNote(
                    "",
                    markersBody,
                    audioPath,
                    audioDurationMs.toULong(),
                    blobDir,
                )
                meetingSaved = true
            }
            if (saved == null && imagePath != null) {
                saved = core.saveImageCapture(imagePath, "", blobDir)
            }
            if (saved == null && audioPath != null) {
                saved = core.saveVoiceNote("", audioPath, audioDurationMs.toULong(), blobDir)
            }
            if (!meetingSaved && saved != null && imagePath != null && audioPath != null) {
                saved = core.attachAudioToCapture(saved.id, audioPath, audioDurationMs.toULong(), blobDir)
            }
            if (text.isNotBlank()) {
                // Markers ride in the USER body group and are never
                // overwritten by the transcript (ADR-0111 invariant 1).
                val body = if (markersBody.isBlank()) text else "$text\n$markersBody"
                saved = if (saved != null) {
                    core.setCaptureText(saved.id, "", body)
                } else {
                    core.saveNote("", body, null)
                }
            }
            var capture = saved
                ?: if (markersBody.isNotBlank() || transcriptText != null) {
                    core.saveNote("", markersBody, null)
                } else {
                    throw IllegalArgumentException("no text/image/audio/transcript extra — nothing to process")
                }
            if (tags.isNotEmpty() && tags != capture.tags) {
                // User tags (ADR-0005 USER group) through the same
                // stamped record path the inspector uses — no duplicate
                // tag-stripping logic here.
                capture = core.saveCapture(capture.copy(tags = tags))
            }
            if (transcriptText != null) {
                // Seed the stored transcript through the EXISTING AI-group
                // export (ADR-0005 dual stamp): summary/caption untouched,
                // `ai_status` stays "idle" until the real run enriches the
                // record, and the pipeline reuses this text instead of
                // calling Whisper. Zero new UniFFI surface.
                core.enrichCaptureAi(capture.id, null, transcriptText, null, "idle", false)
            }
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
                    tapeKindDefault = selection.engineConfig.tapeKindDefault.storageKey,
                ),
                precomputedTranscript = null,
                ignoreExistingTranscript = false,
            )
            val started = System.nanoTime()
            val outcome = if (engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                // RAM honesty (mirrors CaptureProcessor): drop the
                // resident llama.cpp engines before LiteRT-LM loads its
                // bundle, then run the shared pipeline through the
                // process-scoped driver bridge.
                runCatching { transport.unloadProcessingEngine() }
                val driver = LiteRtDriverHolder.acquire(
                    context,
                    liteRtActiveFile!!,
                    preferGpu = selection.engineConfig.liteRtCaptureUseGpu,
                )
                // A Stop tapped in the app shell must never abort this
                // harness run: the driver's cancel flag is per run.
                driver.clearCaptureCancel()
                transport.processAndApplyCaptureWithDriver(request, driver)
            } else {
                // Stable path unchanged — but free the experimental
                // engine's memory first if it was previously active.
                LiteRtDriverHolder.releaseNow()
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
            timings.putOpt("tape_kind", telemetry.tapeKind)
            timings.put("classify_failed_open", telemetry.classifyFailedOpen)
            timings.putOpt("reduce_error", telemetry.reduceError)
            // Secret-free transcription failure class ("no_speech",
            // "wav_io", ...): the notice layer switches on these exact
            // strings, so the harness must surface them too (absent key
            // = None = transcription succeeded/never ran).
            timings.putOpt("transcribe_error", telemetry.transcribeError)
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

    /** Resolve an extra to an existing file: absolute path, then the
      *  first candidate dir that holds it (app-owned internal
      *  `fixtures/` first, then the legacy shell-pushed external dir).
      *  A requested-but-missing file is an honest error, never a silent
      *  downgrade to a different input kind. */
    private fun resolveInput(
        extra: String?,
        candidateDirs: List<File?>,
        kind: String,
    ): String? {
        val raw = extra?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val direct = File(raw)
        if (direct.isFile) return direct.absolutePath
        for (dir in candidateDirs.mapNotNull { it }) {
            val candidate = File(dir, raw)
            if (candidate.isFile) return candidate.absolutePath
            // A path-shaped extra (`fixtures/audio/x.wav`) does not resolve
            // under a second fixtures root; its bare file name can.
            val name = direct.name
            if (name.isNotEmpty() && name != raw) {
                val byName = File(dir, name)
                if (byName.isFile) return byName.absolutePath
            }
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
        const val EXTRA_TRANSCRIPT = "transcript"
        const val EXTRA_TEXT = "text"
        const val EXTRA_MODEL = "model"
        const val EXTRA_TAGS = "tags"
        const val EXTRA_MARKERS = "markers"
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

        // The process-scoped LiteRT-LM driver itself lives in
        // [dev.essencia.mobile.home.LiteRtDriverHolder] (shared with the
        // scaffold's CaptureProcessor): warm across sequential runs
        // while the active bundle path is unchanged, closed on
        // clear_cache / engine switch / process kill (RAM honesty —
        // deliberately never on onDestroy).

        /** Outcome of a LiteRT-LM model override against [modelsDir]: the
          *  bundle file when present, plus the routing file name that
          *  decides the engine even while the bundle is missing (the
          *  caller turns that into an honest error, never a silent
          *  downgrade to llama.cpp or the persisted preset). */
        internal data class LiteRtOverrideResolution(
            val bundle: File?,
            val routingName: String,
        )

        /** Harness tag cap: enough for a realistic tape case, small enough
          *  that a typo'd extra cannot bloat the stored tag list. */
        private const val TAG_LIMIT = 12

        /** Comma-separated extra -> normalized tag list: trimmed, blanks
          *  dropped, case-insensitive duplicates collapsed to the first
          *  spelling, capped at [TAG_LIMIT]. Pure — JVM unit-tested. */
        internal fun parseCsvTags(raw: String?): List<String> {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return emptyList()
            val tags = mutableListOf<String>()
            for (part in value.split(',', ';', '\n')) {
                val tag = part.trim()
                if (tag.isEmpty()) continue
                if (tags.any { it.equals(tag, ignoreCase = true) }) continue
                tags += tag
                if (tags.size == TAG_LIMIT) break
            }
            return tags
        }

        /** One marker stamp (`MM:SS` / `H:MM:SS`) plus its optional label,
          *  with the stamp brackets optional on either side. */
        private val MARKER_EXTRA_RE = Regex("""^\[?(\d{1,3}:\d{2}(?::\d{2})?)\]?\s*(.*)$""")

        /** Comma-separated extra -> the `[MM:SS] label` body block the
          *  pipeline reads for marker emphasis (ADR-0111 invariant 1):
          *  accepts `[01:20] Budget` and `1:20 Budget` alike, renders each
          *  marker as one newline-joined line with the recorder's stamp
          *  shape (`MM:SS`, `H:MM:SS` at one hour and above — same rule as
          *  `formatMeetingTimestamp`), keeps the stamp alone when the label
          *  is blank, and skips anything that is not a stamp. Pure — JVM
          *  unit-tested. */
        internal fun formatMarkersBody(raw: String?): String {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return ""
            val lines = mutableListOf<String>()
            for (part in value.split(',', ';', '\n')) {
                val segment = part.trim()
                if (segment.isEmpty()) continue
                val match = MARKER_EXTRA_RE.matchEntire(segment) ?: continue
                val parts = match.groupValues[1].split(':').map { it.toLong() }
                val totalSeconds = when (parts.size) {
                    3 -> (parts[0] * 60 + parts[1]) * 60 + parts[2]
                    2 -> parts[0] * 60 + parts[1]
                    else -> continue
                }
                val hours = totalSeconds / 3600
                val stamp = if (hours > 0) {
                    "%d:%02d:%02d".format(hours, (totalSeconds % 3600) / 60, totalSeconds % 60)
                } else {
                    "%02d:%02d".format((totalSeconds % 3600) / 60, totalSeconds % 60)
                }
                val label = match.groupValues[2].trim()
                val line = if (label.isEmpty()) "[$stamp]" else "[$stamp] $label"
                if (!lines.contains(line)) lines += line
            }
            return lines.joinToString("\n")
        }

        /** Candidate dirs for a committed transcript fixture, in resolution
          *  order: the internal harness `fixtures/` dir, its `transcripts/`
          *  subdir (the committed bench layout), then the legacy
          *  shell-pushed external dir. Pure — JVM unit-tested. */
        internal fun transcriptCandidateDirs(fixturesDir: File, externalFixturesDir: File?): List<File?> =
            listOf(fixturesDir, File(fixturesDir, "transcripts"), externalFixturesDir)

        /** Transcript fixture file -> trimmed text. A null/missing/blank
          *  file yields null — the run then stays on the normal audio
          *  path, never an empty transcript. Pure — JVM unit-tested. */
        internal fun readTranscriptText(file: File?): String? =
            file?.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }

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