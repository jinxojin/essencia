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
import uniffi.essencia_core.CaptureFfi

/** ADR-0009 goldens for the desktop-style capture card. */
class DesktopCaptureCardScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        renderingMode = SessionParams.RenderingMode.SHRINK,
    )

    private fun fakeNote(
        kind: String = "note",
        title: String,
        body: String = "",
        summary: String = "",
        audioDuration: String? = null,
        aiStatus: String = "idle",
        imageAsset: String? = null,
    ) = CaptureFfi(
        id = "000001a264bc990200000000",
        sourceId = "",
        kind = kind,
        title = title,
        summary = summary,
        body = body,
        createdAt = "2026-12-11T13:22:00+01:00",
        audioPath = null,
        audioAsset = null,
        audioDuration = audioDuration,
        transcript = null,
        imageCaption = null,
        imageAsset = imageAsset,
        aiStatus = aiStatus,
        aiDiscardedImage = false,
        tags = emptyList(),
        aiHlc = "",
        aiOriginDevice = "",
        links = emptyList(),
        collectionIds = emptyList(),
        trashedAt = null,
        hlc = "000001a264bc990200000000",
        originDevice = "f33175bd9fb08342",
        deleted = false,
    )

    @Test
    fun textCard() {
        val note = fakeNote(
            title = "Water the plants tomorrow after lunch",
            body = "Water the plants tomorrow after lunch",
            summary = "Reminder to water the plants tomorrow after lunch.",
            aiStatus = "completed",
        )
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(
                    Modifier
                        .width(200.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.sm),
                ) {
                    DesktopCaptureCard(
                        note = note,
                        processing = false,
                        imageFile = null,
                        onClick = {},
                        // Pinned inside the 24h window: meta stamp is
                        // the capture time, deterministically.
                        now = java.time.Instant.parse("2026-12-11T18:22:00Z"),
                    )
                }
            }
        }
    }

    @Test
    fun textCardLargeFontScale() {
        // Truncation law at 1.3x font scale (ADR-0080): the title
        // ellipsizes beside the stamp instead of pushing it out,
        // and the card hugs to the scaled text.
        val note = fakeNote(
            title = "Water the plants tomorrow after lunch and then " +
                "check the soil moisture before the weekend arrives",
            body = "Water the plants tomorrow after lunch",
            summary = "Reminder to water the plants tomorrow after lunch.",
            aiStatus = "completed",
        )
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(
                    Modifier
                        .width(200.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.sm),
                ) {
                    val baseDensity = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(
                            baseDensity.density,
                            fontScale = 1.3f,
                        ),
                    ) {
                        DesktopCaptureCard(
                            note = note,
                            processing = false,
                            imageFile = null,
                            onClick = {},
                            now = java.time.Instant.parse("2026-12-11T18:22:00Z"),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun voiceCardProcessing() {
        val note = fakeNote(
            kind = "voice",
            title = "Voice note",
            audioDuration = "00:27",
            aiStatus = "processing",
        )
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(
                    Modifier
                        .width(200.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.sm),
                ) {
                    DesktopCaptureCard(
                        note = note,
                        processing = true,
                        imageFile = null,
                        onClick = {},
                        now = java.time.Instant.parse("2026-12-11T18:22:00Z"),
                        // Pinned comet phase: infinite transitions
                        // render nondeterministically in goldens.
                        processingPhase = 0.30f,
                    )
                }
            }
        }
    }

    @Test
    fun screenshotCardLongStrings() {
        val note = fakeNote(
            kind = "screenshot",
            title = "A very long screenshot title that keeps going and going " +
                "because somebody captured an entire paragraph",
            body = "Body copy with an extremely long unbroken " +
                "supercalifragilisticexpialidocious-supercalifragilisticexpialidocious token",
            imageAsset = "missing-blob-hash",
        )
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                Box(
                    Modifier
                        .width(200.dp)
                        .background(EssenciaTheme.colors.background)
                        .padding(EssenciaSpacing.sm),
                ) {
                    DesktopCaptureCard(
                        note = note,
                        processing = false,
                        imageFile = java.io.File("/nonexistent/blob"),
                        onClick = {},
                        // Pinned beyond the 24h window: meta stamp
                        // is the date, deterministically.
                        now = java.time.Instant.parse("2026-12-20T12:22:00Z"),
                    )
                }
            }
        }
    }
}
