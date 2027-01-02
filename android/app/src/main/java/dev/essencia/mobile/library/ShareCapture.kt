package dev.essencia.mobile.library

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.essencia.mobile.components.ADW_CARD_RADIUS
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaColorPalette
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.TapeSegmentFfi
import uniffi.essencia_core.TaskFfi
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Capture share sheet: format tiles (Image / PDF / Markdown), live scaled
 * previews of the actual rendered export, a `Card` / `Photo only` style toggle
 * for image captures, Share, and Save.
 *
 * Uses only native Android `Canvas`, `StaticLayout`, `PdfDocument`, and
 * `PdfRenderer` — zero external rendering dependencies. Files stage under
 * `cache/share/` and leave via `FileProvider`.
 */
// ---------------------------------------------------------------------------
// Sheet UI
// ---------------------------------------------------------------------------

@Composable
fun CaptureShareSheet(
    note: CaptureFfi,
    tasks: List<TaskFfi>,
    imageFile: File?,
    markdown: () -> String?,
    onDismiss: () -> Unit,
    tapeSegments: List<TapeSegmentFfi> = emptyList(),
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val photoFile = imageFile?.takeIf { it.isFile }
    var format by remember(note.id) { mutableStateOf(ShareFormat.IMAGE) }
    var imageStyle by remember(note.id) { mutableStateOf(ImageShareStyle.CARD) }
    var busy by remember(note.id) { mutableStateOf(false) }
    var pendingSaveFormat by remember(note.id) { mutableStateOf(ShareFormat.MARKDOWN) }
    var pendingSaveStyle by remember(note.id) { mutableStateOf(ImageShareStyle.CARD) }

    val model = remember(note, tasks, photoFile?.path) {
        buildShareExportModel(note, tasks, photoFile)
    }
    val durationMs = remember(note.audioDuration) {
        parseDurationLabelToMs(note.audioDuration)
    }
    val srtText = remember(note.transcript, tapeSegments, durationMs) {
        buildCaptureSrt(note.transcript, tapeSegments, durationMs)
    }
    val plainText = remember(model) {
        buildCapturePlainText(model)
    }
    val availableFormats = remember(srtText) {
        ShareFormat.entries.filter { it != ShareFormat.SRT || srtText != null }
    }
    LaunchedEffect(availableFormats) {
        if (format !in availableFormats) format = ShareFormat.IMAGE
    }
    val cardPalette = remember(colors) { ExportPalette.fromEssenciaPalette(colors) }
    val markdownPreview by produceState("", note.id, tasks, format) {
        if (format == ShareFormat.MARKDOWN) {
            value = withContext(Dispatchers.IO) {
                markdown() ?: fallbackMarkdown(note, tasks)
            }
        }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val file = buildShareFile(
                            context = context,
                            format = pendingSaveFormat,
                            imageStyle = pendingSaveStyle,
                            note = note,
                            tasks = tasks,
                            imageFile = photoFile,
                            markdown = markdown,
                            palette = cardPalette,
                            tapeSegments = tapeSegments,
                        )
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            file.inputStream().use { it.copyTo(out) }
                        }
                    }
                }
            }
        }
    }

    fun shareCurrent() {
        if (busy) return
        busy = true
        val chosenFormat = format
        val chosenStyle = imageStyle
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    buildShareFile(
                        context = context,
                        format = chosenFormat,
                        imageStyle = chosenStyle,
                        note = note,
                        tasks = tasks,
                        imageFile = photoFile,
                        markdown = markdown,
                        palette = cardPalette,
                        tapeSegments = tapeSegments,
                    )
                }.getOrNull()
            }
            busy = false
            if (file != null) {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file,
                )
                val mime = if (
                    chosenFormat == ShareFormat.IMAGE &&
                    resolveImageShareAction(photoFile != null, chosenStyle) ==
                    ShareExportAction.EXPORT_RAW_PHOTO
                ) {
                    guessImageMime(file)
                } else {
                    chosenFormat.mimeType
                }
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, note.title)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Share capture"))
                onDismiss()
            }
        }
    }

    EssenciaModalSheet(onDismiss = onDismiss) {
        // Live scaled preview matching the active format and style.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp),
            contentAlignment = Alignment.Center,
        ) {
            when (format) {
                ShareFormat.IMAGE -> {
                    val action = resolveImageShareAction(photoFile != null, imageStyle)
                    val previewBitmap by produceState<Bitmap?>(
                        initialValue = null,
                        note.id,
                        photoFile?.path,
                        imageStyle,
                        cardPalette,
                    ) {
                        value = withContext(Dispatchers.Default) {
                            runCatching {
                                if (action == ShareExportAction.EXPORT_RAW_PHOTO && photoFile != null) {
                                    decodeScaled(photoFile, 640)
                                } else {
                                    renderCardBitmap(model, cardPalette, targetWidth = 540)
                                }
                            }.getOrNull()
                        }
                    }
                    if (previewBitmap != null) {
                        Image(
                            bitmap = previewBitmap!!.asImageBitmap(),
                            contentDescription = if (action == ShareExportAction.EXPORT_RAW_PHOTO) {
                                "Photo preview"
                            } else {
                                "Rendered card preview"
                            },
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .height(220.dp)
                                .clip(RoundedCornerShape(ADW_CARD_RADIUS))
                                .border(
                                    1.dp,
                                    colors.dividerStrong,
                                    RoundedCornerShape(ADW_CARD_RADIUS),
                                ),
                        )
                    } else {
                        PreviewPlaceholder("Rendering preview…")
                    }
                }
                ShareFormat.PDF -> {
                    val pdfPreview by produceState<Bitmap?>(
                        initialValue = null,
                        note.id,
                        photoFile?.path,
                        tasks,
                    ) {
                        value = withContext(Dispatchers.Default) {
                            renderPdfFirstPagePreview(context, model, maxWidth = 480)
                        }
                    }
                    if (pdfPreview != null) {
                        Image(
                            bitmap = pdfPreview!!.asImageBitmap(),
                            contentDescription = "PDF page 1 preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .height(220.dp)
                                .clip(RoundedCornerShape(EssenciaRadius.small))
                                .border(
                                    1.dp,
                                    colors.dividerStrong,
                                    RoundedCornerShape(EssenciaRadius.small),
                                ),
                        )
                    } else {
                        PreviewPlaceholder("Rendering PDF…")
                    }
                }
                ShareFormat.MARKDOWN, ShareFormat.SRT, ShareFormat.PLAIN_TEXT -> {
                    val previewText = when (format) {
                        ShareFormat.SRT -> srtText.orEmpty()
                        ShareFormat.PLAIN_TEXT -> plainText
                        else -> markdownPreview.ifBlank { "Preparing Markdown…" }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(ADW_CARD_RADIUS))
                            .background(colors.surfaceRaised)
                            .border(
                                1.dp,
                                colors.dividerSubtle,
                                RoundedCornerShape(ADW_CARD_RADIUS),
                            )
                            .padding(EssenciaSpacing.md)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = previewText,
                            color = colors.textSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = EssenciaTypeSizes.caption,
                        )
                    }
                }
            }
        }

        if (format == ShareFormat.IMAGE && photoFile != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Row(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .clip(CircleShape)
                    .background(colors.surfaceRaised)
                    .border(1.dp, colors.dividerSubtle, CircleShape)
                    .padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ImageShareStyle.entries.forEach { candidate ->
                    val selected = candidate == imageStyle
                    Surface(
                        onClick = { imageStyle = candidate },
                        shape = CircleShape,
                        color = if (selected) colors.highlightFill else colors.surfaceRaised,
                    ) {
                        Text(
                            text = candidate.label,
                            color = if (selected) colors.highlightInk else colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                            modifier = Modifier.padding(
                                horizontal = EssenciaSpacing.md,
                                vertical = EssenciaSpacing.xs,
                            ),
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        ) {
            availableFormats.forEach { candidate ->
                val selected = candidate == format
                Surface(
                    onClick = { format = candidate },
                    shape = RoundedCornerShape(ADW_CARD_RADIUS),
                    color = colors.surfaceRaised,
                    border = if (selected) {
                        BorderStroke(1.5.dp, colors.textPrimary)
                    } else {
                        null
                    },
                    modifier = Modifier
                        .widthIn(min = 84.dp)
                        .heightIn(min = 76.dp)
                        .semantics { contentDescription = candidate.label },
                ) {
                    Column(
                        modifier = Modifier.padding(
                            horizontal = EssenciaSpacing.smd,
                            vertical = EssenciaSpacing.smd,
                        ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            painter = EssenciaIcons.painter(candidate.icon),
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(24.dp),
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Text(
                            candidate.label,
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.small,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Surface(
            onClick = { shareCurrent() },
            shape = CircleShape,
            color = colors.highlightFill,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = EssenciaIcons.painter(UiIcon.ShareUpload),
                        contentDescription = null,
                        tint = colors.highlightInk,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    Text(
                        "Share",
                        color = colors.highlightInk,
                        fontSize = EssenciaTypeSizes.body,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        AdwButton(
            label = "Save",
            variant = EssenciaButtonVariant.Ghost,
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy,
            onClick = {
                pendingSaveFormat = format
                pendingSaveStyle = imageStyle
                val ext = if (
                    format == ShareFormat.IMAGE &&
                    resolveImageShareAction(photoFile != null, imageStyle) ==
                    ShareExportAction.EXPORT_RAW_PHOTO &&
                    photoFile != null
                ) {
                    photoFile.extension.ifBlank { "jpg" }
                } else {
                    format.extension
                }
                saveLauncher.launch(shareFileName(note, ext))
            },
        )
    }
}

@Composable
private fun PreviewPlaceholder(label: String) {
    val colors = EssenciaTheme.colors
    Box(
        modifier = Modifier
            .size(width = 160.dp, height = 210.dp)
            .clip(RoundedCornerShape(ADW_CARD_RADIUS))
            .background(colors.surfaceRaised)
            .border(1.dp, colors.dividerSubtle, RoundedCornerShape(ADW_CARD_RADIUS)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = colors.textMuted,
            fontSize = EssenciaTypeSizes.caption,
            fontFamily = FontFamily.Monospace,
        )
    }
}

// ---------------------------------------------------------------------------
// File building (IO)
// ---------------------------------------------------------------------------

private fun shareFileName(note: CaptureFfi, extension: String): String {
    val slug = note.title.lowercase(Locale.ROOT)
        .map { if (it.isLetterOrDigit()) it else '-' }
        .joinToString("")
        .replace(Regex("-+"), "-")
        .trim('-')
        .take(48)
        .trim('-')
    val base = slug.ifBlank { "capture-${note.id.take(8)}" }
    return "$base.$extension"
}

private fun guessImageMime(file: File): String = when (file.extension.lowercase(Locale.ROOT)) {
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    else -> "image/png"
}

private fun buildShareFile(
    context: Context,
    format: ShareFormat,
    imageStyle: ImageShareStyle,
    note: CaptureFfi,
    tasks: List<TaskFfi>,
    imageFile: File?,
    markdown: () -> String?,
    palette: ExportPalette,
    tapeSegments: List<TapeSegmentFfi> = emptyList(),
): File {
    val dir = File(context.cacheDir, "share").apply { mkdirs() }
    val model = buildShareExportModel(note, tasks, imageFile)
    return when (format) {
        ShareFormat.MARKDOWN -> {
            val file = File(dir, shareFileName(note, format.extension))
            val text = markdown() ?: fallbackMarkdown(note, tasks)
            file.writeText(text, Charsets.UTF_8)
            file
        }
        ShareFormat.SRT -> {
            val file = File(dir, shareFileName(note, format.extension))
            val durationMs = parseDurationLabelToMs(note.audioDuration)
            val srt = buildCaptureSrt(note.transcript, tapeSegments, durationMs).orEmpty()
            file.writeText(srt, Charsets.UTF_8)
            file
        }
        ShareFormat.PLAIN_TEXT -> {
            val file = File(dir, shareFileName(note, format.extension))
            file.writeText(buildCapturePlainText(model), Charsets.UTF_8)
            file
        }
        ShareFormat.IMAGE -> {
            val action = resolveImageShareAction(model.imageFile != null, imageStyle)
            if (action == ShareExportAction.EXPORT_RAW_PHOTO && model.imageFile != null) {
                val ext = model.imageFile.extension.ifBlank { "jpg" }
                val file = File(dir, shareFileName(note, ext))
                model.imageFile.copyTo(file, overwrite = true)
                file
            } else {
                val file = File(dir, shareFileName(note, format.extension))
                val bitmap = renderCardBitmap(model, palette, targetWidth = 1080)
                try {
                    FileOutputStream(file).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                } finally {
                    bitmap.recycle()
                }
                file
            }
        }
        ShareFormat.PDF -> {
            val file = File(dir, shareFileName(note, format.extension))
            renderPdf(file, model)
            file
        }
    }
}
