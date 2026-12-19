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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.essencia.mobile.R
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.theme.EssenciaColorPalette
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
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
internal enum class ShareFormat(
    val label: String,
    val iconRes: Int,
    val extension: String,
    val mimeType: String,
) {
    IMAGE("Image", R.drawable.ic_share_image, "png", "image/png"),
    PDF("PDF", R.drawable.ic_share_pdf, "pdf", "application/pdf"),
    MARKDOWN(
        "Markdown",
        R.drawable.ic_share_markdown,
        "md",
        // text/plain maximizes chooser reach for a .md payload.
        "text/plain",
    ),
}

internal enum class ImageShareStyle(val label: String) {
    CARD("Card"),
    PHOTO_ONLY("Photo only"),
}

internal enum class ShareExportAction {
    EXPORT_RAW_PHOTO,
    RENDER_CARD_PNG,
}

internal fun resolveImageShareAction(
    hasImageFile: Boolean,
    style: ImageShareStyle,
): ShareExportAction =
    if (hasImageFile && style == ImageShareStyle.PHOTO_ONLY) {
        ShareExportAction.EXPORT_RAW_PHOTO
    } else {
        ShareExportAction.RENDER_CARD_PNG
    }

internal data class ExportTask(
    val title: String,
    val completed: Boolean,
    val dueLabel: String,
)

internal data class ExportLink(
    val title: String,
    val url: String,
    val domain: String,
)

internal data class ShareExportModel(
    val kindLabel: String,
    val timestampLabel: String,
    val dateOnlyLabel: String,
    val title: String,
    val summary: String,
    val bodyParagraphs: List<String>,
    val transcript: String?,
    val tags: List<String>,
    val tasks: List<ExportTask>,
    val links: List<ExportLink>,
    val imageFile: File?,
)

internal data class ExportPalette(
    val matte: Int,
    val card: Int,
    val surfaceRaised: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textMuted: Int,
    val divider: Int,
    val dividerStrong: Int,
    val accentYellow: Int,
    val accentInk: Int,
) {
    companion object {
        fun fromEssenciaPalette(p: EssenciaColorPalette): ExportPalette = ExportPalette(
            matte = p.background.toArgb(),
            card = p.surface.toArgb(),
            surfaceRaised = p.surfaceRaised.toArgb(),
            textPrimary = p.textPrimary.toArgb(),
            textSecondary = p.textSecondary.toArgb(),
            textMuted = p.textMuted.toArgb(),
            divider = p.dividerSubtle.toArgb(),
            dividerStrong = p.dividerStrong.toArgb(),
            accentYellow = p.essentialYellow.toArgb(),
            accentInk = p.essentialYellowInk.toArgb(),
        )

        /** Print-clean light editorial paper palette regardless of app theme. */
        fun editorialPaper(): ExportPalette = ExportPalette(
            matte = AndroidColor.rgb(255, 255, 255),
            card = AndroidColor.rgb(255, 255, 255),
            surfaceRaised = AndroidColor.rgb(244, 244, 244),
            textPrimary = AndroidColor.rgb(20, 20, 20),
            textSecondary = AndroidColor.rgb(102, 102, 102),
            textMuted = AndroidColor.rgb(136, 136, 136),
            divider = AndroidColor.rgb(226, 226, 226),
            dividerStrong = AndroidColor.rgb(204, 204, 204),
            accentYellow = AndroidColor.rgb(212, 166, 0),
            accentInk = AndroidColor.rgb(20, 20, 20),
        )
    }
}

internal data class TagChipPlacement(
    val label: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
)

internal fun formatExportKindLabel(kind: String): String = when (kind.lowercase(Locale.ROOT)) {
    "voice" -> "VOICE NOTE"
    "screenshot" -> "SCREENSHOT"
    "photo", "image" -> "PHOTO"
    "web", "link" -> "WEB"
    else -> "NOTE"
}

/** Kinds whose badge implies an attached picture; without a real image
 *  file the badge must not claim SCREENSHOT/PHOTO. */
private val IMAGE_LIKE_EXPORT_KINDS = setOf("screenshot", "photo", "image")

/**
 * True when [text] is only bracket tokens like `[BLANK_AUDIO]`, `[Music]`,
 * `[Silence]` (one or more, separated by whitespace) and nothing else —
 * the deterministic non-speech markers the ASR emits for pure ambience.
 * Mirrors `is_non_speech_transcript` in essencia-inference pipeline.rs.
 */
internal fun isBracketOnlyNonSpeech(text: String): Boolean {
    var sawBracket = false
    var i = 0
    while (i < text.length) {
        if (text[i] == '[') {
            val close = text.indexOf(']', i + 1)
            if (close < 0) return false
            sawBracket = true
            i = close + 1
        } else {
            if (!text[i].isWhitespace()) return false
            i += 1
        }
    }
    return sawBracket
}

private val EXPORT_DATE_TIME_FMT = DateTimeFormatter.ofPattern("d MMM yyyy · HH:mm", Locale.US)
private val EXPORT_DATE_FMT = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)

internal fun formatExportTimestamp(
    createdAt: String?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): Pair<String, String> {
    val raw = createdAt?.trim().orEmpty()
    if (raw.isEmpty()) return "" to ""
    // Offset timestamps are converted to the device's local zone so the
    // export shows what the user actually saw; naive timestamps stay as-is.
    val parsed = runCatching {
        OffsetDateTime.parse(raw).atZoneSameInstant(zoneId).toLocalDateTime()
    }.getOrNull() ?: runCatching { LocalDateTime.parse(raw.replace(' ', 'T')) }.getOrNull()
    return if (parsed != null) {
        EXPORT_DATE_TIME_FMT.format(parsed).uppercase(Locale.US) to
            EXPORT_DATE_FMT.format(parsed).uppercase(Locale.US)
    } else {
        raw.uppercase(Locale.US) to raw.take(10).uppercase(Locale.US)
    }
}

