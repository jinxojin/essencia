package dev.essencia.mobile.settings

import dev.essencia.mobile.models.CustomSpeakerModel
import dev.essencia.mobile.models.ModelsUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Branch coverage for [speakerCustomSummary] (Handout 1 Part 1): the
 *  shared custom-speaker derivation behind the picker's summary row and
 *  the collapsed `SpeakerModelsRow` Custom branch. Pure snapshot math —
 *  no disk, no controller. */
class SpeakerCustomSummaryTest {

    private fun seg(name: String = "seg.onnx", size: Long = 1_000_000) =
        CustomSpeakerModel(name, name, size)

    private fun emb(name: String = "emb.onnx", size: Long = 2_000_000) =
        CustomSpeakerModel(name, name, size)

    @Test
    fun nullWhenNoSlotMetadata() {
        assertNull(speakerCustomSummary(ModelsUiState()))
    }

    @Test
    fun bothSlotsPresentAndFilesExist() {
        val summary = speakerCustomSummary(
            ModelsUiState(
                customSpeakerSegmentation = seg(),
                customSpeakerEmbedding = emb(),
                customSpeakerSegmentationPresent = true,
                customSpeakerEmbeddingPresent = true,
            ),
        )!!
        assertEquals("Custom ONNX", summary.title)
        assertEquals("CUSTOM · 3 MB · seg + emb", summary.meta)
        assertTrue(summary.ready)
    }

    @Test
    fun embeddingOnlyFallsBackToBuiltinSegmentation() {
        val summary = speakerCustomSummary(
            ModelsUiState(
                customSpeakerEmbedding = emb("My Voice.onnx"),
                customSpeakerEmbeddingPresent = true,
                builtinSpeakerModelsInstalled = true,
            ),
        )!!
        assertEquals("Custom embedding", summary.title)
        assertEquals("My Voice.onnx · built-in segmentation", summary.meta)
        assertTrue(summary.ready)
    }

    @Test
    fun segmentationOnlyFallsBackToBuiltinEmbedding() {
        val summary = speakerCustomSummary(
            ModelsUiState(
                customSpeakerSegmentation = seg("My Voice.onnx"),
                customSpeakerSegmentationPresent = true,
                builtinSpeakerModelsInstalled = true,
            ),
        )!!
        assertEquals("Custom segmentation", summary.title)
        assertEquals("My Voice.onnx · built-in embedding", summary.meta)
        assertTrue(summary.ready)
    }

    @Test
    fun missingSegmentationFileIsIncomplete() {
        val summary = speakerCustomSummary(
            ModelsUiState(
                customSpeakerSegmentation = seg("gone.onnx"),
                customSpeakerEmbedding = emb(),
                customSpeakerSegmentationPresent = false,
                customSpeakerEmbeddingPresent = true,
            ),
        )!!
        assertEquals("Custom ONNX (incomplete)", summary.title)
        assertEquals("gone.onnx · file missing", summary.meta)
        assertFalse(summary.ready)
    }

    @Test
    fun missingEmbeddingFileIsIncomplete() {
        val summary = speakerCustomSummary(
            ModelsUiState(
                customSpeakerSegmentation = seg(),
                customSpeakerEmbedding = emb("gone.onnx"),
                customSpeakerSegmentationPresent = true,
                customSpeakerEmbeddingPresent = false,
            ),
        )!!
        assertEquals("Custom ONNX (incomplete)", summary.title)
        assertEquals("gone.onnx · file missing", summary.meta)
        assertFalse(summary.ready)
    }

    @Test
    fun validEmbeddingWithoutBuiltinNeedsSegmentationImport() {
        val summary = speakerCustomSummary(
            ModelsUiState(
                customSpeakerEmbedding = emb(),
                customSpeakerEmbeddingPresent = true,
                builtinSpeakerModelsInstalled = false,
            ),
        )!!
        assertEquals("Custom ONNX (incomplete)", summary.title)
        assertEquals("Import segmentation .onnx or install built-in", summary.meta)
        assertFalse(summary.ready)
    }

    @Test
    fun validSegmentationWithoutBuiltinNeedsEmbeddingImport() {
        val summary = speakerCustomSummary(
            ModelsUiState(
                customSpeakerSegmentation = seg(),
                customSpeakerSegmentationPresent = true,
                builtinSpeakerModelsInstalled = false,
            ),
        )!!
        assertEquals("Custom ONNX (incomplete)", summary.title)
        assertEquals("Import embedding .onnx or install built-in", summary.meta)
        assertFalse(summary.ready)
    }
}