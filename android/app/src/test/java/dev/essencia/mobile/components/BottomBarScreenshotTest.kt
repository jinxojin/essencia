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
import dev.essencia.mobile.theme.EssenciaIconPack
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
    fun forYouSelectedDotMatrix() {
        // Dot Matrix pack (2026-12-24 icon handout): the same selected-
        // pill dock with the generated 11x11 glyphs.
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark, iconPack = EssenciaIconPack.DotMatrix) {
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
    fun searchInputDockAskMode() {
        // ADR-0109 §5 phase 5: Ask mode swaps the trailing clear slot
        // for the Send/Stop slot (highlightFill here — the typed
        // question makes Send actionable); the inner row keeps the
        // 64.dp locked height (ADR-0019).
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(modifier = Modifier.width(360.dp)) {
                    EssenciaBottomBar(
                        destination = EssenciaDestination.Search,
                        onSelect = {},
                        searchActive = true,
                        searchQuery = "dentist appointment",
                        onSearchQueryChange = {},
                        onCloseSearch = {},
                        askMode = true,
                        searchFieldCanFocus = false,
                    )
                }
            }
        }
    }

    @Test
    fun searchInputDockAskGenerating() {
        // Same row while the answer streams: the slot turns into Stop
        // (still highlightFill/highlightInk), field stays focused-able.
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(modifier = Modifier.width(360.dp)) {
                    EssenciaBottomBar(
                        destination = EssenciaDestination.Search,
                        onSelect = {},
                        searchActive = true,
                        searchQuery = "dentist appointment",
                        onSearchQueryChange = {},
                        onCloseSearch = {},
                        askMode = true,
                        askGenerating = true,
                        searchFieldCanFocus = false,
                    )
                }
            }
        }
    }

    @Test
    fun searchModeSwitcherSearchSelected() {
        // 2026-12-24 switcher handout: the Search tab's floating capsule
        // with Search selected (Dark) — highlightFill pill + highlightInk.
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(modifier = Modifier.width(360.dp)) {
                    SearchModeSwitcher(
                        askMode = false,
                        onSelectAskMode = {},
                    )
                }
            }
        }
    }

    @Test
    fun searchModeSwitcherAskSelectedLight() {
        // Ask Vault selected (Light): the same capsule with the second
        // pill highlighted.
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Light) {
                Box(modifier = Modifier.width(360.dp)) {
                    SearchModeSwitcher(
                        askMode = true,
                        onSelectAskMode = {},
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
