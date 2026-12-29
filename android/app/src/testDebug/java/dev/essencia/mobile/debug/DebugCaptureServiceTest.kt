package dev.essencia.mobile.debug

import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.LiteRtImport
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.engineForModelFile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test

/** JVM regression tests for the debug harness LiteRT-LM override
 *  resolution ([DebugCaptureService.resolveLiteRtOverride]): a requested
 *  LiteRT bundle that is missing must stay on the experimental route with
 *  a null active file (the service turns that into an honest ok=false
 *  error), never a silent fallback to llama.cpp or the persisted preset.
 *  Pure companion logic — no Android runtime, no new dependencies. */
class DebugCaptureServiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun missingBuiltinOverrideRoutesExperimentalWithNullBundle() {
        val modelsDir = tmp.newFolder("models")
        val resolution = DebugCaptureService.resolveLiteRtOverride(modelsDir, LiteRtPreset.ID)
        assertNull("built-in bundle absent from an empty modelsDir", resolution.bundle)
        assertEquals(LiteRtPreset.FILE_NAME, resolution.routingName)
        assertEquals(
            "a missing built-in override must route experimental, never llama.cpp",
            InferenceEngine.LITERT_EXPERIMENTAL,
            engineForModelFile(resolution.routingName),
        )
    }

    @Test
    fun missingCustomOverrideRoutesExperimentalWithNullBundle() {
        val modelsDir = tmp.newFolder("models")
        val resolution = DebugCaptureService.resolveLiteRtOverride(modelsDir, "missing.litertlm")
        assertNull("custom bundle absent from an empty modelsDir", resolution.bundle)
        assertEquals("missing.litertlm", resolution.routingName)
        assertEquals(
            "a missing custom override must route experimental, never llama.cpp",
            InferenceEngine.LITERT_EXPERIMENTAL,
            engineForModelFile(resolution.routingName),
        )
    }

    @Test
    fun installedCustomBundleResolvesToItsFile() {
        val modelsDir = tmp.newFolder("models")
        val bundle = File(LiteRtPreset.storageDir(modelsDir), "custom.litertlm")
        bundle.parentFile?.mkdirs()
        bundle.writeText("stub")
        val resolution = DebugCaptureService.resolveLiteRtOverride(modelsDir, "custom.litertlm")
        assertEquals(bundle, resolution.bundle)
        assertEquals("custom.litertlm", resolution.routingName)
        assertEquals(InferenceEngine.LITERT_EXPERIMENTAL, engineForModelFile(resolution.routingName))
    }

    @Test
    fun nonLitertlmTypoIsNeverMisclassifiedAsCustomBundle() {
        // sanitizeActivePresetId falls back to the built-in id for any
        // string that is not a bare .litertlm name, so the service never
        // lets "typo-gguf" enter the custom-bundle branch.
        assertEquals(LiteRtPreset.ID, LiteRtImport.sanitizeActivePresetId("typo-gguf"))
        val modelsDir = tmp.newFolder("models")
        val resolution = DebugCaptureService.resolveLiteRtOverride(modelsDir, "typo-gguf")
        assertNull(resolution.bundle)
        assertFalse(
            "a typo must not masquerade as a .litertlm route",
            LiteRtImport.isLitertFile(resolution.routingName),
        )
        assertEquals(InferenceEngine.LLAMA_STABLE, engineForModelFile(resolution.routingName))
        assertTrue(LiteRtImport.scanImported(modelsDir).isEmpty())
    }

    // ---- Harness extras: tags CSV + marker body (task_mobile_bench_audio_suites) ----

    @Test
    fun csvTagsTrimAndKeepOrder() {
        assertEquals(
            listOf("tape", "roadmap", "budget"),
            DebugCaptureService.parseCsvTags("tape, roadmap, budget"),
        )
    }

    @Test
    fun csvTagsDropBlanksAndCollapseCaseDuplicates() {
        assertEquals(
            listOf("tape", "meeting"),
            DebugCaptureService.parseCsvTags(" tape ,, TAPE;meeting "),
        )
    }

    @Test
    fun csvTagsEmptyAndNullYieldNothing() {
        assertTrue(DebugCaptureService.parseCsvTags(null).isEmpty())
        assertTrue(DebugCaptureService.parseCsvTags("   ").isEmpty())
        assertTrue(DebugCaptureService.parseCsvTags(",, ; ").isEmpty())
    }

    @Test
    fun csvTagsCapAtHarnessLimit() {
        val raw = (1..20).joinToString(",") { "tag$it" }
        assertEquals(12, DebugCaptureService.parseCsvTags(raw).size)
    }

    @Test
    fun markersRenderBracketedAndBareStamps() {
        assertEquals(
            "[00:12] Alice opens\n[01:30] Budget decision",
            DebugCaptureService.formatMarkersBody("00:12 Alice opens, [1:30] Budget decision"),
        )
    }

    @Test
    fun markersKeepHourStampUnpadded() {
        assertEquals(
            "[1:02:05] Wrap up",
            DebugCaptureService.formatMarkersBody("[1:02:05] Wrap up"),
        )
    }

    @Test
    fun markersDropLabelOnlyStampAndSkipGarbage() {
        assertEquals(
            "[03:45]\n[05:00] Risks",
            DebugCaptureService.formatMarkersBody("3:45, not a stamp, 5:00 Risks"),
        )
    }

    @Test
    fun markersDedupeIdenticalLines() {
        assertEquals(
            "[02:00] Same note",
            DebugCaptureService.formatMarkersBody("2:00 Same note, [02:00] Same note"),
        )
    }

    @Test
    fun markersEmptyInputYieldsEmptyBody() {
        assertEquals("", DebugCaptureService.formatMarkersBody(null))
        assertEquals("", DebugCaptureService.formatMarkersBody("  "))
    }

    // ---- Harness extras: transcript-fed tape bench -------------------------

    @Test
    fun transcriptCandidateDirsCoverInternalAndExternalRoots() {
        val fixturesDir = tmp.newFolder("fixtures")
        val external = tmp.newFolder("external")
        assertEquals(
            listOf(fixturesDir, File(fixturesDir, "transcripts"), external),
            DebugCaptureService.transcriptCandidateDirs(fixturesDir, external),
        )
        assertEquals(
            listOf(fixturesDir, File(fixturesDir, "transcripts"), null),
            DebugCaptureService.transcriptCandidateDirs(fixturesDir, null),
        )
    }

    @Test
    fun readTranscriptTextTrimsAndRejectsBlankOrMissing() {
        val fixturesDir = tmp.newFolder("fixtures")
        val committed = File(fixturesDir, "tape_meeting.txt")
        committed.writeText("  [00:00] morning everyone\n[00:14] migration done\n")
        assertEquals(
            "[00:00] morning everyone\n[00:14] migration done",
            DebugCaptureService.readTranscriptText(committed),
        )
        val blank = File(fixturesDir, "blank.txt")
        blank.writeText("   \n  ")
        assertNull("a blank transcript stays null (normal audio path)", DebugCaptureService.readTranscriptText(blank))
        assertNull(
            "a missing transcript stays null",
            DebugCaptureService.readTranscriptText(File(fixturesDir, "absent.txt")),
        )
        assertNull(
            "no extra stays null",
            DebugCaptureService.readTranscriptText(null),
        )
    }
}