/**
 * Rust's pipeline stamps undated tasks with the literal label
 * "No due date" (`NO_DUE_LABEL` in essencia-inference/src/pipeline.rs);
 * normalise blank and that sentinel (case-insensitive) to "" so the
 * export draws NO due pill and omits the "(due: …)" suffix.
 */
internal fun normalizeExportDueLabel(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.equals("No due date", ignoreCase = true)) "" else trimmed
}

/**
 * compose_body (essencia-inference/src/pipeline.rs) stores the transcript
 * inside note.body: voice-only captures keep the transcript as the whole
 * body, typed captures append "\n\nTranscript: <voice>". Strip that
 * duplicate so the spoken text renders once, under TRANSCRIPT, while typed
 * text stays in the body.
 */
internal fun stripEmbeddedTranscript(body: String, transcript: String?): String {
    val cleanTranscript = transcript?.trim()?.takeIf { it.isNotBlank() }
    val trimmed = body.trim()
    return when {
        cleanTranscript == null -> trimmed
        trimmed == cleanTranscript -> ""
        trimmed.endsWith("Transcript: $cleanTranscript") ->
            trimmed.removeSuffix("Transcript: $cleanTranscript").trim()
        else -> trimmed
    }
}

internal fun buildShareExportModel(
    note: CaptureFfi,
    tasks: List<TaskFfi>,
    imageFile: File?,
): ShareExportModel {
    val (timestampLabel, dateOnlyLabel) = formatExportTimestamp(note.createdAt)
    val cleanTitle = note.title.trim().ifBlank { "(untitled)" }
    val cleanSummary = note.summary.trim().takeIf { it.isNotBlank() && it != cleanTitle }.orEmpty()
    val cleanTranscript = note.transcript?.trim()?.takeIf { it.isNotBlank() }
    val resolvedImageFile = imageFile?.takeIf { it.isFile }
    // Bracket-only transcripts ([BLANK_AUDIO], [Music]) carry no spoken
    // words: omit them whenever the capture has real content (an image
    // file or a summary); keep them on empty voice-only stubs so the
    // export is never blank.
    val exportTranscript = cleanTranscript?.takeUnless {
        isBracketOnlyNonSpeech(it) && (resolvedImageFile != null || cleanSummary.isNotEmpty())
    }
    // IMAGE_LIKE kinds without a real image file must not badge as
    // SCREENSHOT/PHOTO — the picture is gone, what remains is voice/note.
    val kindLabel = if (resolvedImageFile == null &&
        note.kind.lowercase(Locale.ROOT) in IMAGE_LIKE_EXPORT_KINDS
    ) {
        if (exportTranscript != null) "VOICE NOTE" else "NOTE"
    } else {
        formatExportKindLabel(note.kind)
    }
    val bodyParagraphs = stripEmbeddedTranscript(note.body, note.transcript)
        .split("\n\n")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val cleanTags = note.tags
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase(Locale.ROOT) }
    val exportTasks = tasks.map { task ->
        ExportTask(
            title = task.title.trim().ifBlank { "(untitled task)" },
            completed = task.status == "completed",
            dueLabel = normalizeExportDueLabel(task.dueLabel),
        )
    }
    val exportLinks = note.links.map { link ->
        ExportLink(
            title = link.title.trim(),
            url = link.url.trim(),
            domain = link.domain.trim(),
        )
    }
    return ShareExportModel(
        kindLabel = kindLabel,
        timestampLabel = timestampLabel,
        dateOnlyLabel = dateOnlyLabel,
        title = cleanTitle,
        summary = cleanSummary,
        bodyParagraphs = bodyParagraphs,
        transcript = exportTranscript,
        tags = cleanTags,
        tasks = exportTasks,
        links = exportLinks,
        imageFile = resolvedImageFile,
    )
}

internal fun layoutTagChips(
    labels: List<String>,
    maxWidth: Float,
    hPad: Float,
    gapX: Float,
    gapY: Float,
    chipHeight: Float,
    measureText: (String) -> Float,
): Pair<List<TagChipPlacement>, Float> {
    if (labels.isEmpty() || maxWidth <= 0f) return emptyList<TagChipPlacement>() to 0f
    val placements = mutableListOf<TagChipPlacement>()
    var x = 0f
    var y = 0f
    for (raw in labels) {
        val label = raw.trim().uppercase(Locale.US)
        if (label.isEmpty()) continue
        val chipW = (measureText(label) + hPad * 2f).coerceAtMost(maxWidth)
        if (x > 0f && x + chipW > maxWidth) {
            x = 0f
            y += chipHeight + gapY
        }
        placements += TagChipPlacement(
            label = label,
            x = x,
            y = y,
            width = chipW,
            height = chipHeight,
        )
        x += chipW + gapX
    }
    val totalHeight = if (placements.isEmpty()) 0f else y + chipHeight
    return placements to totalHeight
}

internal fun computeImageFrameSize(
    srcWidth: Int,
    srcHeight: Int,
    maxWidth: Float,
    maxHeight: Float,
): Pair<Float, Float> {
    if (srcWidth <= 0 || srcHeight <= 0 || maxWidth <= 0f || maxHeight <= 0f) {
        return 0f to 0f
    }
    val scale = minOf(maxWidth / srcWidth.toFloat(), maxHeight / srcHeight.toFloat())
    return (srcWidth * scale) to (srcHeight * scale)
}

internal fun computeCardHeight(
    contentHeight: Float,
    padY: Float,
    minCardHeight: Float,
): Float = maxOf(minCardHeight, contentHeight + padY * 2f)

