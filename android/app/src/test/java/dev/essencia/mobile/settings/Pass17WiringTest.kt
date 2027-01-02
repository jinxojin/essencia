package dev.essencia.mobile.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pass 1.7 + 2026-12-31 settings-cleanup mechanical wiring guards:
 *  draw-phase-only filter-rail edge fades, cleaned Tape settings copy
 *  (single Local Models jump, self-profile ownership), and the pure
 *  speaker picker / files-group contract in Local Models. */
class Pass17WiringTest {

    private fun locate(relativePath: String): String {
        var dir: File? = System.getProperty("user.dir")?.let(::File)
        while (dir != null) {
            val candidates = listOf(
                File(dir, "src/main/java/dev/essencia/mobile/$relativePath"),
                File(dir, "android/app/src/main/java/dev/essencia/mobile/$relativePath"),
                File(dir, "app/src/main/java/dev/essencia/mobile/$relativePath"),
            )
            val hit = candidates.firstOrNull { it.isFile }
            if (hit != null) return hit.readText()
            dir = dir.parentFile
        }
        error("could not locate $relativePath from ${System.getProperty("user.dir")}")
    }

    private fun assertInOrder(source: String, vararg parts: String) {
        var index = -1
        for (part in parts) {
            val next = source.indexOf(part, startIndex = index + 1)
            assertTrue("expected '$part' after index $index", next > index)
            index = next
        }
    }

    /** Text between two markers (inclusive of start, exclusive of end). */
    private fun section(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing '$start'", from >= 0)
        val to = source.indexOf(end, startIndex = from + start.length)
        assertTrue("missing '$end' after '$start'", to > from)
        return source.substring(from, to)
    }

    @Test
    fun filterRailsApplyBleedFadeThenScrollInDrawPhase() {
        for (file in listOf("home/ForYouScreen.kt", "library/LibraryScreen.kt")) {
            val source = locate(file)
            assertInOrder(
                source,
                ".horizontalBleed(EssenciaSpacing.md)",
                ".horizontalScrollEdgeFade(filterScrollState)",
                ".horizontalScroll(filterScrollState)",
            )
        }
        val surfaces = locate("components/Surfaces.kt")
        val fade = surfaces.substringAfter("fun Modifier.horizontalScrollEdgeFade(")
            .substringBefore("\ninternal fun", missingDelimiterValue = surfaces)
        assertTrue(fade.contains("graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)"))
        assertTrue(fade.contains("drawWithContent"))
        val drawBlock = fade.substringAfter("drawWithContent {")
        assertTrue(drawBlock.contains("scrollState.canScrollBackward"))
        assertTrue(drawBlock.contains("scrollState.canScrollForward"))
        assertFalse(
            "scroll state must stay out of composition phase",
            fade.contains("derivedStateOf"),
        )
        val collapsing = locate("components/ScrollCollapse.kt")
        assertTrue(collapsing.contains("drawWithContent"))
        assertTrue(collapsing.contains("clipRect("))
    }

    @Test
    fun tapeSettingsIsCleanedAndPointsToLocalModels() {
        val tape = locate("settings/SettingsTapePage.kt")
        assertTrue(tape.contains("Speaker models required"))
        assertTrue(tape.contains("Default tape type"))
        assertTrue(tape.contains("Enroll from voice notes"))
        assertTrue(tape.contains("Record 10s voice sample"))
        assertTrue(tape.contains("Record 10s sample again"))
        assertTrue(tape.contains("No saved voices yet."))
        assertTrue(tape.contains("Requires speaker models."))
        assertTrue(tape.contains("Install speaker models to re-enroll."))
        // The NO_MODELS enrollment status keeps its honest copy; the
        // duplicated Your-voice BUTTON is retired (counted below).
        assertTrue(tape.contains("Local Models"))
        assertFalse(tape.contains("Teach Essencia your voice"))
        val setup = locate("settings/SettingsScreen.kt")
        assertTrue(setup.contains("SettingsPage.LocalModels.name"))
        // 2026-12-31 cleanup: the Tape hub row is a single clean value.
        assertTrue(setup.contains("SettingsPage.Tape to tapeKindDefault.label"))
        assertFalse(setup.contains("· Speakers"))
    }

    @Test
    fun localModelsExposesSpeakerBuiltInAndCustomOnnxPicker() {
        val page = locate("settings/SettingsLocalModelsPage.kt")
        assertTrue(page.contains("SpeakerModelsRow"))
        assertTrue(page.contains("Speaker models"))
        assertTrue(page.contains("BUILT-IN · "))
        // The Custom branch derives name + meta from the shared
        // speakerCustomSummary helper (Handout 1 Part 1).
        assertTrue(page.contains("speakerCustomSummary(state)"))
        assertTrue(page.contains("No speaker model selected"))
        val sheets = locate("settings/LocalModelsPickerSheets.kt")
        assertTrue(sheets.contains("SpeakerModelPickerSheet"))
        assertTrue(sheets.contains("speakerCustomSummary"))
        assertTrue(sheets.contains("\"Select speaker model\""))
        assertTrue(sheets.contains("\"Pyannote 3.0 + WeSpeaker\""))
        assertTrue(sheets.contains("\"Custom ONNX\""))
        assertTrue(sheets.contains("\"Installed\""))
        assertTrue(sheets.contains("\"Available to download\""))
        assertTrue(sheets.contains("256-dim float32 ONNX (WeSpeaker / ERes2Net)"))
        assertTrue(sheets.contains("Import segmentation model (.onnx)"))
        assertTrue(sheets.contains("Import embedding model (.onnx)"))
        val files = locate("settings/SettingsLocalModelsFilesGroup.kt")
        assertTrue(files.contains("SPEAKER SEG · ONNX"))
        assertTrue(files.contains("SPEAKER EMB · ONNX"))
    }

