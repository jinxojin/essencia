package dev.essencia.mobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.essencia.mobile.search.AskVaultController
import dev.essencia.mobile.search.AskVaultView

/**
 * Mode carried across a Search-tab leave: while Ask Vault inference is
 * running, preserve whichever mode the user left in (Ask Vault stays
 * Ask Vault; Search stays Search so background generation never hijacks
 * a Search user). When inference is idle, reset to Search so the next
 * tab open defaults to Search.
 */
internal fun askModeAfterLeavingSearch(
    currentAskMode: Boolean,
    askGenerating: Boolean,
): Boolean = if (askGenerating) currentAskMode else false

/**
 * Ask Vault tab island (2026-12-23 smoothness handout): collects the
 * session's full [AskVaultUiState] locally so streaming tokens
 * recompose only this subtree — the scaffold keeps just the narrow
 * `askGenerating` flag for the dock and the inspector gate.
 */
@Composable
internal fun AskVaultTab(
    controller: AskVaultController,
    onExampleQuestion: (String) -> Unit,
    onOpenSourceCapture: (uniffi.essencia_core.CaptureFfi, Long?) -> Unit,
    onOpenSourceTask: (uniffi.essencia_core.TaskFfi) -> Unit,
    onOpenLocalModels: () -> Unit,
    onClear: () -> Unit = {},
) {
    val askState by controller.state.collectAsState()
    AskVaultView(
        state = askState,
        onExampleQuestion = onExampleQuestion,
        onOpenSourceCapture = onOpenSourceCapture,
        onOpenSourceTask = onOpenSourceTask,
        onOpenLocalModels = onOpenLocalModels,
        onClear = onClear,
    )
}
