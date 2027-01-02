package dev.essencia.mobile.models

import java.io.InputStream
import java.io.OutputStream

/**
 * Custom model file validation (ADR-0008 §4): magic-byte sniffing for
 * GGUF and whisper.cpp ggml files, plus a GGUF header probe that
 * tells text models, vision projectors, and semantic (embedding)
 * models apart (2026-12-23: embedding GGUFs share `token_embd.weight`
 * with text models, so architecture/pooling/name metadata gates the
 * classification first). Legacy [GGUF] entries (pre-probe imports)
 * keep serving both slots until re-classified. Pure/JVM-testable.
 */
enum class CustomModelKind { GGUF, GGUF_TEXT, GGUF_VISION, GGUF_EMBEDDING, WHISPER_BIN }

object ModelImport {

    /** Detects the model kind from the first bytes of a file, or null. */
    fun detectKind(header: ByteArray): CustomModelKind? = when {
        isGguf(header) -> CustomModelKind.GGUF
        isWhisperBin(header) -> CustomModelKind.WHISPER_BIN
        else -> null
    }

    /** Honest error for a rejected custom speaker ONNX pick (Pass 1.7). */
    const val SPEAKER_ONNX_INVALID_MESSAGE = "Select a valid .onnx model file."

    private const val IMPORT_TOO_LARGE_MESSAGE =
        "Import failed. That model file is too large."
    private const val IMPORT_NO_SPACE_MESSAGE =
        "Import failed. Free up space, then pick the file again."

    /** Case-insensitive `.onnx` suffix check for custom speaker models. */
    fun isSpeakerOnnxFile(fileName: String): Boolean =
        fileName.trim().endsWith(".onnx", ignoreCase = true)

    /** Rejects non-`.onnx` names or zero-byte picks immediately (null size
     *  means the provider reported none; the post-copy length check still
     *  rejects an empty file). Pure — JVM-testable. */
    fun validateSpeakerModelFile(fileName: String, sizeBytes: Long? = null): String? {
        if (!isSpeakerOnnxFile(fileName)) return SPEAKER_ONNX_INVALID_MESSAGE
        if (sizeBytes != null && sizeBytes <= 0L) return SPEAKER_ONNX_INVALID_MESSAGE
        return null
    }

    /** GGUF files start with the ASCII magic `GGUF`. */
    fun isGguf(header: ByteArray): Boolean =
        header.size >= 4 &&
            header[0] == 'G'.code.toByte() &&
            header[1] == 'G'.code.toByte() &&
            header[2] == 'U'.code.toByte() &&
            header[3] == 'F'.code.toByte()

    /**
     * whisper.cpp (.bin) files start with the ggml magic 0x67676d6c.
     * Stored little-endian that is `ggml` reversed in memory
     * (6c 6d 67 67); some writers emit ASCII order — accept both.
     */
    fun isWhisperBin(header: ByteArray): Boolean {
        if (header.size < 4) return false
        val le = header[0] == 0x6c.toByte() && header[1] == 0x6d.toByte() &&
            header[2] == 0x67.toByte() && header[3] == 0x67.toByte()
        val be = header[0] == 'g'.code.toByte() && header[1] == 'g'.code.toByte() &&
            header[2] == 'm'.code.toByte() && header[3] == 'l'.code.toByte()
        return le || be
    }

