package dev.essencia.mobile.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.ide.common.rendering.api.SessionParams
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import org.junit.Rule
import org.junit.Test

/** ADR-0009 goldens for all 6 three-frame Pica dot-matrix mascots and
 *  Light-theme `pica_W` inversion verification. */
class MascotSheetScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        renderingMode = SessionParams.RenderingMode.SHRINK,
    )

    @Test
    fun mascotsDarkSheet() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                val colors = EssenciaTheme.colors
                Column(
                    modifier = Modifier
                        .background(colors.background)
                        .padding(EssenciaSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    PicaMascotPose.entries.forEach { pose ->
                        MascotPoseRow(pose = pose, frames = listOf(0, 1, 2))
                    }
                }
            }
        }
    }

    @Test
    fun mascotsLightSheet() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Light) {
                val colors = EssenciaTheme.colors
                Column(
                    modifier = Modifier
                        .background(colors.background)
                        .padding(EssenciaSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    PicaMascotPose.entries.forEach { pose ->
                        MascotPoseRow(pose = pose, frames = listOf(0))
                    }
                }
            }
        }
    }

    @Composable
    private fun MascotPoseRow(pose: PicaMascotPose, frames: List<Int>) {
        val colors = EssenciaTheme.colors
        Column(verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs)) {
            Text(
                text = pose.name.uppercase(),
                fontSize = 10.sp,
                color = colors.textMuted,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                frames.forEach { frame ->
                    PicaMascot(
                        pose = pose,
                        animate = false,
                        frameOverride = frame,
                    )
                }
            }
        }
    }
}