internal fun shouldBreakBeforeSection(
    y: Float,
    pageBottom: Float,
    headerHeight: Float,
    firstItemHeight: Float,
): Boolean = y + headerHeight + firstItemHeight > pageBottom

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
                                .clip(RoundedCornerShape(EssenciaRadius.medium))
                                .border(
                                    1.dp,
                                    colors.dividerStrong,
                                    RoundedCornerShape(EssenciaRadius.medium),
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
                ShareFormat.MARKDOWN -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(EssenciaRadius.medium))
                            .background(colors.surfaceRaised)
                            .border(
                                1.dp,
                                colors.dividerSubtle,
                                RoundedCornerShape(EssenciaRadius.medium),
                            )
                            .padding(EssenciaSpacing.md)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = markdownPreview.ifBlank { "Preparing Markdown…" },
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
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
        ) {
            ShareFormat.entries.forEach { candidate ->
                val selected = candidate == format
                Surface(
                    onClick = { format = candidate },
                    shape = RoundedCornerShape(EssenciaRadius.medium),
                    color = colors.surfaceRaised,
                    border = if (selected) {
                        BorderStroke(1.5.dp, colors.textPrimary)
                    } else {
                        null
                    },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 84.dp)
                        .semantics { contentDescription = candidate.label },
                ) {
                    Column(
                        modifier = Modifier.padding(EssenciaSpacing.md),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            painter = painterResource(candidate.iconRes),
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(26.dp),
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Text(
                            candidate.label,
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                            maxLines = 1,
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
                        painter = painterResource(R.drawable.ic_share_upload),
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
        EssenciaButton(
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
            .clip(RoundedCornerShape(EssenciaRadius.medium))
            .background(colors.surfaceRaised)
            .border(1.dp, colors.dividerSubtle, RoundedCornerShape(EssenciaRadius.medium)),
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

internal fun fallbackMarkdown(note: CaptureFfi, tasks: List<TaskFfi>): String =
    buildString {
        append("# ${note.title.ifBlank { "(untitled)" }}\n\n")
        if (note.tags.isNotEmpty()) {
            val clean = note.tags
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase(Locale.ROOT) }
            if (clean.isNotEmpty()) {
                append("Tags: ${clean.joinToString(", ") { "#$it" }}\n\n")
            }
        }
        if (note.summary.isNotBlank()) append("${note.summary}\n\n")
        val body = stripEmbeddedTranscript(note.body, note.transcript)
        if (body.isNotBlank()) append("$body\n\n")
        note.transcript?.takeIf { it.isNotBlank() }?.let {
            append("## Transcript\n\n$it\n\n")
        }
        if (note.links.isNotEmpty()) {
            append("## Links\n\n")
            note.links.forEach { link ->
                val label = link.title.ifBlank { link.domain.ifBlank { link.url } }
                append("- [$label](${link.url})\n")
            }
            append("\n")
        }
        if (tasks.isNotEmpty()) {
            append("## Tasks\n\n")
            tasks.forEach { task ->
                val check = if (task.status == "completed") "x" else " "
                val due = normalizeExportDueLabel(task.dueLabel)
                    .takeIf { it.isNotBlank() }
                    ?.let { " (due: $it)" }
                    .orEmpty()
                append("- [$check] ${task.title}$due\n")
            }
        }
    }

private fun decodeScaled(file: File, maxDimension: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxDimension &&
        bounds.outHeight / (sample * 2) >= maxDimension
    ) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return runCatching { BitmapFactory.decodeFile(file.path, opts) }.getOrNull()
}

private fun renderPdfFirstPagePreview(
    context: Context,
    model: ShareExportModel,
    maxWidth: Int,
): Bitmap? {
    val dir = File(context.cacheDir, "share").apply { mkdirs() }
    val temp = File.createTempFile("preview-", ".pdf", dir)
    return try {
        renderPdf(temp, model)
        ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) return null
                renderer.openPage(0).use { page ->
                    val scale = maxWidth.toFloat() / page.width.toFloat()
                    val w = maxWidth.coerceAtLeast(1)
                    val h = (page.height * scale).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(AndroidColor.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            }
        }
    } catch (_: Exception) {
        null
    } finally {
        temp.delete()
    }
}

// ---------------------------------------------------------------------------
// Shared Canvas vector primitives (used by both Image Card and PDF)
// ---------------------------------------------------------------------------

private fun makeTextPaint(
    sizePx: Float,
    color: Int,
    bold: Boolean = false,
    mono: Boolean = false,
    letterSpacing: Float = 0f,
    strike: Boolean = false,
): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = sizePx
    this.color = color
    val family = if (mono) "monospace" else "sans-serif"
    typeface = Typeface.create(family, if (bold) Typeface.BOLD else Typeface.NORMAL)
    this.letterSpacing = letterSpacing
    isStrikeThruText = strike
}

private fun buildLayout(
    text: String,
    paint: TextPaint,
    widthPx: Int,
    lineSpacingMult: Float = 1.22f,
    maxLines: Int = Int.MAX_VALUE,
): StaticLayout = StaticLayout.Builder.obtain(
    SpannableStringBuilder(text),
    0,
    text.length,
    paint,
    widthPx.coerceAtLeast(1),
)
    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
    .setLineSpacing(0f, lineSpacingMult)
    .setEllipsize(if (maxLines < Int.MAX_VALUE) TextUtils.TruncateAt.END else null)
    .setMaxLines(maxLines)
    .build()

private fun drawRoundedImageFrame(
    canvas: Canvas,
    bitmap: Bitmap,
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    cornerRadius: Float,
    borderColor: Int,
    strokeWidth: Float,
) {
    val rect = RectF(x, y, x + width, y + height)
    val path = Path().apply {
        addRoundRect(rect, cornerRadius, cornerRadius, Path.Direction.CW)
    }
    canvas.save()
    canvas.clipPath(path)
    canvas.drawBitmap(
        bitmap,
        Rect(0, 0, bitmap.width, bitmap.height),
        rect,
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
    )
    canvas.restore()
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = borderColor
        this.strokeWidth = strokeWidth
    }
    canvas.drawRoundRect(rect, cornerRadius, cornerRadius, stroke)
}

private fun drawSummaryCallout(
    canvas: Canvas,
    layout: StaticLayout,
    x: Float,
    y: Float,
    width: Float,
    padX: Float,
    padY: Float,
    barWidth: Float,
    cornerRadius: Float,
    palette: ExportPalette,
): Float {
    val height = layout.height + padY * 2f
    val rect = RectF(x, y, x + width, y + height)
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.surfaceRaised
        style = Paint.Style.FILL
    }
    canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fill)

    // Clip the left yellow accent bar to the rounded container edge.
    val clip = Path().apply {
        addRoundRect(rect, cornerRadius, cornerRadius, Path.Direction.CW)
    }
    canvas.save()
    canvas.clipPath(clip)
    val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.accentYellow
        style = Paint.Style.FILL
    }
    canvas.drawRect(x, y, x + barWidth, y + height, barPaint)
    canvas.restore()

    canvas.save()
    canvas.translate(x + barWidth + padX, y + padY)
    layout.draw(canvas)
    canvas.restore()
    return height
}

