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
 * else to [ModelsController.importCustom]. Returns the launch lambda
 * so callers keep their own busy/enable gating. Used by
 * [dev.essencia.mobile.setup.SettingsLocalAiPage] and
 * [dev.essencia.mobile.onboarding.OnboardingModelStep].
 */
@Composable
internal fun rememberModelImportLauncher(
    controller: ModelsController,
): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val displayName = openableDisplayName(context, uri) ?: ""
        if (LiteRtImport.isLitertFile(displayName)) {
            controller.importLitert(uri)
        } else {
            controller.importCustom(uri)
        }
    }
    return { launcher.launch(arrayOf("*/*")) }
}