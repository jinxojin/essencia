package dev.essencia.mobile.search

import dev.essencia.mobile.components.sanitizeTransportError
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pass 1.6: Ask Vault pure top canvas + under-answer Copy/Share gates. */
class AskVaultViewTest {

    @Test
    fun answerActionsHiddenOnIdleNoModelAndGenerating() {
        assertFalse(askAnswerActionsAllowed(AskVaultPhase.Idle))
        assertFalse(askAnswerActionsAllowed(AskVaultPhase.NoModel))
        assertFalse(askAnswerActionsAllowed(AskVaultPhase.Generating))
        assertTrue(askAnswerActionsAllowed(AskVaultPhase.Answered))
        assertTrue(askAnswerActionsAllowed(AskVaultPhase.Stopped))
        assertTrue(askAnswerActionsAllowed(AskVaultPhase.Failed))
    }

    @Test
    fun latestSettledAnswerNullWhileGeneratingOrBlank() {
        val generating = AskVaultUiState(
            phase = AskVaultPhase.Generating,
            question = "Q",
            answer = "partial",
            turns = listOf(AskTurn("Old", "Answer")),
        )
        assertNull(askVaultLatestSettledAnswer(generating, showLiveCard = true))
        // Idle/NoModel never surface actions either.
        assertNull(askVaultLatestSettledAnswer(AskVaultUiState(), showLiveCard = false))
        assertNull(
            askVaultLatestSettledAnswer(
                AskVaultUiState(phase = AskVaultPhase.NoModel),
                showLiveCard = false,
            ),
        )
        // Blank settled answer -> no actions.
        assertNull(
            askVaultLatestSettledAnswer(
                AskVaultUiState(
                    phase = AskVaultPhase.Answered,
                    answer = "   ",
                    turns = listOf(AskTurn("Q", "")),
                ),
                showLiveCard = false,
            ),
        )
    }

    @Test
    fun latestSettledAnswerUsesLiveCardOrNewestTurn() {
        val live = AskVaultUiState(
            phase = AskVaultPhase.Answered,
            question = "Current",
            answer = "Live refusal answer.",
            turns = listOf(AskTurn("Old", "Old answer")),
        )
        assertEquals(
            "Live refusal answer.",
            askVaultLatestSettledAnswer(live, showLiveCard = true),
        )
        val settled = AskVaultUiState(
            phase = AskVaultPhase.Answered,
            question = "Newest",
            answer = "Newest answer",
            turns = listOf(
                AskTurn("Old", "Old answer"),
                AskTurn("Newest", "Newest answer"),
            ),
        )
        assertEquals(
            "Newest answer",
            askVaultLatestSettledAnswer(settled, showLiveCard = false),
        )
        // Blank live-card answer -> no stale actions on the older turn.
        val failedBlank = AskVaultUiState(
            phase = AskVaultPhase.Failed,
            question = "Failed",
            error = "boom",
            turns = listOf(AskTurn("Old", "Old answer")),
        )
        assertNull(askVaultLatestSettledAnswer(failedBlank, showLiveCard = true))
    }

    @Test
    fun sourcesHiddenWhenTurnFailedWithoutAnswer() {
        val fakeCapture = uniffi.essencia_core.CaptureFfi(
            id = "cap-1",
            sourceId = "mobile",
            kind = "note",
            title = "Note",
            summary = "",
            body = "",
            createdAt = null,
            audioPath = null,
            audioAsset = null,
            audioDuration = null,
            transcript = null,
            imageCaption = null,
            imageAsset = null,
            aiStatus = "idle",
            aiDiscardedImage = false,
            tags = emptyList(),
            aiHlc = "",
            aiOriginDevice = "",
            links = emptyList(),
            collectionIds = emptyList(),
            trashedAt = null,
            hlc = "",
            originDevice = "dev",
            deleted = false,
        )
        assertFalse(
            askShouldShowSources(
                AskVaultUiState(
                    phase = AskVaultPhase.Failed,
                    answer = "",
                    captureSources = listOf(fakeCapture),
                    error = "boom",
                ),
            ),
        )
        assertTrue(
            askShouldShowSources(
                AskVaultUiState(
                    phase = AskVaultPhase.Answered,
                    answer = "Reply",
                    captureSources = listOf(fakeCapture),
                ),
            ),
        )
        assertEquals(
            "connection refused",
            sanitizeTransportError("text=\"connection refused\""),
        )
        assertEquals(
            "timeout",
            sanitizeTransportError("text=timeout"),
        )
    }

    @Test
    fun askVaultViewHasNoTopClearChrome() {
        val source = locateSource("AskVaultView.kt")
        assertFalse("AskVaultView must not expose onClear", source.contains("onClear"))
        assertFalse(
            "top Clear row must be removed",
            source.contains("contentDescription = \"Clear\""),
        )
        assertFalse("Clear label must be removed", source.contains("text = \"Clear\""))
    }

    private fun locateSource(fileName: String): String {
        var dir: File? = System.getProperty("user.dir")?.let(::File)
        while (dir != null) {
            val candidates = listOf(
                File(dir, "src/main/java/dev/essencia/mobile/search/$fileName"),
                File(dir, "android/app/src/main/java/dev/essencia/mobile/search/$fileName"),
                File(dir, "app/src/main/java/dev/essencia/mobile/search/$fileName"),
            )
            val hit = candidates.firstOrNull { it.isFile }
            if (hit != null) return hit.readText()
            dir = dir.parentFile
        }
        error("could not locate $fileName from ${System.getProperty("user.dir")}")
    }
}