private fun drawTagPillRows(
    canvas: Canvas,
    placements: List<TagChipPlacement>,
    originX: Float,
    originY: Float,
    textPaint: TextPaint,
    palette: ExportPalette,
    strokeWidth: Float,
) {
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.surfaceRaised
        style = Paint.Style.FILL
    }
    val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.dividerStrong
        style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth
    }
    val fm = textPaint.fontMetrics
    val baselineOffset = -(fm.ascent + fm.descent) / 2f
    for (chip in placements) {
        val rect = RectF(
            originX + chip.x,
            originY + chip.y,
            originX + chip.x + chip.width,
            originY + chip.y + chip.height,
        )
        val radius = chip.height / 2f
        canvas.drawRoundRect(rect, radius, radius, fill)
        canvas.drawRoundRect(rect, radius, radius, border)
        val textW = textPaint.measureText(chip.label)
        val tx = rect.centerX() - textW / 2f
        val ty = rect.centerY() + baselineOffset
        canvas.drawText(chip.label, tx, ty, textPaint)
    }
}

private fun measureTaskRowHeight(
    task: ExportTask,
    width: Float,
    scale: Float,
    titleSize: Float,
    dueSize: Float,
    checkboxSize: Float,
    gap: Float,
    palette: ExportPalette,
): Pair<Float, StaticLayout> {
    val dueText = task.dueLabel.uppercase(Locale.US)
    val duePaint = makeTextPaint(dueSize, palette.textSecondary, mono = true, letterSpacing = 0.04f)
    val duePillW = if (dueText.isNotEmpty()) {
        duePaint.measureText(dueText) + 16f * scale + gap
    } else {
        0f
    }
    val titleW = (width - checkboxSize - gap - duePillW).coerceAtLeast(40f * scale)
    val titlePaint = makeTextPaint(
        titleSize,
        if (task.completed) palette.textMuted else palette.textPrimary,
        strike = task.completed,
    )
    val layout = buildLayout(task.title, titlePaint, titleW.toInt(), lineSpacingMult = 1.15f)
    val rowH = maxOf(layout.height.toFloat(), checkboxSize + 4f * scale) + 10f * scale
    return rowH to layout
}

private fun drawVectorTaskRow(
    canvas: Canvas,
    task: ExportTask,
    layout: StaticLayout,
    x: Float,
    y: Float,
    width: Float,
    rowHeight: Float,
    scale: Float,
    dueSize: Float,
    checkboxSize: Float,
    gap: Float,
    palette: ExportPalette,
) {
    val boxTop = y + (rowHeight - checkboxSize) / 2f
    val boxRect = RectF(x, boxTop, x + checkboxSize, boxTop + checkboxSize)
    val boxRadius = 5f * scale
    if (task.completed) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.accentYellow
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(boxRect, boxRadius, boxRadius, fill)
        val check = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.accentInk
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * scale
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val path = Path().apply {
            moveTo(boxRect.left + checkboxSize * 0.24f, boxRect.top + checkboxSize * 0.52f)
            lineTo(boxRect.left + checkboxSize * 0.44f, boxRect.top + checkboxSize * 0.72f)
            lineTo(boxRect.left + checkboxSize * 0.77f, boxRect.top + checkboxSize * 0.30f)
        }
        canvas.drawPath(path, check)
    } else {
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.dividerStrong
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * scale
        }
        canvas.drawRoundRect(boxRect, boxRadius, boxRadius, stroke)
    }

    val textTop = y + (rowHeight - layout.height) / 2f
    canvas.save()
    canvas.translate(x + checkboxSize + gap, textTop)
    layout.draw(canvas)
    canvas.restore()

    val dueText = task.dueLabel.uppercase(Locale.US)
    if (dueText.isNotEmpty()) {
        val duePaint = makeTextPaint(dueSize, palette.textSecondary, mono = true, letterSpacing = 0.04f)
        val pillH = dueSize + 10f * scale
        val pillW = duePaint.measureText(dueText) + 16f * scale
        val pillTop = y + (rowHeight - pillH) / 2f
        val pillRect = RectF(x + width - pillW, pillTop, x + width, pillTop + pillH)
        val pillFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.surfaceRaised
            style = Paint.Style.FILL
        }
        val pillBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.dividerStrong
            style = Paint.Style.STROKE
            strokeWidth = 1f * scale
        }
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillFill)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorder)
        val fm = duePaint.fontMetrics
        val baseline = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(dueText, pillRect.left + 8f * scale, baseline, duePaint)
    }
}

// ---------------------------------------------------------------------------
// Framed Essencia Image Card (1080px export / 540px preview)
// ---------------------------------------------------------------------------

