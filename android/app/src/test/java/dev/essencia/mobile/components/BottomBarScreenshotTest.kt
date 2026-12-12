package dev.essencia.mobile.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.ide.common.rendering.api.SessionParams
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import org.junit.Rule
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.junit.Test

/** ADR-0009 goldens for the bottom bar selected-pill and progress hairline. */
class BottomBarScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        renderingMode = SessionParams.RenderingMode.SHRINK,
    )

    @Test
    fun forYouSelected() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(modifier = Modifier.width(360.dp)) {
                    EssenciaBottomBar(
                        destination = EssenciaDestination.ForYou,
                        onSelect = {},
                    )
                }
            }
        }
    }

    @Test
    fun forYouSelectedLight() {
        // Light palette selected tab: Essential Yellow fill + ink
        // (ADR-0074/0080 — previously verified on device only).
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Light) {
                Box(modifier = Modifier.width(360.dp)) {
                    EssenciaBottomBar(
                        destination = EssenciaDestination.ForYou,
                        onSelect = {},
                    )
                }
            }
        }
    }

    @Test
    fun settingsSelected() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(modifier = Modifier.width(360.dp)) {
                    EssenciaBottomBar(
                        destination = EssenciaDestination.Settings,
                        onSelect = {},
                    )
                }
            }
        }
    }

    @Test
    fun searchInputDock() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(modifier = Modifier.width(360.dp)) {
                    EssenciaBottomBar(
                        destination = EssenciaDestination.Search,
                        onSelect = {},
                        searchActive = true,
                        searchQuery = "route",
                        onSearchQueryChange = {},
                        onCloseSearch = {},
                        // Deterministic render: Paparazzi focus for text
                        // fields is nondeterministic (and requesting focus
                        // crashes the host input pipeline), so the golden
                        // captures layout/affordances with the field
                        // unfocused. Focused appearance is device-verified.
                        searchFieldCanFocus = false,
                    )
                }
            }
        }
    }

    @Test
    fun progressBar() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                val colors = EssenciaTheme.colors
                Column(
                    modifier = Modifier
                        .width(360.dp)
                        .background(colors.surface)
                        .padding(EssenciaSpacing.md),
                ) {
                    EssenciaProgressBar(progress = 0.42f)
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    EssenciaProgressBar(progress = 1f)
                }
            }
        }
    }
}
