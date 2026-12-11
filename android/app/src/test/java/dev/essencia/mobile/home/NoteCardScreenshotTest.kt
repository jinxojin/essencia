package dev.essencia.mobile.home

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.ide.common.rendering.api.SessionParams
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaTheme
import org.junit.Rule
import org.junit.Test
import uniffi.essencia_core.CaptureFfi

/**
 * ADR-0009 golden screenshots for [NoteCard]: guards the truncation law
 * (essencia-mobile-ui §1.6) and the busy state (§1.7) at real strings.
 * Record with `./gradlew :app:recordPaparazziDebug`, eyeball the PNGs,
 * then commit goldens under src/test/screenshots/.
 */
class NoteCardScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        renderingMode = SessionParams.RenderingMode.SHRINK,
    )

    private fun fakeNote(
        kind: String = "text",
        title: String,
        body: String = "",
        summary: String = "",
        audioDuration: String? = null,
        aiStatus: String = "idle",
    ) = CaptureFfi(
        id = "000001a264bc990200000000",
        sourceId = "",
        kind = kind,
        title = title,
        summary = summary,
        body = body,
        createdAt = null,
        audioPath = null,
        audioAsset = null,
        audioDuration = audioDuration,
        transcript = null,
        imageCaption = null,
        imageAsset = null,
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
    fun textNoteIdle() {
        val note = fakeNote(
            title = "Call the dentist tomorrow about moving my appointment tuesday",
            body = "Call the dentist tomorrow about moving my appointment tuesday",
        )
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                NoteCard(
                    note = note,
                    processing = false,
                    processEnabled = true,
                    trashEnabled = true,
                    onProcess = {},
                    onTrash = {},
                )
            }
        }
    }

    @Test
    fun voiceNoteProcessed() {
        val note = fakeNote(
            kind = "voice",
            title = "Voice note",
            summary = "Ask not what your country can do for you",
            audioDuration = "00:27",
            aiStatus = "done",
        )
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                NoteCard(
                    note = note,
                    processing = false,
                    processEnabled = true,
                    trashEnabled = true,
                    onProcess = {},
                    onTrash = {},
                )
            }
        }
    }

    @Test
    fun processingBusyLongStrings() {
        val note = fakeNote(
            title = "A very long capture title that keeps going and going " +
                "because somebody pasted an entire paragraph into the note field",
            body = "Body copy with an extremely long unbroken " +
                "supercalifragilisticexpialidocious-supercalifragilisticexpialidocious token",
            audioDuration = "01:05:09",
            aiStatus = "fallback",
        ).apply { kind = "voice" }
        paparazzi.snapshot {
            EssenciaTheme(EssenciaPalette.Dark) {
                NoteCard(
                    note = note,
                    processing = true,
                    processEnabled = false,
                    trashEnabled = false,
                    onProcess = {},
                    onTrash = {},
                )
            }
        }
    }
}