internal fun renderCardBitmap(
    model: ShareExportModel,
    palette: ExportPalette,
    targetWidth: Int = 1080,
): Bitmap {
    val s = targetWidth / 1080f
    val outerMargin = 48f * s
    val cardPadX = 56f * s
    val cardPadY = 52f * s
    val cardRadius = 28f * s
    val cardWidth = targetWidth - outerMargin * 2f
    val contentWidth = cardWidth - cardPadX * 2f

    val badgePaint = makeTextPaint(18f * s, palette.textSecondary, mono = true, bold = true, letterSpacing = 0.12f)
    val metaPaint = makeTextPaint(18f * s, palette.textMuted, mono = true, letterSpacing = 0.04f)
    val sectionPaint = makeTextPaint(17f * s, palette.textSecondary, mono = true, bold = true, letterSpacing = 0.12f)
    val titlePaint = makeTextPaint(44f * s, palette.textPrimary, bold = true, letterSpacing = -0.02f)
    val summaryPaint = makeTextPaint(25f * s, palette.textPrimary)
    val bodyPaint = makeTextPaint(24f * s, palette.textPrimary)
    val tagPaint = makeTextPaint(16f * s, palette.textSecondary, mono = true, letterSpacing = 0.08f)
    val linkTitlePaint = makeTextPaint(22f * s, palette.textPrimary, bold = true)
    val linkUrlPaint = makeTextPaint(18f * s, palette.textMuted, mono = true)
    val footerPaint = makeTextPaint(18f * s, palette.textMuted, mono = true, bold = true, letterSpacing = 0.22f)

    val titleLayout = buildLayout(model.title, titlePaint, contentWidth.toInt(), lineSpacingMult = 1.08f)
    val summaryLayout = model.summary.takeIf { it.isNotBlank() }?.let {
        val innerW = (contentWidth - 4f * s - 40f * s).toInt()
        buildLayout(it, summaryPaint, innerW, lineSpacingMult = 1.24f)
    }
    val bodyLayouts = model.bodyParagraphs.map {
        buildLayout(it, bodyPaint, contentWidth.toInt(), lineSpacingMult = 1.28f)
    }
    val transcriptLayout = model.transcript?.let {
        buildLayout(it, bodyPaint, contentWidth.toInt(), lineSpacingMult = 1.28f)
    }
    val (tagPlacements, tagsHeight) = layoutTagChips(
        labels = model.tags,
        maxWidth = contentWidth,
        hPad = 18f * s,
        gapX = 12f * s,
        gapY = 12f * s,
        chipHeight = 38f * s,
        measureText = { tagPaint.measureText(it) },
    )
    val taskMeasured = model.tasks.map { task ->
        measureTaskRowHeight(
            task = task,
            width = contentWidth,
            scale = s,
            titleSize = 23f * s,
            dueSize = 15f * s,
            checkboxSize = 26f * s,
            gap = 16f * s,
            palette = palette,
        )
    }
    val linkLayouts = model.links.map { link ->
        val heading = link.title.ifBlank { link.domain.ifBlank { link.url } }
        val sub = link.domain.ifBlank { link.url }
        Triple(
            buildLayout(heading, linkTitlePaint, (contentWidth - 40f * s).toInt(), maxLines = 1),
            buildLayout(sub, linkUrlPaint, (contentWidth - 40f * s).toInt(), maxLines = 1),
            link,
        )
    }

    val decodedPhoto = model.imageFile?.let { decodeScaled(it, (1280 * s).toInt().coerceAtLeast(540)) }
    val (imgW, imgH) = if (decodedPhoto != null) {
        computeImageFrameSize(decodedPhoto.width, decodedPhoto.height, contentWidth, 560f * s)
    } else {
        0f to 0f
    }

    try {
        val headerH = 38f * s
        val footerH = 60f * s
        var contentH = headerH + 28f * s + titleLayout.height
        if (imgH > 0f) contentH += 28f * s + imgH
        if (summaryLayout != null) contentH += 28f * s + summaryLayout.height + 40f * s
        if (bodyLayouts.isNotEmpty()) {
            contentH += 24f * s
            bodyLayouts.forEachIndexed { idx, l ->
                contentH += l.height
                if (idx < bodyLayouts.lastIndex) contentH += 18f * s
            }
        }
        if (transcriptLayout != null) {
            contentH += 30f * s + 28f * s + transcriptLayout.height
        }
        if (tagsHeight > 0f) contentH += 28f * s + tagsHeight
        if (taskMeasured.isNotEmpty()) {
            contentH += 32f * s + 28f * s
            taskMeasured.forEach { (h, _) -> contentH += h + 6f * s }
        }
        if (linkLayouts.isNotEmpty()) {
            contentH += 32f * s + 28f * s
            linkLayouts.forEach { (h, sub, _) -> contentH += h.height + sub.height + 34f * s }
        }
        contentH += 36f * s + footerH

        val cardHeight = computeCardHeight(contentH, cardPadY, 680f * s)
        val totalHeight = (cardHeight + outerMargin * 2f).toInt().coerceAtLeast(1)

        val out = Bitmap.createBitmap(targetWidth, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(palette.matte)

        val cardRect = RectF(
            outerMargin,
            outerMargin,
            outerMargin + cardWidth,
            outerMargin + cardHeight,
        )
        val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.card
            style = Paint.Style.FILL
        }
        val cardBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.dividerStrong
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * s
        }
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardFill)
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardBorder)

        val x = outerMargin + cardPadX
        var y = outerMargin + cardPadY

        // Header bar: yellow dot + kind badge on left, timestamp on right.
        val dotRadius = 5.5f * s
        val headerMidY = y + headerH / 2f
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.accentYellow }
        canvas.drawCircle(x + dotRadius, headerMidY, dotRadius, dotPaint)
        val badgeFm = badgePaint.fontMetrics
        val badgeBaseline = headerMidY - (badgeFm.ascent + badgeFm.descent) / 2f
        canvas.drawText(model.kindLabel, x + dotRadius * 2f + 12f * s, badgeBaseline, badgePaint)
        if (model.timestampLabel.isNotBlank()) {
            val tsW = metaPaint.measureText(model.timestampLabel)
            canvas.drawText(model.timestampLabel, x + contentWidth - tsW, badgeBaseline, metaPaint)
        }
        y += headerH + 28f * s

        // Title.
        canvas.save()
        canvas.translate(x, y)
        titleLayout.draw(canvas)
        canvas.restore()
        y += titleLayout.height

        // Embedded photo.
        if (decodedPhoto != null && imgH > 0f) {
            y += 28f * s
            val imgX = x + (contentWidth - imgW) / 2f
            drawRoundedImageFrame(
                canvas = canvas,
                bitmap = decodedPhoto,
                x = imgX,
                y = y,
                width = imgW,
                height = imgH,
                cornerRadius = 18f * s,
                borderColor = palette.dividerStrong,
                strokeWidth = 1.25f * s,
            )
            y += imgH
        }

        // Summary callout.
        if (summaryLayout != null) {
            y += 28f * s
            y += drawSummaryCallout(
                canvas = canvas,
                layout = summaryLayout,
                x = x,
                y = y,
                width = contentWidth,
                padX = 20f * s,
                padY = 20f * s,
                barWidth = 5f * s,
                cornerRadius = 16f * s,
                palette = palette,
            )
        }

        // Body paragraphs.
        if (bodyLayouts.isNotEmpty()) {
            y += 24f * s
            bodyLayouts.forEachIndexed { idx, layout ->
                canvas.save()
                canvas.translate(x, y)
                layout.draw(canvas)
                canvas.restore()
                y += layout.height
                if (idx < bodyLayouts.lastIndex) y += 18f * s
            }
        }

        // Transcript.
        if (transcriptLayout != null) {
            y += 30f * s
            canvas.drawText("TRANSCRIPT", x, y - sectionPaint.fontMetrics.ascent, sectionPaint)
            y += 28f * s
            canvas.save()
            canvas.translate(x, y)
            transcriptLayout.draw(canvas)
            canvas.restore()
            y += transcriptLayout.height
        }

        // Wrapped tag pills.
        if (tagsHeight > 0f) {
            y += 28f * s
            drawTagPillRows(
                canvas = canvas,
                placements = tagPlacements,
                originX = x,
                originY = y,
                textPaint = tagPaint,
                palette = palette,
                strokeWidth = 1f * s,
            )
            y += tagsHeight
        }

        // Vector task rows.
        if (taskMeasured.isNotEmpty()) {
            y += 32f * s
            canvas.drawText("TASKS", x, y - sectionPaint.fontMetrics.ascent, sectionPaint)
            y += 28f * s
            model.tasks.zip(taskMeasured).forEach { (task, measured) ->
                val (rowH, rowLayout) = measured
                drawVectorTaskRow(
                    canvas = canvas,
                    task = task,
                    layout = rowLayout,
                    x = x,
                    y = y,
                    width = contentWidth,
                    rowHeight = rowH,
                    scale = s,
                    dueSize = 15f * s,
                    checkboxSize = 26f * s,
                    gap = 16f * s,
                    palette = palette,
                )
                y += rowH + 6f * s
            }
        }

        // Bordered link rows.
        if (linkLayouts.isNotEmpty()) {
            y += 32f * s
            canvas.drawText("LINKS", x, y - sectionPaint.fontMetrics.ascent, sectionPaint)
            y += 28f * s
            val linkBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.divider
                style = Paint.Style.STROKE
                strokeWidth = 1.25f * s
            }
            val linkFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.surfaceRaised
                style = Paint.Style.FILL
            }
            linkLayouts.forEach { (heading, sub, _) ->
                val boxH = heading.height + sub.height + 24f * s
                val rect = RectF(x, y, x + contentWidth, y + boxH)
                canvas.drawRoundRect(rect, 14f * s, 14f * s, linkFill)
                canvas.drawRoundRect(rect, 14f * s, 14f * s, linkBorder)
                canvas.save()
                canvas.translate(x + 20f * s, y + 12f * s)
                heading.draw(canvas)
                canvas.translate(0f, heading.height.toFloat())
                sub.draw(canvas)
                canvas.restore()
                y += boxH + 10f * s
            }
        }

        // Footer colophon pinned to card bottom so short notes stay balanced.
        val footerTop = outerMargin + cardHeight - cardPadY - footerH + 16f * s
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.divider
            strokeWidth = 1.25f * s
        }
        canvas.drawLine(x, footerTop, x + contentWidth, footerTop, rulePaint)
        val fm = footerPaint.fontMetrics
        val footerBaseline = footerTop + 32f * s - (fm.ascent + fm.descent) / 2f
        canvas.drawText("ESSENCIA", x, footerBaseline, footerPaint)
        return out
    } finally {
        if (decodedPhoto != null && !decodedPhoto.isRecycled) {
            decodedPhoto.recycle()
        }
    }
}

