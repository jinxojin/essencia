package dev.essencia.mobile.components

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
 * ADR-0009 goldens for the inspector processing telemetry strip
 * (docs/COMPONENTS.md §4): determinate + indeterminate + queued
 * states across the three palettes, and the truncation-law guard at
 * 1.3x font scale. Both animations are phase-pinned — infinite
 * transitions render nondeterministically in goldens.
 */
class ProcessingCardScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        renderingMode = SessionParams.RenderingMode.SHRINK,
    )

    @Test
    fun determinateDark() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(
                    Modifier
                        .width(300.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.md),
                ) {
                    EssenciaProcessingCard(
                        label = "Transcribing",
                        counter = "3 / 12",
                        progress = 0.25f,
                        active = true,
                        onStop = {},
                        fixedOrbitPhase = 0.14f,
                    )
                }
            }
        }
    }

    @Test
    fun determinateLight() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Light) {
                Box(
                    Modifier
                        .width(300.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.md),
                ) {
                    EssenciaProcessingCard(
                        label = "Transcribing",
                        counter = "3 / 12",
                        progress = 0.25f,
                        active = true,
                        onStop = {},
                        fixedOrbitPhase = 0.14f,
                    )
                }
            }
        }
    }

    @Test
    fun indeterminateExtraDark() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.ExtraDark) {
                Box(
                    Modifier
                        .width(300.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.md),
                ) {
                    EssenciaProcessingCard(
                        label = "Identifying speakers",
                        counter = null,
                        progress = null,
                        active = true,
                        onStop = {},
                        fixedOrbitPhase = 0.14f,
                        fixedProgressPhase = 0.35f,
                    )
                }
            }
        }
    }

    @Test
    fun queuedDark() {
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(
                    Modifier
                        .width(300.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.md),
                ) {
                    // Queued: quiet bare track, no orbit, no motion.
                    EssenciaProcessingCard(
                        label = "Queued",
                        counter = null,
                        progress = null,
                        active = false,
                        onStop = {},
                    )
                }
            }
        }
    }

    @Test
    fun determinateLargeFontScale() {
        // Truncation law at 1.3x font scale (ADR-0080): the stage verb
        // ellipsizes beside the counter; the mono counter and the Stop
        // control never clip or wrap vertically.
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(
                    Modifier
                        .width(300.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.md),
                ) {
                    val baseDensity = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(
                            baseDensity.density,
                            fontScale = 1.3f,
                        ),
                    ) {
                        EssenciaProcessingCard(
                            label = "Identifying speakers",
                            counter = "12 / 24",
                            progress = 0.5f,
                            active = true,
                            onStop = {},
                            fixedOrbitPhase = 0.14f,
                        )
                    }
                }
            }
        }
    }
}