package dev.essencia.mobile.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.ide.common.rendering.api.SessionParams
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.UiIcon
import org.junit.Rule
import org.junit.Test

/** ADR-0009 goldens: every UI glyph in both packs. The sheets double as
 *  the icon-handout inspection aid and a geometry-regression guard — any
 *  future grid or Classic XML change must re-record and re-inspect them. */
class IconPackSheetScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        renderingMode = SessionParams.RenderingMode.SHRINK,
    )

    @Test
    fun classicSheet() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                IconSheet(EssenciaIconPack.Classic)
            }
        }
    }

    @Test
    fun dotMatrixSheet() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark, iconPack = EssenciaIconPack.DotMatrix) {
                IconSheet(EssenciaIconPack.DotMatrix)
            }
        }
    }

    @Test
    fun paritySheet() {
        // Classic | Dot Matrix per glyph, one row per icon: the 1:1
        // metaphor check the icon handout asks for.
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                val colors = EssenciaTheme.colors
                Column(
                    modifier = Modifier
                        .width(240.dp)
                        .background(colors.background)
                        .padding(EssenciaSpacing.md),
                ) {
                    Row(modifier = Modifier.padding(bottom = EssenciaSpacing.sm)) {
                        Text(
                            text = "Classic",
                            fontSize = 9.sp,
                            color = colors.textMuted,
                            modifier = Modifier.width(112.dp),
                        )
                        Text(
                            text = "Dot Matrix",
                            fontSize = 9.sp,
                            color = colors.textMuted,
                        )
                    }
                    UiIcon.entries.forEach { icon ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(vertical = 2.dp),
                        ) {
                            Text(
                                text = icon.name,
                                fontSize = 8.sp,
                                color = colors.textMuted,
                                maxLines = 1,
                                modifier = Modifier.width(112.dp),
                            )
                            Icon(
                                painter = painterResource(EssenciaIcons.resource(EssenciaIconPack.Classic, icon)),
                                contentDescription = null,
                                tint = colors.textPrimary,
                                modifier = Modifier
                                    .size(24.dp)
                                    .padding(EssenciaSpacing.xs),
                            )
                            Icon(
                                painter = painterResource(EssenciaIcons.resource(EssenciaIconPack.DotMatrix, icon)),
                                contentDescription = null,
                                tint = colors.textPrimary,
                                modifier = Modifier
                                    .size(24.dp)
                                    .padding(EssenciaSpacing.xs),
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun IconSheet(pack: EssenciaIconPack) {
        val colors = EssenciaTheme.colors
        Column(
            modifier = Modifier
                .width(360.dp)
                .background(colors.background)
                .padding(EssenciaSpacing.md),
        ) {
            UiIcon.entries.chunked(5).forEach { row ->
                Row {
                    row.forEach { icon ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.width(68.dp),
                        ) {
                            Icon(
                                painter = painterResource(EssenciaIcons.resource(pack, icon)),
                                contentDescription = null,
                                tint = colors.textPrimary,
                                modifier = Modifier.size(32.dp),
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = icon.name,
                                fontSize = 8.sp,
                                color = colors.textMuted,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
        }
    }
}