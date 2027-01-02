package dev.essencia.mobile.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.ide.common.rendering.api.SessionParams
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import org.junit.Rule
import org.junit.Test

/**
 * ADR-0009 goldens for the inspector action bar split button and
 * monochrome icon actions across all three palettes, plus a 1.3x font
 * scale truncation check.
 */
class CaptureInspectorActionBarScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        renderingMode = SessionParams.RenderingMode.SHRINK,
    )

    private fun snapshotBar(
        palette: EssenciaPalette,
        mode: InspectorProcessMode,
        largeFontScale: Boolean = false,
    ) {
        paparazzi.snapshot {
            EssenciaTheme(palette) {
                Box(
                    Modifier
                        .width(360.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.md),
                ) {
                    val baseDensity = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(
                            baseDensity.density,
                            fontScale = if (largeFontScale) 1.3f else baseDensity.fontScale,
                        ),
                    ) {
                        CaptureInspectorActionBar(
                            mode = mode,
                            processing = false,
                            queued = false,
                            processEnabled = true,
                            processingStage = null,
                            onProcess = {},
                            onOpenProcessOptions = {},
                            stopProcessing = null,
                            onShare = {},
                            onEdit = {},
                            onTrash = {},
                        )
                    }
                }
            }
        }
    }

    @Test
    fun completedLight() = snapshotBar(EssenciaPalette.Light, InspectorProcessMode.Reprocess)

    @Test
    fun completedDark() = snapshotBar(EssenciaPalette.Dark, InspectorProcessMode.Reprocess)

    @Test
    fun completedExtraDark() = snapshotBar(EssenciaPalette.ExtraDark, InspectorProcessMode.Reprocess)

    @Test
    fun incompleteLight() = snapshotBar(EssenciaPalette.Light, InspectorProcessMode.Process)

    @Test
    fun incompleteDark() = snapshotBar(EssenciaPalette.Dark, InspectorProcessMode.Process)

    @Test
    fun incompleteExtraDark() = snapshotBar(EssenciaPalette.ExtraDark, InspectorProcessMode.Process)

    @Test
    fun completedLargeFontScale() = snapshotBar(
        palette = EssenciaPalette.Dark,
        mode = InspectorProcessMode.Reprocess,
        largeFontScale = true,
    )
}
