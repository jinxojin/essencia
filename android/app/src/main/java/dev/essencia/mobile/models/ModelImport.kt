package dev.essencia.mobile.models

/**
 * Custom model file validation (ADR-0008 §4): magic-byte sniffing for
 * GGUF and whisper.cpp ggml files, plus a GGUF header probe that
 * tells text models from vision projectors (2026-12-15: every GGUF
 * used to pass as both, so text files appeared in the vision
 * picker). Legacy [GGUF] entries (pre-probe imports) keep serving
 * both slots until re-classified. Pure/JVM-testable.
 */
enum class CustomModelKind { GGUF, GGUF_TEXT, GGUF_VISION, WHISPER_BIN }

object ModelImport {

    /** Detects the model kind from the first bytes of a file, or null. */
    fun detectKind(header: ByteArray): CustomModelKind? = when {
        isGguf(header) -> CustomModelKind.GGUF
        isWhisperBin(header) -> CustomModelKind.WHISPER_BIN
        else -> null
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

    /** Task/kind pairing rules (ADR-0008 §4, refined 2026-12-15):
     *  probed GGUFs serve exactly one slot; legacy unprobed GGUF
     *  serves both; whisper bins serve speech only. */
    fun kindSupportsTask(kind: CustomModelKind, task: ModelTask): Boolean = when (kind) {
        CustomModelKind.GGUF -> task == ModelTask.TEXT || task == ModelTask.VISION
        CustomModelKind.GGUF_TEXT -> task == ModelTask.TEXT
        CustomModelKind.GGUF_VISION -> task == ModelTask.VISION
        CustomModelKind.WHISPER_BIN -> task == ModelTask.SPEECH
    }

    /** Human kind label for the manage list (never the enum name). */
    fun kindLabel(kind: CustomModelKind): String = when (kind) {
        CustomModelKind.GGUF -> "GGUF"
        CustomModelKind.GGUF_TEXT -> "Text GGUF"
        CustomModelKind.GGUF_VISION -> "Vision GGUF"
        CustomModelKind.WHISPER_BIN -> "Speech"
    }

    /**
     * Classifies a GGUF header window (first bytes of the file, up
     * to ~16 MiB) as text or vision-projector by tensor names:
     * text models carry `token_embd.weight`; projectors carry
     * vision-tower tensors (`v.*` / `mm.*` / `mm_in_proj.weight`)
     * and no embedding. Combined files (both) classify as text.
     * Unparseable/truncated windows fall back to the file name
     * (`mmproj` ⇒ vision, else legacy both-slots GGUF).
     */
    fun classifyGguf(header: ByteArray, fileName: String): CustomModelKind =
        when (probeGguf(header)) {
            GgufProbe.TEXT -> CustomModelKind.GGUF_TEXT
            GgufProbe.VISION -> CustomModelKind.GGUF_VISION
            GgufProbe.UNKNOWN ->
                if (fileName.contains("mmproj", ignoreCase = true)) {
                    CustomModelKind.GGUF_VISION
                } else {
                    CustomModelKind.GGUF
                }
        }

    enum class GgufProbe { TEXT, VISION, UNKNOWN }

    /** Minimal bounded GGUF v2/v3 header walker (metadata skipped,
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
        repeat(kvCount.toInt()) {
            r.ggufString() // key (discarded — values drive the walk)
            r.skipValue()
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
        when {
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

        fun skipValue() {
            val type = u32()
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