    /** Pre-copy pick guard (2026-12-24 audit): rejects an obvious bad
     *  pick before its bytes stream into internal storage. Checks the
     *  provider-declared size plus [STORAGE_HEADROOM_BYTES] against the
     *  target's free space (only when the size is known), then the file
     *  extension against the first magic bytes ([header] is what the
     *  stream already yielded; shorter than 4 for tiny files). An
     *  extension outside the two known families keeps the post-copy
     *  magic detection. Returns the user-facing error message, or null
     *  when the pick passes. Pure — JVM-testable. */
    fun precheckPick(
        fileName: String,
        declaredSizeBytes: Long?,
        availableBytes: Long,
        header: ByteArray,
    ): String? {
        if (!hasEnoughFreeSpace(declaredSizeBytes, availableBytes)) {
            return IMPORT_NO_SPACE_MESSAGE
        }
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".gguf") && !isGguf(header) ->
                "That file is not a GGUF model. Pick a .gguf file."
            lower.endsWith(".bin") && !isWhisperBin(header) ->
                "That file is not a speech model. Pick a .bin file."
            else -> null
        }
    }

    /** Reads up to 4 magic bytes from [input], looping over SAF short
     *  reads (2026-12-25 review fix: a single `read(header)` can return
     *  fewer than 4 bytes from a ContentProvider stream). Returns the
     *  exact bytes read — an empty array at immediate EOF, never a
     *  zero-padded buffer. Pure — JVM-testable. */
    fun readHeader(input: InputStream): ByteArray {
        val header = ByteArray(4)
        var len = 0
        while (len < header.size) {
            val read = input.read(header, len, header.size - len)
            if (read < 0) break
            len += read
        }
        return header.copyOf(len)
    }

    /** Backstop cap for one imported model file: ~6x the largest
     *  catalog model (Standard text GGUF, ~1.28 GB), so legitimate
     *  multi-GB custom GGUF / whisper-large files still import,
     *  while a provider that under-reports or omits its size cannot
     *  stream without bound. The caller normally passes the tighter
     *  free-space bound from [importCapBytes]. */
    const val MAX_IMPORT_BYTES: Long = 8L * 1024 * 1024 * 1024

    /** Copy cap for an import into storage with [availableBytes]
     *  free: never more than [MAX_IMPORT_BYTES], and never into the
     *  [STORAGE_HEADROOM_BYTES] reserve the pre-copy guard keeps.
     *  Derived from free space, not the provider-declared size, so
     *  an inaccurate declared size cannot reject a legitimate file
     *  that fits. Pure — JVM-testable. */
    fun importCapBytes(availableBytes: Long): Long =
        minOf(MAX_IMPORT_BYTES, availableBytes - STORAGE_HEADROOM_BYTES)

    /** Pre-copy capacity check for speaker ONNX and LiteRT-LM imports
     *  (and shared with the GGUF / whisper precheck): rejects a
     *  provider-declared size above [MAX_IMPORT_BYTES] or above the
     *  free space minus [STORAGE_HEADROOM_BYTES], before any target
     *  file opens. Unknown or negative declared sizes pass — the
     *  streaming cap in [writeHeaderAndCopy] still bounds the copy.
     *  Pure — JVM-testable. */
    fun validateImportCapacity(declaredSizeBytes: Long?, availableBytes: Long): String? {
        if (declaredSizeBytes == null || declaredSizeBytes < 0L) return null
        if (declaredSizeBytes > MAX_IMPORT_BYTES) return IMPORT_TOO_LARGE_MESSAGE
        if (!hasEnoughFreeSpace(declaredSizeBytes, availableBytes)) {
            return IMPORT_NO_SPACE_MESSAGE
        }
        return null
    }

    /** Writes the [readHeader] bytes to [output] FIRST, then copies the
     *  rest of [input] (2026-12-25 review fix: a bare header read before
     *  `copyTo` silently stripped the first 4 bytes of every imported
     *  model). Call only after [precheckPick] passes so a rejected pick
     *  never writes anything. The copy is capped at [maxBytes] total
     *  (header included): the chunk that would pass the cap is never
     *  written and [ModelDownloadException] is thrown, so the caller
     *  deletes the partial target instead of filling storage first.
     *  Pure — JVM-testable. */
    fun writeHeaderAndCopy(
        header: ByteArray,
        input: InputStream,
        output: OutputStream,
        maxBytes: Long = MAX_IMPORT_BYTES,
    ) {
        var copied = 0L
        if (header.isNotEmpty()) {
            if (header.size > maxBytes) throw importTooLarge()
            output.write(header)
            copied += header.size
        }
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (copied + read > maxBytes) throw importTooLarge()
            output.write(buffer, 0, read)
            copied += read
        }
    }

    private fun importTooLarge(): ModelDownloadException =
        ModelDownloadException(IMPORT_TOO_LARGE_MESSAGE)

    /** Task/kind pairing rules (ADR-0008 §4, refined 2026-12-15):
     *  probed GGUFs serve exactly one slot; legacy unprobed GGUF
     *  serves text+vision; whisper bins serve speech only;
     *  semantic GGUFs serve the embedding slot (ADR-0109). */
    fun kindSupportsTask(kind: CustomModelKind, task: ModelTask): Boolean = when (kind) {
        CustomModelKind.GGUF -> task == ModelTask.TEXT || task == ModelTask.VISION
        CustomModelKind.GGUF_TEXT -> task == ModelTask.TEXT
        CustomModelKind.GGUF_VISION -> task == ModelTask.VISION
        CustomModelKind.GGUF_EMBEDDING -> task == ModelTask.EMBEDDING
        CustomModelKind.WHISPER_BIN -> task == ModelTask.SPEECH
    }

    /** Human kind label for the manage list (never the enum name). */
    fun kindLabel(kind: CustomModelKind): String = when (kind) {
        CustomModelKind.GGUF -> "GGUF"
        CustomModelKind.GGUF_TEXT -> "Text GGUF"
        CustomModelKind.GGUF_VISION -> "Vision GGUF"
        CustomModelKind.GGUF_EMBEDDING -> "Semantic GGUF"
        CustomModelKind.WHISPER_BIN -> "Speech"
    }

    /**
     * Classifies a GGUF header window (first bytes of the file, up
     * to ~16 MiB) as text, vision-projector, semantic (embedding),
     * or a single-file text+vision pair: text models carry
     * `token_embd.weight`; projectors carry vision-tower tensors
     * (`v.*` / `mm.*` / `mm_in_proj.weight`) and no embedding;
     * embedding models are gated by architecture, pooling metadata,
     * or an embedding-style general name before the text arm
     * (2026-12-23). Unparseable/truncated windows fall back to the
     * file name (`mmproj` ⇒ vision, embedding-style name ⇒ semantic,
     * else legacy both-slots GGUF).
     */
    fun classifyGguf(header: ByteArray, fileName: String): CustomModelKind =
        when (probeGguf(header)) {
            GgufProbe.EMBEDDING -> CustomModelKind.GGUF_EMBEDDING
            GgufProbe.TEXT, GgufProbe.TEXT_AND_VISION -> CustomModelKind.GGUF_TEXT
            GgufProbe.VISION -> CustomModelKind.GGUF_VISION
            GgufProbe.UNKNOWN ->
                if (fileName.contains("mmproj", ignoreCase = true)) {
                    CustomModelKind.GGUF_VISION
                } else if (looksLikeEmbeddingName(fileName)) {
                    CustomModelKind.GGUF_EMBEDDING
                } else {
                    CustomModelKind.GGUF
                }
        }

    /** True when one GGUF file carries both the text model and the
     *  vision projector tensors — single-file multimodal imports
     *  skip the missing-projector companion prompt. */
    fun isCombinedTextVisionGguf(header: ByteArray): Boolean =
        probeGguf(header) == GgufProbe.TEXT_AND_VISION

    /** Embedding-family hint from a display/file name (case
     *  insensitive): the E5/BGE/GTE/MiniLM/mpnet naming families. */
    fun looksLikeEmbeddingName(name: String): Boolean {
        val lower = name.lowercase()
        return EMBEDDING_NAME_HINTS.any { lower.contains(it) }
    }

    private val EMBEDDING_NAME_HINTS = listOf(
        "embed", "e5-", "-e5", "bge-", "gte-", "minilm", "mpnet",
        "arctic-embed", "nomic-embed",
    )

    /** llama.cpp architectures that only ever ship as embedding
     *  models (2026-12-23 semantic GGUF classification). */
    private val EMBEDDING_ARCHS = setOf(
        "bert", "nomic-bert", "nomic-bert-moe", "jina-bert-v2",
        "neo-bert", "xlm-roberta", "roberta", "bge", "e5",
        "gemma-embedding", "modern-bert",
    )

    /** Prefix profile for the resident embedder: EmbeddingGemma
     *  files use the `task:`/`title:` prefixes, every other GGUF
     *  uses the E5 `query:`/`passage:` prefixes. */
    fun embeddingProfileFor(refOrFileName: String): uniffi.essencia_mobile.EmbeddingProfileFfi =
        if (refOrFileName.contains("gemma", ignoreCase = true)) {
            uniffi.essencia_mobile.EmbeddingProfileFfi.EMBEDDING_GEMMA
        } else {
            uniffi.essencia_mobile.EmbeddingProfileFfi.E5
        }

    enum class GgufProbe { TEXT, VISION, TEXT_AND_VISION, EMBEDDING, UNKNOWN }

    /** Bounded GGUF v2/v3 header walker (selective metadata read,
     *  tensor names scanned). Only v2/v3 are accepted — GGUF v1 used
     *  a different layout. Any structural surprise → UNKNOWN. */
    fun probeGguf(bytes: ByteArray): GgufProbe {
        return try {
        val r = Reader(bytes)
        if (!r.bytes(4).contentEquals(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte()))) {
            return GgufProbe.UNKNOWN
        }
        val version = r.u32()
        // GGUF v1 used 32-bit string lengths and a different tensor-info
        // layout; only v2/v3 share the walker Mobile accepts
        // (desktop ai_catalog.rs `probe_gguf_header` parity).
        if (version != 2L && version != 3L) {
            return GgufProbe.UNKNOWN
        }
        // v2 and v3 share the wide layout: tensor/metadata counts,
        // tensor dimensions and tensor offsets are all 64-bit, so
        // `wide` keys on `version >= 2`, not `>= 3`. The 32-bit arms
        // document v1's shape, which the version gate rejects.
        val wide = version >= 2
        val tensorCount = if (wide) r.u64() else r.u32().toLong()
        val kvCount = if (wide) r.u64() else r.u32().toLong()
        if (tensorCount < 0 || kvCount < 0 || tensorCount > 100_000 || kvCount > 1_000_000) {
            return GgufProbe.UNKNOWN
        }
        // Selective metadata read (2026-12-23): architecture, general
        // name, and any `*.pooling_type` scalar drive the embedding
        // classification; every other key keeps the skip walk.
        var arch: String? = null
        var generalName: String? = null
        // Signed read (2026-12-23 audit): LLAMA_POOLING_TYPE_UNSPECIFIED
        // is INT32 -1 — a raw unsigned read would evaluate > 0 and
        // misclassify text models as embeddings.
        var poolingType: Int? = null
        repeat(kvCount.toInt()) {
            val key = r.ggufString()
            val type = r.u32()
            when {
                key == "general.architecture" && type == 8L ->
                    arch = r.ggufString().lowercase()
                key == "general.name" && type == 8L ->
                    generalName = r.ggufString().lowercase()
                key.endsWith(".pooling_type") && (type == 4L || type == 5L) ->
                    poolingType = r.u32().toInt()
                else -> r.skipValueOfType(type)
            }
        }
        var hasEmbedding = false
        var hasVision = false
        var scanned = 0L
        while (scanned < tensorCount) {
            val name = r.ggufString()
            val nDims = r.u32()
            if (nDims > 8) return GgufProbe.UNKNOWN
            repeat(nDims.toInt()) { if (wide) r.u64() else r.u32() }
            r.u32() // tensor type
            if (wide) r.u64() else r.u32() // offset
            when {
                name == "token_embd.weight" -> hasEmbedding = true
                name.startsWith("v.") || name.startsWith("mm.") ||
                    name == "mm_in_proj.weight" -> hasVision = true
            }
            scanned++
            if (hasEmbedding && hasVision) break
        }
        // Embedding check first: embedding GGUFs also carry
        // `token_embd.weight`, so the metadata gate must precede the
        // text arm (2026-12-23).
        val isEmbeddingArch = arch != null && arch in EMBEDDING_ARCHS
        val hasPooling = poolingType != null && poolingType > 0
        val hasEmbeddingName =
            generalName != null && looksLikeEmbeddingName(generalName)
        when {
            isEmbeddingArch || hasPooling ||
                (hasEmbedding && !hasVision && hasEmbeddingName) -> GgufProbe.EMBEDDING
            hasEmbedding && hasVision -> GgufProbe.TEXT_AND_VISION
            hasEmbedding -> GgufProbe.TEXT
            hasVision -> GgufProbe.VISION
            else -> GgufProbe.UNKNOWN
        }
        } catch (e: Exception) {
            GgufProbe.UNKNOWN
        }
    }

    /** Little-endian bounded cursor over a header window. */
    private class Reader(private val bytes: ByteArray) {
        private var pos = 0

        private fun need(n: Int) {
            require(n >= 0 && pos <= bytes.size - n) { "truncated header" }
        }

        fun bytes(n: Int): ByteArray {
            need(n)
            val out = bytes.copyOfRange(pos, pos + n)
            pos += n
            return out
        }

        fun u8(): Int {
            need(1)
            return bytes[pos++].toInt() and 0xFF
        }

        fun u16(): Int = u8() or (u8() shl 8)

        fun u32(): Long {
            var v = 0L
            repeat(4) { v = v or (u8().toLong() shl (8 * it)) }
            return v
        }

        fun u64(): Long {
            var v = 0L
            repeat(8) { v = v or (u8().toLong() shl (8 * it)) }
            return v
        }

        fun ggufString(): String {
            val len = u64()
            require(len in 0..1_000_000) { "string too large" }
            return bytes(len.toInt()).toString(Charsets.UTF_8)
        }

        /** Skips one typed value; [type] was already read by the
         *  caller (selective metadata keys peek the type first). */
        fun skipValueOfType(type: Long) {
            when (type) {
                0L, 1L, 7L -> u8() // UINT8, INT8, BOOL
                2L, 3L -> { u8(); u8() } // UINT16, INT16
                4L, 5L, 6L -> repeat(4) { u8() } // UINT32, INT32, FLOAT32
                10L, 11L, 12L -> repeat(8) { u8() } // UINT64, INT64, FLOAT64
                8L -> ggufString() // STRING
                9L -> { // ARRAY: elem type + count + elements
                    val elemType = u32()
                    val count = u64()
                    require(count in 0..10_000_000) { "array too large" }
                    when (elemType) {
                        8L -> repeat(count.toInt()) { ggufString() }
                        0L, 1L, 7L -> skipBytes(count)
                        2L, 3L -> skipBytes(count * 2)
                        4L, 5L, 6L -> skipBytes(count * 4)
                        10L, 11L, 12L -> skipBytes(count * 8)
                        else -> throw IllegalArgumentException("bad array type")
                    }
                }
                else -> throw IllegalArgumentException("bad gguf type $type at $pos")
            }
        }

        private fun skipBytes(n: Long) {
            require(n in 0..(bytes.size - pos).toLong()) { "array overruns window" }
            pos += n.toInt()
        }
    }

    /** Safe storage file name for an imported model (no path traversal,
     *  no surprises from picker display names). */
    fun safeFileName(displayName: String?): String {
        val cleaned = (displayName ?: "model")
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_')
        return cleaned.ifEmpty { "model" }
    }
}
