package dev.essencia.mobile

import dev.essencia.mobile.models.CustomModelKind
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelDownloader
import dev.essencia.mobile.models.ModelImport
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    @Test
    fun packsMirrorDesktopLiteAndStandard() {
        val lite = ModelCatalog.packById("lite")!!
        // Desktop Lite preset: Qwen 3.5 0.8B Q6_K + fp16 projector + Whisper base-q5_1.
        assertEquals("Qwen3.5-0.8B-Q6_K.gguf", lite.forTask(ModelTask.TEXT)?.fileName)
        assertEquals("mmproj-Qwen3.5-0.8B-F16.gguf", lite.forTask(ModelTask.VISION)?.fileName)
        assertEquals("ggml-base-q5_1.bin", lite.forTask(ModelTask.SPEECH)?.fileName)

        val standard = ModelCatalog.packById("standard")!!
        assertEquals("Qwen3.5-2B-Q4_K_M.gguf", standard.forTask(ModelTask.TEXT)?.fileName)
        // Standard steps speech up from base to small (still quantized).
        assertEquals("ggml-small-q5_1.bin", standard.forTask(ModelTask.SPEECH)?.fileName)
        assertFalse(
            lite.forTask(ModelTask.SPEECH)?.sha256 ==
                standard.forTask(ModelTask.SPEECH)?.sha256,
        )
    }

    @Test
    fun everyCatalogEntryIsWellFormed() {
        val all = ModelCatalog.PACKS.flatMap { it.models }
        for (model in all) {
            assertTrue(model.id.isNotBlank())
            assertTrue(model.downloadUrl.startsWith("https://huggingface.co/"))
            assertTrue(model.sourceUrl.startsWith("https://huggingface.co/"))
            assertTrue(model.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(model.sizeBytes > 0)
            assertTrue(model.licenseLabel.isNotBlank())
        }
        // Lite and Standard carry different Whisper models.
        assertEquals(1, all.count { it.id == "whisper-base-q5" })
        assertEquals(1, all.count { it.id == "whisper-small-q5" })
    }

    @Test
    fun diarizationModelsAreStandaloneAndVerified() {
        val models = ModelCatalog.DIARIZATION_MODELS
        assertEquals(2, models.size)
        for (model in models) {
            assertEquals(ModelTask.DIARIZATION, model.task)
            assertTrue(model.downloadUrl.startsWith("https://"))
            assertTrue(model.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(model.sizeBytes > 0L)
            assertEquals(model, ModelCatalog.modelById(model.id))
            assertEquals(null, ModelCatalog.packIdForModel(model.id))
        }
        assertEquals(
            "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079",
            ModelCatalog.DIARIZATION_SEGMENTATION_MODEL.sha256,
        )
        assertEquals(
            "ce2c5db3fb2c438f1d58de35577c951bc27ea0d41ef74968de4a480a1a59e39b",
            ModelCatalog.DIARIZATION_EMBEDDING_MODEL.sha256,
        )
        assertEquals(32_523_502L, ModelCatalog.DIARIZATION_TOTAL_BYTES)
    }

    @Test
    fun packTotalsMatchSumOfFiles() {
        for (pack in ModelCatalog.PACKS) {
            assertEquals(pack.models.sumOf { it.sizeBytes }, pack.totalSizeBytes)
        }
        // Lite ~904 MB (Q6_K text), Standard ~2.14 GB at catalog v3 sizes.
        assertTrue(ModelCatalog.packById("lite")!!.totalSizeBytes in 850_000_000..950_000_000)
        assertTrue(ModelCatalog.packById("standard")!!.totalSizeBytes in 2_100_000_000..2_200_000_000)
    }

    @Test
    fun magicDetection() {
        assertEquals(
            CustomModelKind.GGUF,
            ModelImport.detectKind(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())),
        )
        // ggml magic little-endian storage order.
        assertEquals(
            CustomModelKind.WHISPER_BIN,
            ModelImport.detectKind(byteArrayOf(0x6c, 0x6d, 0x67, 0x67)),
        )
        assertEquals(
            CustomModelKind.WHISPER_BIN,
            ModelImport.detectKind(byteArrayOf('g'.code.toByte(), 'g'.code.toByte(), 'm'.code.toByte(), 'l'.code.toByte())),
        )
        assertEquals(null, ModelImport.detectKind(byteArrayOf(1, 2, 3, 4)))
        assertEquals(null, ModelImport.detectKind(byteArrayOf()))
    }

    @Test
    fun kindTaskPairingRules() {
        assertTrue(ModelImport.kindSupportsTask(CustomModelKind.GGUF, ModelTask.TEXT))
        assertTrue(ModelImport.kindSupportsTask(CustomModelKind.GGUF, ModelTask.VISION))
        assertFalse(ModelImport.kindSupportsTask(CustomModelKind.GGUF, ModelTask.SPEECH))
        assertTrue(ModelImport.kindSupportsTask(CustomModelKind.WHISPER_BIN, ModelTask.SPEECH))
        assertFalse(ModelImport.kindSupportsTask(CustomModelKind.WHISPER_BIN, ModelTask.TEXT))
    }

    @Test
    fun sha256HexMatchesKnownVector() {
        // SHA-256("") and SHA-256("abc") standard vectors.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ModelDownloader.sha256Hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ModelDownloader.sha256Hex("abc".toByteArray()),
        )
    }

    @Test
    fun resumeAppendOnlyOn206WithExistingPart() {
        assertTrue(dev.essencia.mobile.models.resumeAppend(100L, 206))
        assertFalse(dev.essencia.mobile.models.resumeAppend(100L, 200))
        assertFalse(dev.essencia.mobile.models.resumeAppend(0L, 206))
    }

    @Test
    fun customsSerializeRoundTrip() {
        val models = listOf(
            dev.essencia.mobile.models.CustomModel("my-model.gguf", "my-model.gguf", CustomModelKind.GGUF, 1234L),
            dev.essencia.mobile.models.CustomModel("speech.bin", "speech.bin", CustomModelKind.WHISPER_BIN, 999L),
        )
        assertEquals(models, ModelRegistry.deserializeCustoms(ModelRegistry.serializeCustoms(models)))
        assertTrue(ModelRegistry.deserializeCustoms(null).isEmpty())
        assertTrue(ModelRegistry.deserializeCustoms("garbage-line").isEmpty())
    }

    @Test
    fun safeFileNameStripsPathsAndNoise() {
        assertEquals("my_model.gguf", ModelImport.safeFileName("../../my model.gguf"))
        assertEquals("model", ModelImport.safeFileName("///"))
        assertEquals("ggml-base.bin", ModelImport.safeFileName("C:\\models\\ggml-base.bin"))
    }
}
