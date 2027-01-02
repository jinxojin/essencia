package dev.essencia.mobile.models

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import dev.essencia.mobile.openableDisplayName

/**
 * Shared SAF model-import launcher (post-v0.6.2 dedup): one
 * OpenDocument picker routes the chosen file by extension —
 * LiteRT-LM bundles go to [ModelsController.importLitert], everything
 * else to [ModelsController.importCustom]. [target] validates the
 * probed kind against the picker card that opened it (2026-12-23):
 * LiteRT bundles belong to Text/Vision only. Returns the launch lambda
 * so callers keep their own busy/enable gating. Callers hoist this
 * above any modal sheet so the SAF result outlives the sheet. Used by
 * [dev.essencia.mobile.settings.SettingsLocalModelsPage] and
 * [dev.essencia.mobile.onboarding.OnboardingModelStep].
 */
@Composable
internal fun rememberModelImportLauncher(
    controller: ModelsController,
    target: ModelImportTarget = ModelImportTarget.ANY,
): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val displayName = openableDisplayName(context, uri) ?: ""
        if (LiteRtImport.isLitertFile(displayName)) {
            if (target == ModelImportTarget.ANY || target == ModelImportTarget.TEXT_VISION) {
                controller.importLitert(uri)
            } else {
                controller.setMessage(
                    "LiteRT-LM bundles belong in Text/Vision model.",
                    isError = true,
                )
            }
        } else {
            controller.importCustom(uri, target)
        }
    }
    return { launcher.launch(arrayOf("*/*")) }
}

/** Companion launcher for the two-part GGUF prompt (2026-12-23):
 *  one OpenDocument picker feeds [ModelsController.importCompanionGguf]
 *  with the open prompt. [currentPrompt] is read at result time, so
 *  the sheet can dismiss while the picker is open. Hoist above any
 *  modal sheet — a launcher inside a sheet dies with it. */
@Composable
internal fun rememberCompanionGgufImportLauncher(
    controller: ModelsController,
    currentPrompt: () -> PendingGgufPairPrompt?,
): () -> Unit {
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        currentPrompt()?.let { prompt ->
            controller.importCompanionGguf(uri, prompt)
        }
    }
    return { launcher.launch(arrayOf("*/*")) }
}