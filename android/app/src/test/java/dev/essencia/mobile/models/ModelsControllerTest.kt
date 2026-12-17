package dev.essencia.mobile.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Pure helpers backing ModelsController: the IO disk probes and the
 * deduplicated preset slot-row/candidate builders shared by the
 * expanded preset card and the configuring-preset sheet.
 */
class ModelsControllerTest {

    private fun tempDir(): File = Files.createTempDirectory("essencia-models").toFile()

    @Test
    fun diskProbe_requiresExactCatalogSizeAndFindsCustomRefs() {
        val modelsDir = tempDir()
        val customDir = File(modelsDir, "custom").apply { mkdirs() }
        val model = CatalogModel(
            id = "test-model",
            task = ModelTask.TEXT,
            displayName = "Test model",
            downloadUrl = "https://example.invalid/model.gguf",
            sourceUrl = "https://example.invalid/model",
            sha256 = "00",
            sizeBytes = 4,
            licenseLabel = "MIT",
            fileName = "test.gguf",
        )
        val file = File(modelsDir, model.fileName)
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertFalse(ModelsDiskProbe.isInstalled(model, modelsDir))
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertTrue(ModelsDiskProbe.isInstalled(model, modelsDir))

        // Catalog files absent from the models dir are never installed.
        assertTrue(ModelsDiskProbe.probeInstalledModels(modelsDir).isEmpty())
        val catalogModel = ModelCatalog.PACKS.first().models.first()
        assertFalse(ModelsDiskProbe.isRefInstalled(catalogModel.id, modelsDir, customDir))

        File(customDir, "mine.gguf").writeBytes(byteArrayOf(1))
        assertTrue(ModelsDiskProbe.isRefInstalled("custom:mine.gguf", modelsDir, customDir))
        assertFalse(ModelsDiskProbe.isRefInstalled("custom:missing.gguf", modelsDir, customDir))

        val missing = ModelsDiskProbe.missingRefs(
            setOf("custom:mine.gguf", "custom:missing.gguf", catalogModel.id),
            modelsDir,
            customDir,
        )
        assertEquals(setOf("custom:missing.gguf", catalogModel.id), missing)
        file.delete()
        modelsDir.deleteRecursively()
    }

    @Test
    fun slotRows_coverAllTasksInOrderWithMissingLabelAndVisionHint() {
        val custom = CustomModel(
            displayName = "Big custom",
            fileName = "big.gguf",
            kind = CustomModelKind.GGUF,
            sizeBytes = 10,
        )
        val preset = ModelPreset(
            id = "p1",
            name = "Big",
            textRef = "custom:big.gguf",
            speechRef = null,
            visionRef = "missing-projector",
        )
        val rows = buildModelSlotRows(
            preset = preset,
            customs = listOf(custom),
            missingRefs = setOf("missing-projector"),
        )
        assertEquals(
            listOf(ModelTask.TEXT, ModelTask.SPEECH, ModelTask.VISION),
            rows.map { it.task },
        )
        val text = rows[0]
        assertEquals("Big custom", text.name)
        assertEquals("Big custom", text.label)
        assertFalse(text.missing)
        assertNull(text.hint)

        val speech = rows[1]
        assertEquals("Not set", speech.name)
        assertEquals("Not set", speech.label)
        assertFalse(speech.missing)
        assertNull(speech.hint)

        val vision = rows[2]
        assertEquals("missing-projector", vision.name)
        assertEquals("missing-projector (missing)", vision.label)
        assertTrue(vision.missing)
        assertEquals("Must match the text model", vision.hint)
    }

    @Test
    fun slotCandidates_useInstalledSnapshotAndPairingGuard() {
        val lite = ModelCatalog.PACKS.first { it.id == "lite" }
        val standard = ModelCatalog.PACKS.first { it.id == "standard" }
        val liteVision = lite.models.first { it.task == ModelTask.VISION }
        val standardVision = standard.models.first { it.task == ModelTask.VISION }
        val liteText = lite.models.first { it.task == ModelTask.TEXT }
        val preset = ModelPreset(
            id = "p1",
            name = "Lite",
            textRef = liteText.id,
            speechRef = null,
            visionRef = null,
        )
        val custom = CustomModel(
            displayName = "My speech",
            fileName = "speech.bin",
            kind = CustomModelKind.WHISPER_BIN,
            sizeBytes = 10,
        )
        val candidates = buildSlotCandidates(
            preset = preset,
            task = ModelTask.VISION,
            customs = listOf(custom),
            installedIds = setOf(liteVision.id, standardVision.id),
        )
        val byRef = candidates.associateBy { it.ref }
        val liteCandidate = byRef[liteVision.id]!!
        val standardCandidate = byRef[standardVision.id]!!
        assertTrue(liteCandidate.enabled)
        assertFalse(standardCandidate.enabled)
        assertTrue(candidates.any { it.ref == null && it.label == "Not set" })
        // Whisper custom is not offered for the vision task.
        assertFalse(candidates.any { it.ref == ModelRegistry.customRef(custom.fileName) })
    }

    @Test
    fun switchingFromBenchedPackToUnbenchedConfigRefreshesBenchAndAllowsAutoBench() {
        val lite = ModelCatalog.PACKS.first { it.id == "lite" }
        val standard = ModelCatalog.PACKS.first { it.id == "standard" }
        val liteText = lite.models.first { it.task == ModelTask.TEXT }
        val liteState = ModelsUiState(
            selectedPackId = lite.id,
            activeConfigKey = "pack:${lite.id}",
            benchSummary = "4 threads · cpu",
        )
        assertFalse(
            "a benched configuration must not auto-bench again",
            liteState.canAutoBench(hasTransport = true),
        )

        // Switching from benched pack:lite to unbenched pack:standard
        // refreshes benchSummary from registry.benchSummary (null).
        val standardState = liteState.withConfigRefresh(
            activeConfigKey = "pack:${standard.id}",
            benchSummary = null,
            selectedPackId = standard.id,
        )
        assertEquals("pack:${standard.id}", standardState.activeConfigKey)
        assertNull(standardState.benchSummary)
        assertTrue(
            "an unbenched pack must be eligible for maybeAutoBench()",
            standardState.canAutoBench(hasTransport = true),
        )

        // Switching to an unbenched preset likewise resets benchSummary.
        val preset = ModelPreset(
            id = "p1",
            name = "Standard",
            textRef = liteText.id,
            speechRef = null,
            visionRef = null,
        )
        val presetState = standardState.withConfigRefresh(
            activeConfigKey = "preset:${preset.id}",
            benchSummary = null,
            presets = listOf(preset),
        )
        assertEquals("preset:p1", presetState.activeConfigKey)
        assertNull(presetState.benchSummary)
        assertTrue(presetState.canAutoBench(hasTransport = true))
        assertFalse(presetState.canAutoBench(hasTransport = false))
    }

    @Test
    fun uiState_isImmutableSnapshot() {
        val initial = ModelsUiState()
        val next = initial.copy(
            installedIds = setOf("model"),
            message = "Ready",
        )
        assertTrue(initial.installedIds.isEmpty())
        assertNull(initial.message)
        assertEquals(setOf("model"), next.installedIds)
        assertEquals("Ready", next.message)
    }
}