// ---------------------------------------------------------------------------
// Print-clean light editorial PDF (612 × 792 pt, two-pass page footers)
// ---------------------------------------------------------------------------

private sealed class PdfCmd {
    data class HeaderBar(val kind: String, val timestamp: String) : PdfCmd()
    data class DrawLayout(val layout: StaticLayout, val y: Float) : PdfCmd()
    data class DrawLineText(val text: String, val paint: TextPaint, val y: Float, val lineHeight: Float) : PdfCmd()
    data class DrawImage(val width: Float, val height: Float, val y: Float) : PdfCmd()
    data class DrawSummary(val layout: StaticLayout, val y: Float) : PdfCmd()
    data class DrawSectionHeader(val text: String, val y: Float) : PdfCmd()
    data class DrawTags(val placements: List<TagChipPlacement>, val y: Float) : PdfCmd()
    data class DrawTask(val task: ExportTask, val layout: StaticLayout, val rowHeight: Float, val y: Float) : PdfCmd()
    data class DrawLink(val heading: StaticLayout, val sub: StaticLayout, val boxHeight: Float, val y: Float) : PdfCmd()
}

internal fun renderPdf(file: File, model: ShareExportModel) {
    val palette = ExportPalette.editorialPaper()
    val pageWidth = 612
    val pageHeight = 792
    val margin = 44f
    val footerReserve = 34f
    val contentWidth = pageWidth - margin * 2f
    val pageBottom = pageHeight - margin - footerReserve
    val pt = 0.62f

    val badgePaint = makeTextPaint(8.5f, palette.textSecondary, mono = true, bold = true, letterSpacing = 0.12f)
    val metaPaint = makeTextPaint(8.5f, palette.textMuted, mono = true, letterSpacing = 0.04f)
    val sectionPaint = makeTextPaint(8.5f, palette.textSecondary, mono = true, bold = true, letterSpacing = 0.12f)
    val titlePaint = makeTextPaint(20f, palette.textPrimary, bold = true, letterSpacing = -0.02f)
    val summaryPaint = makeTextPaint(10.5f, palette.textPrimary)
    val bodyPaint = makeTextPaint(10.2f, palette.textPrimary)
    val tagPaint = makeTextPaint(7.8f, palette.textSecondary, mono = true, letterSpacing = 0.06f)
    val linkTitlePaint = makeTextPaint(9.8f, palette.textPrimary, bold = true)
    val linkUrlPaint = makeTextPaint(8.2f, palette.textMuted, mono = true)
    val footerPaint = makeTextPaint(7.8f, palette.textMuted, mono = true, letterSpacing = 0.12f)

    val pages = mutableListOf<MutableList<PdfCmd>>()
    var current = mutableListOf<PdfCmd>()
    pages += current
    var y = margin

    fun newPage() {
        current = mutableListOf()
        pages += current
        y = margin
    }

    val decodedPhoto = model.imageFile?.let { decodeScaled(it, 1400) }
    try {
        // Header bar on page 1.
        current += PdfCmd.HeaderBar(model.kindLabel, model.timestampLabel)
        y += 22f

        // Title.
        val titleLayout = buildLayout(model.title, titlePaint, contentWidth.toInt(), lineSpacingMult = 1.1f)
        current += PdfCmd.DrawLayout(titleLayout, y)
        y += titleLayout.height + 14f

        // Embedded image capped at ~42% of page height.
        if (decodedPhoto != null) {
            val (iw, ih) = computeImageFrameSize(
                decodedPhoto.width,
                decodedPhoto.height,
                contentWidth,
                pageHeight * 0.42f,
            )
            if (ih > 0f) {
                if (y + ih > pageBottom) newPage()
                current += PdfCmd.DrawImage(iw, ih, y)
                y += ih + 16f
            }
        }

        // Summary callout (orphan-protected with its header).
        if (model.summary.isNotBlank()) {
            val summaryInnerW = (contentWidth - 3f - 20f).toInt()
            val summaryLayout = buildLayout(model.summary, summaryPaint, summaryInnerW, lineSpacingMult = 1.24f)
            val boxH = summaryLayout.height + 18f
            if (shouldBreakBeforeSection(y, pageBottom, 16f, boxH)) newPage()
            current += PdfCmd.DrawSectionHeader("SUMMARY", y)
            y += 14f
            current += PdfCmd.DrawSummary(summaryLayout, y)
            y += boxH + 14f
        }

        // Body paragraphs paginated line-by-line so long text splits cleanly.
        for (para in model.bodyParagraphs) {
            val layout = buildLayout(para, bodyPaint, contentWidth.toInt(), lineSpacingMult = 1.28f)
            for (line in 0 until layout.lineCount) {
                val top = layout.getLineTop(line)
                val bottom = layout.getLineBottom(line)
                val lh = (bottom - top).toFloat()
                if (y + lh > pageBottom) newPage()
                val text = para.substring(layout.getLineStart(line), layout.getLineEnd(line)).trimEnd('\n')
                current += PdfCmd.DrawLineText(text, bodyPaint, y, lh)
                y += lh
            }
            y += 9f
        }

        // Transcript with orphan-header protection.
        model.transcript?.let { transcript ->
            val layout = buildLayout(transcript, bodyPaint, contentWidth.toInt(), lineSpacingMult = 1.28f)
            val firstLineH = if (layout.lineCount > 0) {
                (layout.getLineBottom(0) - layout.getLineTop(0)).toFloat()
            } else {
                14f
            }
            if (shouldBreakBeforeSection(y, pageBottom, 20f, firstLineH)) newPage()
            y += 4f
            current += PdfCmd.DrawSectionHeader("TRANSCRIPT", y)
            y += 16f
            for (line in 0 until layout.lineCount) {
                val top = layout.getLineTop(line)
                val bottom = layout.getLineBottom(line)
                val lh = (bottom - top).toFloat()
                if (y + lh > pageBottom) newPage()
                val text = transcript.substring(layout.getLineStart(line), layout.getLineEnd(line)).trimEnd('\n')
                current += PdfCmd.DrawLineText(text, bodyPaint, y, lh)
                y += lh
            }
            y += 12f
        }

        // Wrapped tag pills.
        if (model.tags.isNotEmpty()) {
            val (placements, tagsH) = layoutTagChips(
                labels = model.tags,
                maxWidth = contentWidth,
                hPad = 8f,
                gapX = 6f,
                gapY = 6f,
                chipHeight = 18f,
                measureText = { tagPaint.measureText(it) },
            )
            if (tagsH > 0f) {
                if (y + tagsH > pageBottom) newPage()
                current += PdfCmd.DrawTags(placements, y)
                y += tagsH + 14f
            }
        }

        // Tasks with orphan-header protection.
        if (model.tasks.isNotEmpty()) {
            val measured = model.tasks.map { task ->
                task to measureTaskRowHeight(
                    task = task,
                    width = contentWidth,
                    scale = pt,
                    titleSize = 9.8f,
                    dueSize = 7.4f,
                    checkboxSize = 11.5f,
                    gap = 8f,
                    palette = palette,
                )
            }
            if (shouldBreakBeforeSection(y, pageBottom, 20f, measured.first().second.first)) {
                newPage()
            }
            y += 4f
            current += PdfCmd.DrawSectionHeader("TASKS", y)
            y += 16f
            for ((task, m) in measured) {
                val (rowH, layout) = m
                if (y + rowH > pageBottom) newPage()
                current += PdfCmd.DrawTask(task, layout, rowH, y)
                y += rowH + 3f
            }
            y += 10f
        }

        // Links with orphan-header protection.
        if (model.links.isNotEmpty()) {
            val linkItems = model.links.map { link ->
                val heading = link.title.ifBlank { link.domain.ifBlank { link.url } }
                val sub = link.domain.ifBlank { link.url }
                val hl = buildLayout(heading, linkTitlePaint, (contentWidth - 18f).toInt(), maxLines = 1)
                val sl = buildLayout(sub, linkUrlPaint, (contentWidth - 18f).toInt(), maxLines = 1)
                Triple(hl, sl, hl.height + sl.height + 12f)
            }
            if (shouldBreakBeforeSection(y, pageBottom, 20f, linkItems.first().third)) {
                newPage()
            }
            y += 4f
            current += PdfCmd.DrawSectionHeader("LINKS", y)
            y += 16f
            for ((hl, sl, boxH) in linkItems) {
                if (y + boxH > pageBottom) newPage()
                current += PdfCmd.DrawLink(hl, sl, boxH, y)
                y += boxH + 6f
            }
        }

        // Pass 2: render pages with accurate "Page X / Y · <date>" footers.
        val totalPages = pages.size
        val document = PdfDocument()
        try {
            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.divider
                strokeWidth = 0.75f
            }
            val linkFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.surfaceRaised
                style = Paint.Style.FILL
            }
            val linkBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.divider
                style = Paint.Style.STROKE
                strokeWidth = 0.75f
            }
            pages.forEachIndexed { idx, cmds ->
                val info = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, idx + 1).create()
                val page = document.startPage(info)
                val canvas = page.canvas
                canvas.drawColor(palette.card)

                for (cmd in cmds) {
                    when (cmd) {
                        is PdfCmd.HeaderBar -> {
                            val dotR = 2.8f
                            val midY = margin + 7f
                            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.accentYellow }
                            canvas.drawCircle(margin + dotR, midY, dotR, dot)
                            val fm = badgePaint.fontMetrics
                            val baseline = midY - (fm.ascent + fm.descent) / 2f
                            canvas.drawText(cmd.kind, margin + dotR * 2f + 6f, baseline, badgePaint)
                            if (cmd.timestamp.isNotBlank()) {
                                val tw = metaPaint.measureText(cmd.timestamp)
                                canvas.drawText(cmd.timestamp, pageWidth - margin - tw, baseline, metaPaint)
                            }
                        }
                        is PdfCmd.DrawLayout -> {
                            canvas.save()
                            canvas.translate(margin, cmd.y)
                            cmd.layout.draw(canvas)
                            canvas.restore()
                        }
                        is PdfCmd.DrawLineText -> {
                            val baseline = cmd.y - cmd.paint.fontMetrics.ascent
                            canvas.drawText(cmd.text, margin, baseline, cmd.paint)
                        }
                        is PdfCmd.DrawImage -> if (decodedPhoto != null) {
                            val imgX = margin + (contentWidth - cmd.width) / 2f
                            drawRoundedImageFrame(
                                canvas = canvas,
                                bitmap = decodedPhoto,
                                x = imgX,
                                y = cmd.y,
                                width = cmd.width,
                                height = cmd.height,
                                cornerRadius = 8f,
                                borderColor = palette.dividerStrong,
                                strokeWidth = 0.75f,
                            )
                        }
                        is PdfCmd.DrawSummary -> {
                            drawSummaryCallout(
                                canvas = canvas,
                                layout = cmd.layout,
                                x = margin,
                                y = cmd.y,
                                width = contentWidth,
                                padX = 10f,
                                padY = 9f,
                                barWidth = 3f,
                                cornerRadius = 6f,
                                palette = palette,
                            )
                        }
                        is PdfCmd.DrawSectionHeader -> {
                            canvas.drawText(cmd.text, margin, cmd.y - sectionPaint.fontMetrics.ascent, sectionPaint)
                        }
                        is PdfCmd.DrawTags -> {
                            drawTagPillRows(
                                canvas = canvas,
                                placements = cmd.placements,
                                originX = margin,
                                originY = cmd.y,
                                textPaint = tagPaint,
                                palette = palette,
                                strokeWidth = 0.6f,
                            )
                        }
                        is PdfCmd.DrawTask -> {
                            drawVectorTaskRow(
                                canvas = canvas,
                                task = cmd.task,
                                layout = cmd.layout,
                                x = margin,
                                y = cmd.y,
                                width = contentWidth,
                                rowHeight = cmd.rowHeight,
                                scale = pt,
                                dueSize = 7.4f,
                                checkboxSize = 11.5f,
                                gap = 8f,
                                palette = palette,
                            )
                        }
                        is PdfCmd.DrawLink -> {
                            val rect = RectF(margin, cmd.y, margin + contentWidth, cmd.y + cmd.boxHeight)
                            canvas.drawRoundRect(rect, 6f, 6f, linkFill)
                            canvas.drawRoundRect(rect, 6f, 6f, linkBorder)
                            canvas.save()
                            canvas.translate(margin + 9f, cmd.y + 6f)
                            cmd.heading.draw(canvas)
                            canvas.translate(0f, cmd.heading.height.toFloat())
                            cmd.sub.draw(canvas)
                            canvas.restore()
                        }
                    }
                }

                // Editorial page footer.
                val footerY = pageHeight - margin - 14f
                canvas.drawLine(margin, footerY, pageWidth - margin, footerY, rulePaint)
                val baseline = footerY + 13f
                canvas.drawText("ESSENCIA", margin, baseline, footerPaint)
                val rightLabel = buildString {
                    append("PAGE ${idx + 1} / $totalPages")
                    if (model.dateOnlyLabel.isNotBlank()) {
                        append(" · ${model.dateOnlyLabel}")
                    }
                }
                val rw = footerPaint.measureText(rightLabel)
                canvas.drawText(rightLabel, pageWidth - margin - rw, baseline, footerPaint)
                document.finishPage(page)
            }
            FileOutputStream(file).use { out -> document.writeTo(out) }
        } finally {
            document.close()
        }
    } finally {
        if (decodedPhoto != null && !decodedPhoto.isRecycled) {
            decodedPhoto.recycle()
        }
    }
}
