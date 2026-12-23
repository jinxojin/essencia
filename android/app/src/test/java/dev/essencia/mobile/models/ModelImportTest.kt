package dev.essencia.mobile.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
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
}