    @Test
    fun speakerPickerIsPureSelectionAndDownloadsOnTap() {
        val sheets = locate("settings/LocalModelsPickerSheets.kt")
        // The picker sheet is the file's last composable (the slot
        // block was folded into speakerCustomSummary).
        val sheet = sheets.substringAfter("internal fun SpeakerModelPickerSheet(")
        // Pickers never delete: no confirmation state, no Delete/Remove
        // buttons, no inline download chrome (2026-12-31 cleanup).
        assertFalse(sheet.contains("confirmDeleteBuiltin"))
        assertFalse(sheet.contains("Delete speaker models?"))
        assertFalse(sheet.contains("label = \"Delete\""))
        assertFalse(sheet.contains("label = \"Remove\""))
        assertFalse(sheet.contains("label = \"Download\""))
        assertFalse(sheet.contains("DownloadProgressRow"))
        // The old per-slot block is gone; selection is one summary row.
        assertFalse(sheets.contains("SpeakerCustomSlotBlock"))
        assertTrue(sheet.contains("speakerCustomSummary(state)"))
        // Built-in tap selects and dismisses; the download row selects,
        // downloads, and dismisses.
        assertTrue(sheet.contains("useSpeakerModelMode(SpeakerModelMode.BuiltIn)"))
        assertTrue(sheet.contains("downloadDiarizationModels()"))
        assertInOrder(
            sheet,
            "useSpeakerModelMode(SpeakerModelMode.BuiltIn)",
            "downloadDiarizationModels()",
            "onDismiss()",
        )
        // Custom summary row selects and dismisses (imports live in
        // the footer buttons, not the row).
        assertTrue(sheet.contains("useSpeakerModelMode(SpeakerModelMode.Custom)"))
        assertInOrder(
            sheet,
            "useSpeakerModelMode(SpeakerModelMode.Custom)",
            "onDismiss()",
        )
        // Import dismisses before the page-hoisted SAF launcher runs.
        assertInOrder(sheet, "onDismiss()", "onImportSpeaker(SpeakerModelSlot.Segmentation)")
        assertInOrder(sheet, "onDismiss()", "onImportSpeaker(SpeakerModelSlot.Embedding)")
        // The honest error banner stays inside the sheet.
        assertTrue(sheet.contains("diarizationError"))
        // Every picker treats a diarization download as busy.
        for ((start, end) in listOf(
            "internal fun TextModelPickerSheet(" to "internal fun SpeechModelPickerSheet(",
            "internal fun SpeechModelPickerSheet(" to "internal fun SemanticModelPickerSheet(",
            "internal fun SemanticModelPickerSheet(" to "internal fun SpeakerModelPickerSheet(",
        )) {
            val body = section(sheets, start, end)
            assertTrue(
                "$start must include diarizationDownloading in busy",
                body.contains("state.diarizationDownloading"),
            )
        }
        assertTrue(
            "SpeakerModelPickerSheet must include diarizationDownloading in busy",
            sheet.contains("state.diarizationDownloading"),
        )
    }

    @Test
    fun filesGroupShowsMissingCustomSpeakerOnnx() {
        val files = locate("settings/SettingsLocalModelsFilesGroup.kt")
        // A missing slot file still renders (no takeIf-present filter).
        assertFalse(files.contains("takeIf"))
        assertTrue(files.contains("state.customSpeakerSegmentation?.let"))
        assertTrue(files.contains("state.customSpeakerEmbedding?.let"))
        // Both slots count in installedCount whenever metadata exists.
        assertTrue(files.contains("state.customSpeakerSegmentation != null"))
        assertTrue(files.contains("state.customSpeakerEmbedding != null"))
        // Honest meta: size when present, "missing" when the file is gone.
        assertTrue(files.contains("SPEAKER SEG · ONNX · "))
        assertTrue(files.contains("SPEAKER EMB · ONNX · "))
        assertTrue(files.contains("\"missing\""))
        // Remove stays confirmation-gated through the controller.
        assertTrue(files.contains("controller.removeSpeakerModel("))
        assertTrue(files.contains("PendingModelDelete("))
    }

    @Test
    fun tapePageDeduplicatesSelfProfileAndLocalModels() {
        val tape = locate("settings/SettingsTapePage.kt")
        // Exactly one Local Models jump, in Speaker separation.
        val localModelsButtons = tape.split("label = \"Local Models\"").size - 1
        assertTrue(
            "expected exactly one Local Models button, found $localModelsButtons",
            localModelsButtons == 1,
        )
        // Your voice owns the self profile: name + count + Rename/Forget.
        assertTrue(tape.contains("otherProfiles = profiles.filter { !it.isSelf }"))
        assertTrue(tape.contains("\${selfProfile.sampleCount} sample(s)"))
        assertTrue(tape.contains("renameTarget = selfProfile"))
        assertTrue(tape.contains("forgetTarget = selfProfile"))
        // Saved voices lists only the others and drops the You pill.
        assertTrue(tape.contains("otherProfiles.forEachIndexed"))
        assertFalse(tape.contains("if (profile.isSelf)"))
        assertFalse(tape.contains("text = \"You\""))
        assertTrue(tape.contains("No other saved voices yet."))
    }
}