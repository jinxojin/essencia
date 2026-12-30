package dev.essencia.mobile.setup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pass 1.7 mechanical wiring guards: draw-phase-only filter-rail edge fades,
 *  cleaned Tape settings copy, and Speaker models in Local Models. */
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
        val tape = locate("setup/SettingsTapePage.kt")
        assertTrue(tape.contains("Speaker models required"))
        assertTrue(tape.contains("Default tape type"))
        assertTrue(tape.contains("Enroll from voice notes"))
        assertTrue(tape.contains("Record 10s voice sample"))
        assertTrue(tape.contains("Record 10s sample again"))
        assertTrue(tape.contains("No saved voices yet."))
        assertTrue(tape.contains("Install speaker models in Local Models."))
        assertTrue(tape.contains("Local Models"))
        assertFalse(tape.contains("Teach Essencia your voice"))
        val setup = locate("setup/SetupScreen.kt")
        assertTrue(setup.contains("SetupPage.LocalAi.name"))
    }

    @Test
    fun localModelsExposesSpeakerBuiltInAndCustomOnnxPicker() {
        val page = locate("setup/SettingsLocalAiPage.kt")
        assertTrue(page.contains("SpeakerModelsRow"))
        assertTrue(page.contains("Speaker models"))
        assertTrue(page.contains("Custom ONNX · Ready"))
        assertTrue(page.contains("Custom (missing model)"))
        val sheets = locate("setup/LocalAiPickerSheets.kt")
        assertTrue(sheets.contains("SpeakerModelPickerSheet"))
        assertTrue(sheets.contains("\"Built-in\""))
        assertTrue(sheets.contains("Custom ONNX"))
        assertTrue(sheets.contains("256-dim float32 ONNX (WeSpeaker / ERes2Net)"))
        assertTrue(sheets.contains("Import .onnx"))
        val files = locate("setup/SettingsLocalAiFilesGroup.kt")
        assertTrue(files.contains("SPEAKER SEG · ONNX"))
        assertTrue(files.contains("SPEAKER EMB · ONNX"))
    }
}
