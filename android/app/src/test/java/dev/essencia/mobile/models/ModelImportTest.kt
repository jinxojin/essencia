package dev.essencia.mobile.models

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** GGUF header probe (2026-12-15, extended 2026-12-23): text vs
 *  vision-projector vs semantic (embedding) classification. */
class ModelImportTest {

    private fun gguf(
        tensors: List<String>,
        arch: String? = "qwen3",
        generalName: String? = null,
        poolingType: Int? = null,
        poolingSigned: Boolean = false,
        withArrayKv: Boolean = false,
        version: Long = 3,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(b: ByteBuffer) {
            out.write(b.array())
        }
        fun u32(v: Int) = w(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v))
        fun u64(v: Long) = w(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v))
        fun str(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            u64(bytes.size.toLong())
            out.write(bytes)
        }
        // v2 and v3 already share the 64-bit counts/dims/offset layout
        // (desktop `synthetic_gguf` parity); older versions keep the
        // u32 shape the version gate rejects.
        val wide = version >= 2
        out.write(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte()))
        u32(version.toInt())
        val kvKeys = buildList {
            if (arch != null) add("arch")
            if (generalName != null) add("name")
            if (poolingType != null) add("pooling")
            if (withArrayKv) add("array")
        }
        if (wide) {
            u64(tensors.size.toLong())
            u64(kvKeys.size.toLong())
        } else {
            u32(tensors.size)
            u32(kvKeys.size)
        }
        if (arch != null) {
            // general.architecture = STRING (type 8)
            str("general.architecture")
            u32(8)
            str(arch)
        }
        if (generalName != null) {
            // general.name = STRING (type 8)
            str("general.name")
            u32(8)
            str(generalName)
        }
        if (poolingType != null) {
            // <arch>.pooling_type = UINT32 (4) or INT32 (5)
            str("${arch ?: "arch"}.pooling_type")
            u32(if (poolingSigned) 5 else 4)
            u32(poolingType)
        }
        if (withArrayKv) {
            // tokenizer merges-style STRING array (type 9, elem 8)
            str("tokenizer.ggml.merges")
            u32(9)
            u32(8)
            u64(2)
            str("a b")
            str("c d")
        }
        for (name in tensors) {
            str(name)
            u32(2) // n_dims
            if (wide) {
                u64(8)
                u64(4)
            } else {
                u32(8)
                u32(4)
            }
            u32(0) // type F32
            if (wide) u64(0) else u32(0) // offset
        }
        return out.toByteArray()
    }

    @Test
    fun textModelClassifiesAsText() {
        val header = gguf(listOf("token_embd.weight", "blk.0.attn_q.weight"))
        assertEquals(ModelImport.GgufProbe.TEXT, ModelImport.probeGguf(header))
        assertEquals(
            CustomModelKind.GGUF_TEXT,
            ModelImport.classifyGguf(header, "model.gguf"),
        )
    }

    @Test
    fun projectorClassifiesAsVision() {
        val header = gguf(listOf("v.blk.0.attn_q.weight", "mm_in_proj.weight"))
        assertEquals(ModelImport.GgufProbe.VISION, ModelImport.probeGguf(header))
        assertEquals(
            CustomModelKind.GGUF_VISION,
            ModelImport.classifyGguf(header, "mmproj-F16.gguf"),
        )
    }

    @Test
    fun combinedFileProbesAsTextAndVisionAndClassifiesAsText() {
        val header = gguf(
            listOf("token_embd.weight", "v.blk.0.attn_q.weight"),
            withArrayKv = true,
        )
        // 2026-12-23: one file carrying both tensor groups is a
        // single-file multimodal pair — it probes as TEXT_AND_VISION
        // (skips the companion prompt) but stores as a text GGUF.
        assertEquals(
            ModelImport.GgufProbe.TEXT_AND_VISION,
            ModelImport.probeGguf(header),
        )
        assertEquals(
            CustomModelKind.GGUF_TEXT,
            ModelImport.classifyGguf(header, "model.gguf"),
        )
        assertTrue(ModelImport.isCombinedTextVisionGguf(header))
    }

    @Test
    fun embeddingArchitecturesProbeAsEmbedding() {
        for (arch in listOf("bert", "nomic-bert")) {
            val header = gguf(listOf("token_embd.weight"), arch = arch)
            assertEquals(
                "arch $arch",
                ModelImport.GgufProbe.EMBEDDING,
                ModelImport.probeGguf(header),
            )
            assertEquals(
                "arch $arch kind",
                CustomModelKind.GGUF_EMBEDDING,
                ModelImport.classifyGguf(header, "model.gguf"),
            )
        }
    }

    @Test
    fun poolingTypeMetadataProbesAsEmbedding() {
        for (arch in listOf("gemma3", "qwen2")) {
            val header = gguf(
                listOf("token_embd.weight"),
                arch = arch,
                poolingType = 1,
            )
            assertEquals(
                "arch $arch pooling",
                ModelImport.GgufProbe.EMBEDDING,
                ModelImport.probeGguf(header),
            )
            assertEquals(
                "arch $arch pooling kind",
                CustomModelKind.GGUF_EMBEDDING,
                ModelImport.classifyGguf(header, "model.gguf"),
            )
        }
    }

    @Test
    fun signedPoolingTypeDoesNotMisclassifyTextModels() {
        // LLAMA_POOLING_TYPE_UNSPECIFIED is INT32 -1 (2026-12-23
        // audit): a signed read keeps 0 and -1 out of the embedding
        // arm, so ordinary text models stay TEXT.
        for (value in listOf(-1, 0)) {
            val header = gguf(
                listOf("token_embd.weight"),
                arch = "qwen3",
                poolingType = value,
                poolingSigned = true,
            )
            assertEquals(
                "pooling $value",
                ModelImport.GgufProbe.TEXT,
                ModelImport.probeGguf(header),
            )
            assertEquals(
                "pooling $value kind",
                CustomModelKind.GGUF_TEXT,
                ModelImport.classifyGguf(header, "model.gguf"),
            )
        }
    }

    @Test
    fun embeddingStyleGeneralNameProbesAsEmbedding() {
        val header = gguf(
            listOf("token_embd.weight"),
            arch = "qwen3",
            generalName = "bge-small-en-v1.5",
        )
        assertEquals(
            ModelImport.GgufProbe.EMBEDDING,
            ModelImport.probeGguf(header),
        )
    }

    @Test
    fun truncatedHeaderWithEmbeddingFileNameClassifiesAsEmbedding() {
        assertEquals(
            CustomModelKind.GGUF_EMBEDDING,
            ModelImport.classifyGguf(
                byteArrayOf(1, 2, 3),
                "multilingual-e5-base-q8_0.gguf",
            ),
        )
    }

    @Test
    fun embeddingKindSupportsOnlyTheEmbeddingSlot() {
        assertTrue(
            ModelImport.kindSupportsTask(CustomModelKind.GGUF_EMBEDDING, ModelTask.EMBEDDING),
        )
        assertFalse(
            ModelImport.kindSupportsTask(CustomModelKind.GGUF_EMBEDDING, ModelTask.TEXT),
        )
        assertFalse(
            ModelImport.kindSupportsTask(CustomModelKind.GGUF_EMBEDDING, ModelTask.VISION),
        )
        assertFalse(
            ModelImport.kindSupportsTask(CustomModelKind.GGUF_EMBEDDING, ModelTask.SPEECH),
        )
        assertEquals("Semantic GGUF", ModelImport.kindLabel(CustomModelKind.GGUF_EMBEDDING))
    }

    @Test
    fun embeddingProfileFollowsTheFileName() {
        assertEquals(
            uniffi.essencia_mobile.EmbeddingProfileFfi.EMBEDDING_GEMMA,
            ModelImport.embeddingProfileFor("embeddinggemma-300m-q8.gguf"),
        )
        assertEquals(
            uniffi.essencia_mobile.EmbeddingProfileFfi.E5,
            ModelImport.embeddingProfileFor("multilingual-e5-small-q8_0.gguf"),
        )
    }

    @Test
    fun ggufV2AndV3HeadersShareTheWideLayout() {
        // Desktop parity (ai_catalog.rs): v2 already widened the
        // counts, dimensions and offsets to 64-bit — probing only
        // the v3 shape made real v2 files fall back to the name
        // heuristic and appear as dual-slot legacy GGUF.
        for (version in listOf(2L, 3L)) {
            assertEquals(
                "v$version text",
                ModelImport.GgufProbe.TEXT,
                ModelImport.probeGguf(
                    gguf(listOf("token_embd.weight", "blk.0.attn_q.weight"), version = version),
                ),
            )
            assertEquals(
                "v$version vision",
                ModelImport.GgufProbe.VISION,
                ModelImport.probeGguf(
                    gguf(listOf("v.blk.0.attn_q.weight", "mm_in_proj.weight"), version = version),
                ),
            )
        }
    }

    @Test
    fun unsupportedGgufVersionsAreRejected() {
        // Unsupported versions are invalid files for this walker.
        for (version in listOf(0L, 1L, 4L, 99L)) {
            assertEquals(
                "version $version must be rejected",
                ModelImport.GgufProbe.UNKNOWN,
                ModelImport.probeGguf(
                    gguf(listOf("token_embd.weight"), version = version),
                ),
            )
        }
    }

    @Test
    fun truncatedOrForeignBytesFallBackToFileName() {
        assertEquals(ModelImport.GgufProbe.UNKNOWN, ModelImport.probeGguf(byteArrayOf(1, 2, 3)))
        assertEquals(
            CustomModelKind.GGUF_VISION,
            ModelImport.classifyGguf(byteArrayOf(1, 2, 3), "mmproj-thing.gguf"),
        )
        assertEquals(
            CustomModelKind.GGUF,
            ModelImport.classifyGguf(byteArrayOf(1, 2, 3), "mystery.gguf"),
        )
    }

    @Test
    fun kindSupportsOnlyItsOwnSlotOnceProbed() {
        assertTrue(ModelImport.kindSupportsTask(CustomModelKind.GGUF_TEXT, ModelTask.TEXT))
        assertFalse(ModelImport.kindSupportsTask(CustomModelKind.GGUF_TEXT, ModelTask.VISION))
        assertTrue(ModelImport.kindSupportsTask(CustomModelKind.GGUF_VISION, ModelTask.VISION))
        assertFalse(ModelImport.kindSupportsTask(CustomModelKind.GGUF_VISION, ModelTask.TEXT))
        // Legacy unprobed GGUF still serves both (pre-probe imports).
        assertTrue(ModelImport.kindSupportsTask(CustomModelKind.GGUF, ModelTask.TEXT))
        assertTrue(ModelImport.kindSupportsTask(CustomModelKind.GGUF, ModelTask.VISION))
        assertTrue(ModelImport.kindSupportsTask(CustomModelKind.WHISPER_BIN, ModelTask.SPEECH))
        assertFalse(ModelImport.kindSupportsTask(CustomModelKind.WHISPER_BIN, ModelTask.TEXT))
    }

    // -- precheckPick (2026-12-24 audit): the pre-copy guard ---------

    @Test
    fun precheckRejectsDeclaredSizeAboveFreeSpace() {
        val error = ModelImport.precheckPick(
            fileName = "model.gguf",
            declaredSizeBytes = 5_000_000_000L,
            availableBytes = 1_000_000_000L,
            header = "GGUF".toByteArray(),
        )
        assertNotNull(error)
        assertTrue("error names the failed action: $error", error!!.contains("Import failed"))
        assertTrue("error gives the next action: $error", error.lowercase().contains("free up space"))
    }

    @Test
    fun precheckPassesWhenSizeUnknownOrFitsWithHeadroom() {
        assertNull(
            ModelImport.precheckPick("model.gguf", null, 0L, "GGUF".toByteArray()),
        )
        assertNull(
            ModelImport.precheckPick(
                "model.gguf",
                500L,
                1_000L + STORAGE_HEADROOM_BYTES,
                "GGUF".toByteArray(),
            ),
        )
        // Exactly at the free-space + headroom bound passes.
        assertNull(
            ModelImport.precheckPick(
                "model.gguf",
                1_000L,
                1_000L + STORAGE_HEADROOM_BYTES,
                "GGUF".toByteArray(),
            ),
        )
    }

    @Test
    fun precheckRejectsSizeInsideHeadroomOrOverflow() {
        val insideHeadroom = ModelImport.precheckPick(
            fileName = "model.gguf",
            declaredSizeBytes = 1_000L,
            availableBytes = 1_000L + STORAGE_HEADROOM_BYTES - 1L,
            header = "GGUF".toByteArray(),
        )
        assertNotNull(insideHeadroom)
        assertTrue(insideHeadroom!!.contains("Import failed"))

        val overflow = ModelImport.precheckPick(
            fileName = "model.gguf",
            declaredSizeBytes = Long.MAX_VALUE,
            availableBytes = 1_000_000_000L,
            header = "GGUF".toByteArray(),
        )
        assertNotNull(overflow)
        assertTrue(overflow!!.contains("Import failed"))
    }

    @Test
    fun precheckRejectsExtensionMagicMismatch() {
        // .gguf without the GGUF magic.
        assertNotNull(
            ModelImport.precheckPick("model.gguf", null, 0L, "nope".toByteArray()),
        )
        // .bin without the ggml magic (either byte order fails).
        assertNotNull(
            ModelImport.precheckPick("voice.bin", null, 0L, "GGUF".toByteArray()),
        )
        // A tiny .gguf file (short header) cannot carry the magic.
        assertNotNull(
            ModelImport.precheckPick("model.gguf", null, 0L, byteArrayOf('G'.code.toByte())),
        )
    }

    @Test
    fun precheckPassesMatchingExtensionAndMagic() {
        assertNull(
            ModelImport.precheckPick("model.gguf", null, 0L, "GGUF".toByteArray()),
        )
        // Little-endian ggml (6c 6d 67 67).
        assertNull(
            ModelImport.precheckPick("voice.bin", null, 0L, byteArrayOf(0x6c, 0x6d, 0x67, 0x67)),
        )
        // ASCII-order ggml.
        assertNull(
            ModelImport.precheckPick("voice.bin", null, 0L, "ggml".toByteArray()),
        )
        // Unknown extension keeps the post-copy magic detection.
        assertNull(ModelImport.precheckPick("model", null, 0L, byteArrayOf()))
        assertNull(ModelImport.precheckPick("notes.txt", null, 0L, "junk".toByteArray()))
    }

    // -- readHeader + writeHeaderAndCopy (2026-12-25 review fix) ------

    /** A stream that hands out at most [perRead] bytes per read call,
     *  the short-read behaviour SAF ContentProvider streams show. */
    private class ShortReadInputStream(
        private val data: ByteArray,
        private val perRead: Int,
    ) : InputStream() {
        private var offset = 0
        override fun read(): Int =
            if (offset < data.size) data[offset++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (offset >= data.size) return -1
            val n = minOf(len, perRead, data.size - offset)
            data.copyInto(b, off, offset, offset + n)
            offset += n
            return n
        }
    }

    @Test
    fun headerReadAndCopyPreserveEveryByte() {
        val payload = "GGUF".toByteArray() + ByteArray(64) { (it % 251).toByte() }
        // One stream, as copyAndProbeCustom wires it: readHeader consumes
        // the magic, writeHeaderAndCopy writes those bytes then the rest.
        val stream = ByteArrayInputStream(payload)
        val header = ModelImport.readHeader(stream)
        assertArrayEquals("GGUF".toByteArray(), header)
        val out = ByteArrayOutputStream()
        ModelImport.writeHeaderAndCopy(header, stream, out)
        assertArrayEquals(
            "the copied file must keep the magic bytes and every body byte",
            payload,
            out.toByteArray(),
        )
    }

    @Test
    fun shortReadsStillYieldTheFullMagicHeader() {
        val payload = "ggml".toByteArray() + ByteArray(32) { (it % 127).toByte() }
        // One byte per read: the loop must accumulate all 4.
        val stream = ShortReadInputStream(payload, perRead = 1)
        val header = ModelImport.readHeader(stream)
        assertArrayEquals("ggml".toByteArray(), header)
        assertTrue(ModelImport.isWhisperBin(header))
        val out = ByteArrayOutputStream()
        ModelImport.writeHeaderAndCopy(header, stream, out)
        assertArrayEquals(payload, out.toByteArray())
    }

    @Test
    fun emptyStreamYieldsEmptyHeaderAndCopiesNothing() {
        val header = ModelImport.readHeader(ByteArrayInputStream(ByteArray(0)))
        assertEquals(0, header.size)
        val out = ByteArrayOutputStream()
        ModelImport.writeHeaderAndCopy(header, ByteArrayInputStream(ByteArray(0)), out)
        assertEquals(0, out.size())
    }

    @Test
    fun tinyStreamKeepsExactlyWhatItHad() {
        val payload = byteArrayOf(0x47, 0x48) // "GH" — fewer than 4 bytes
        val stream = ByteArrayInputStream(payload)
        val header = ModelImport.readHeader(stream)
        assertArrayEquals(payload, header)
        val out = ByteArrayOutputStream()
        ModelImport.writeHeaderAndCopy(header, stream, out)
        assertArrayEquals(payload, out.toByteArray())
    }

    // -- capped copy: an under-reported / unknown-size pick cannot
    // stream without bound into internal storage -------------------

    @Test
    fun cappedCopyRejectsOversizeStream() {
        val payload = "GGUF".toByteArray() + ByteArray(64) { (it % 251).toByte() }
        val stream = ByteArrayInputStream(payload)
        val header = ModelImport.readHeader(stream)
        val out = ByteArrayOutputStream()
        val failure = org.junit.Assert.assertThrows(ModelDownloadException::class.java) {
            ModelImport.writeHeaderAndCopy(header, stream, out, maxBytes = 32)
        }
        assertTrue(
            "message must stay user-presentable, was: ${failure.message}",
            failure.message!!.contains("too large"),
        )
        assertTrue(
            "the oversize chunk must never be written, wrote ${out.size()}",
            out.size() <= 32,
        )
    }

    @Test
    fun cappedCopyCountsTheHeaderAndAllowsExactlyTheCap() {
        val payload = "GGUF".toByteArray() + ByteArray(60) { (it % 251).toByte() }
        // Exactly at the cap (header included) passes byte-for-byte.
        val stream = ByteArrayInputStream(payload)
        val header = ModelImport.readHeader(stream)
        val out = ByteArrayOutputStream()
        ModelImport.writeHeaderAndCopy(
            header, stream, out, maxBytes = payload.size.toLong(),
        )
        assertArrayEquals(payload, out.toByteArray())
        // One byte under the cap rejects, even though the body
        // alone would fit: the header counts.
        val stream2 = ByteArrayInputStream(payload)
        val header2 = ModelImport.readHeader(stream2)
        org.junit.Assert.assertThrows(ModelDownloadException::class.java) {
            ModelImport.writeHeaderAndCopy(
                header2, stream2, ByteArrayOutputStream(),
                maxBytes = payload.size - 1L,
            )
        }
        // A header alone past the cap writes nothing.
        val out3 = ByteArrayOutputStream()
        org.junit.Assert.assertThrows(ModelDownloadException::class.java) {
            ModelImport.writeHeaderAndCopy(
                "GGUF".toByteArray(), ByteArrayInputStream(ByteArray(0)), out3,
                maxBytes = 3,
            )
        }
        assertEquals(0, out3.size())
    }

    @Test
    fun importCapIsFreeSpaceBoundedWithAMultiGigabyteBackstop() {
        // The backstop stays far above the largest catalog model
        // (~1.28 GB) so legitimate multi-GB customs still import.
        assertTrue(ModelImport.MAX_IMPORT_BYTES >= 4L * 1024 * 1024 * 1024)
        // Plenty free: the backstop binds.
        assertEquals(
            ModelImport.MAX_IMPORT_BYTES,
            ModelImport.importCapBytes(ModelImport.MAX_IMPORT_BYTES * 4),
        )
        // Tight storage: free space minus the headroom reserve binds.
        assertEquals(
            1_000_000_000L - STORAGE_HEADROOM_BYTES,
            ModelImport.importCapBytes(1_000_000_000L),
        )
    }

    @Test
    fun importCapacityRejectsDeclaredSizeOverBackstopOrFreeSpace() {
        // Unknown/negative declared sizes pass: the stream cap still bounds.
        assertNull(ModelImport.validateImportCapacity(null, 0L))
        assertNull(ModelImport.validateImportCapacity(-1L, 0L))
        // Fits free space minus headroom: allowed.
        assertNull(
            ModelImport.validateImportCapacity(
                500L,
                500L + STORAGE_HEADROOM_BYTES,
            ),
        )
        // Above the multi-gigabyte backstop is refused even with plenty free.
        val overBackstop = ModelImport.validateImportCapacity(
            ModelImport.MAX_IMPORT_BYTES + 1L,
            ModelImport.MAX_IMPORT_BYTES * 4L,
        )
        assertEquals("Import failed. That model file is too large.", overBackstop)
        // Inside the backstop but over free space minus headroom.
        val noSpace = ModelImport.validateImportCapacity(
            1_000L,
            1_000L + STORAGE_HEADROOM_BYTES - 1L,
        )
        assertNotNull(noSpace)
        assertTrue(noSpace!!.contains("Free up space"))
        // Exactly at free space minus headroom passes.
        assertNull(
            ModelImport.validateImportCapacity(
                1_000L,
                1_000L + STORAGE_HEADROOM_BYTES,
            ),
        )
    }

    @Test
    fun emptyHeaderCappedCopyRejectsOversizeSpeakerOrLitertPick() {
        val payload = ByteArray(100) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val failure = org.junit.Assert.assertThrows(ModelDownloadException::class.java) {
            ModelImport.writeHeaderAndCopy(
                byteArrayOf(),
                ByteArrayInputStream(payload),
                out,
                maxBytes = 64,
            )
        }
        assertTrue(failure.message!!.contains("too large"))
        assertTrue("the oversize chunk must never be written", out.size() <= 64)
        // Exactly at the cap passes byte-for-byte.
        val exactOut = ByteArrayOutputStream()
        ModelImport.writeHeaderAndCopy(
            byteArrayOf(),
            ByteArrayInputStream(payload.copyOf(64)),
            exactOut,
            maxBytes = 64,
        )
        assertArrayEquals(payload.copyOf(64), exactOut.toByteArray())
    }

    @Test
    fun speakerOnnxValidationRejectsNonOnnxAndEmptyPicks() {
        assertTrue(ModelImport.isSpeakerOnnxFile("seg.onnx"))
        assertTrue(ModelImport.isSpeakerOnnxFile("EMB.ONNX"))
        assertFalse(ModelImport.isSpeakerOnnxFile("model.bin"))
        assertFalse(ModelImport.isSpeakerOnnxFile("onnx"))

        assertNull(ModelImport.validateSpeakerModelFile("voice.onnx", 1024L))
        assertNull(ModelImport.validateSpeakerModelFile("voice.ONNX", null))
        assertEquals(
            ModelImport.SPEAKER_ONNX_INVALID_MESSAGE,
            ModelImport.validateSpeakerModelFile("voice.bin", 1024L),
        )
        assertEquals(
            ModelImport.SPEAKER_ONNX_INVALID_MESSAGE,
            ModelImport.validateSpeakerModelFile("voice.onnx", 0L),
        )
        assertEquals(
            ModelImport.SPEAKER_ONNX_INVALID_MESSAGE,
            ModelImport.validateSpeakerModelFile("voice.onnx", -1L),
        )
    }

}
