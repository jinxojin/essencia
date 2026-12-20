package dev.essencia.mobile.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.EngineConfigFfi
import uniffi.essencia_mobile.ProcessCaptureRequestFfi
import uniffi.essencia_mobile.lastDebugRunTelemetry
import uniffi.essencia_mobile.newTransportHandle
import uniffi.essencia_mobile.resetDebugRunTelemetry

/**
 * Debug-only automated capture harness receiver (tools/device_bench).
 *
 * Runs one fixture case per `dev.essencia.mobile.DEBUG_CAPTURE`
 * broadcast through the REAL pipeline: the scaffold-owned
 * [CaptureProcessor.resolveSelection] (CPU gate, threads, engine
 * config) plus [uniffi.essencia_mobile.TransportHandle.processAndApplyCapture]
 * — zero duplicated extraction logic. The run writes an atomic JSON
 * result under `<externalFilesDir>/debug_harness/results/<run_id>.json`
 * with real telemetry from `lastDebugRunTelemetry()` (never
 * fabricated values) and then permanently deletes the temporary
 * capture and any blob files it copied, so sweeps never pollute the
 * user's Library.
 *
 * Registered strictly from `src/debug/AndroidManifest.xml` — release
 * builds carry no such surface. Extras: `run_id` (required), `image`,
 * `audio`, `text` (absolute paths or names under the pushed
 * `fixtures/` dir), `model` (catalog model-id override), `clear_cache`
 * (boolean — unloads the resident engine + prefix snapshot first for
 * deterministic cold runs).
 */
class DebugCaptureReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val runId = intent.getStringExtra(EXTRA_RUN_ID)
            ?.trim()
            ?.takeIf { id -> id.isNotEmpty() && id.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' || c == '.' } }
        if (runId == null) {
            // Without a run id the result has nowhere honest to land.
            Log.w(TAG, "DEBUG_CAPTURE broadcast without a valid run_id — ignored")
            return
        }
        val pendingResult = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                runCase(context.applicationContext, intent, runId)
            } catch (t: Throwable) {
                Log.e(TAG, "debug harness run $runId failed", t)
                writeResult(context, runId, errorResult(runId, t.message ?: t.toString()))
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun runCase(context: Context, intent: Intent, runId: String) {
        val harnessDir = File(context.getExternalFilesDir(null), HARNESS_DIR)
        val fixturesDir = File(harnessDir, "fixtures")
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
            val imagePath = resolveInput(intent.getStringExtra(EXTRA_IMAGE), fixturesDir, "image")
            val audioPath = resolveInput(intent.getStringExtra(EXTRA_AUDIO), fixturesDir, "audio")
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

            // Optional model override: a ModelCatalog model id whose
            // file is installed under filesDir/models/. Resolution
            // mirrors ModelRegistry.resolvedModelPath's catalog branch
            // (size-checked); an unknown or missing id is reported
            // honestly and the active selection stays in force.
            var textModelPath = selection.textModelPath
            var speechModelPath = selection.speechModelPath
            var visionProjectorPath = selection.visionProjectorPath
            var overrideResolved = false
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
                }
            }

            if (clearCache) {
                // Deterministic cold run: drop the resident engine and
                // the prefix snapshot inside ENGINE_CACHE before the run.
                transport.unloadProcessingEngine()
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

            // Fresh telemetry, then the real pipeline run.
            resetDebugRunTelemetry()
            val started = System.nanoTime()
            val outcome = transport.processAndApplyCapture(
                ProcessCaptureRequestFfi(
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
                ),
            )
            val wallMs = (System.nanoTime() - started) / 1_000_000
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

            val modelName = ModelRegistry(context).resolvedModelName(ModelTask.TEXT)
            val result = JSONObject()
            result.put(EXTRA_RUN_ID, runId)
            result.put("ok", true)
            result.put("error", JSONObject.NULL)
            result.put("model", modelName ?: textModelPath)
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
            timings.putOpt("prefill_ms", telemetry.prefillMs)
            timings.putOpt("decode_ms", telemetry.decodeMs)
            timings.putOpt("prompt_tokens", telemetry.promptTokens?.toLong())
            timings.putOpt("generated_tokens", telemetry.generatedTokens?.toLong())
            timings.putOpt("prefix_cache_hit", telemetry.prefixCacheHit)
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
      * under the pushed `fixtures/` dir (the runner pushes both). A
      * requested-but-missing file is an honest error, never a silent
      * downgrade to a different input kind. */
    private fun resolveInput(extra: String?, fixturesDir: File, kind: String): String? {
        val raw = extra?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val direct = File(raw)
        if (direct.isFile) return direct.absolutePath
        val fromFixtures = File(fixturesDir, raw)
        if (fromFixtures.isFile) return fromFixtures.absolutePath
        throw IllegalArgumentException("$kind fixture not found: $raw")
    }

    private fun writeResult(context: Context, runId: String, json: JSONObject) {
        val resultsDir = File(context.getExternalFilesDir(null), "$HARNESS_DIR/results")
        resultsDir.mkdirs()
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
        private const val TAG = "DebugCaptureReceiver"
        private const val HARNESS_DIR = "debug_harness"
        private const val EXTRA_RUN_ID = "run_id"
        private const val EXTRA_IMAGE = "image"
        private const val EXTRA_AUDIO = "audio"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_MODEL = "model"
        private const val EXTRA_CLEAR_CACHE = "clear_cache"

        /** Bound for the blob-reference scan during cleanup. */
        private const val BLOB_SCAN_LIMIT = 500u
    }
}