package dev.essencia.mobile.library

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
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

/**
 * Capture share sheet (maintainer reference: the Essential Space
 * share UI, 2026-12-14). Format tiles (Image / PDF / Markdown),
 * a full-width Share action, and Save below — in Essencia tokens,
 * without the reference's branding. Image shares the original
 * photo when the capture has one, otherwise a rendered text card;
 * PDF paginates the same text blocks natively; Markdown is the
 * core's own `render_capture_markdown` (desktop backup parity).
 * Files stage under cache/share/ and leave via FileProvider.
 */
private enum class ShareFormat(
    val label: String,
    val iconRes: Int,
    val extension: String,
    val mimeType: String,
) {
    IMAGE("Image", dev.essencia.mobile.R.drawable.ic_share_image, "png", "image/png"),
    PDF("PDF", dev.essencia.mobile.R.drawable.ic_share_pdf, "pdf", "application/pdf"),
    MARKDOWN(
        "Markdown",
        dev.essencia.mobile.R.drawable.ic_share_markdown,
        "md",
        // text/plain maximizes chooser reach for a .md payload.
        "text/plain",
    ),
}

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
    var format by remember(note.id) { mutableStateOf(ShareFormat.IMAGE) }
    var busy by remember(note.id) { mutableStateOf(false) }
    var pendingSaveFormat by remember(note.id) {
        mutableStateOf(ShareFormat.MARKDOWN)
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val file = buildShareFile(
                            context,
                            pendingSaveFormat,
                            note,
                            tasks,
                            imageFile,
                            markdown,
                            colors,
                            context.resources.displayMetrics.scaledDensity,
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
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    buildShareFile(
                        context,
                        format,
                        note,
                        tasks,
                        imageFile,
                        markdown,
                        colors,
                        context.resources.displayMetrics.scaledDensity,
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
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = format.mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, note.title)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(
                    Intent.createChooser(intent, "Share capture"),
                )
                onDismiss()
            }
        }
    }

    EssenciaModalSheet(onDismiss = onDismiss) {
        // Preview: the photo itself for Image+photo, else the
        // document glyph of the reference sheet.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp),
            contentAlignment = Alignment.Center,
        ) {
            val photoFile = imageFile?.takeIf { it.isFile }
            val preview = if (format == ShareFormat.IMAGE && photoFile != null) {
                produceState<Bitmap?>(null, photoFile.path) {
                    value = withContext(Dispatchers.IO) {
                        decodeScaled(photoFile, 640)
                    }
                }.value
            } else {
                null
            }
            if (preview != null) {
                Image(
                    bitmap = preview.asImageBitmap(),
                    contentDescription = "Capture image preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .height(190.dp)
                        .width(240.dp)
                        .clip(RoundedCornerShape(EssenciaRadius.medium))
                        .background(colors.surfaceRaised),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(width = 112.dp, height = 150.dp)
                        .border(
                            2.dp,
                            colors.textSecondary,
                            RoundedCornerShape(EssenciaRadius.medium),
                        )
                        .padding(EssenciaSpacing.lg),
                ) {
                    Column(
                        verticalArrangement =
                            androidx.compose.foundation.layout.Arrangement.spacedBy(
                                EssenciaSpacing.sm,
                            ),
                    ) {
                        ShareDocBar(Modifier.fillMaxWidth(0.55f))
                        ShareDocBar(Modifier.fillMaxWidth())
                        ShareDocBar(Modifier.fillMaxWidth())
                        Row(
                            horizontalArrangement =
                                androidx.compose.foundation.layout.Arrangement.spacedBy(
                                    EssenciaSpacing.xs,
                                ),
                        ) {
                            ShareDocBar(Modifier.weight(1f))
                            ShareDocBar(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement =
                androidx.compose.foundation.layout.Arrangement.spacedBy(
                    EssenciaSpacing.sm,
                ),
        ) {
            ShareFormat.entries.forEach { candidate ->
                val selected = candidate == format
                Surface(
                    onClick = { format = candidate },
                    shape = RoundedCornerShape(EssenciaRadius.medium),
                    color = colors.surfaceRaised,
                    border = if (selected) {
                        androidx.compose.foundation.BorderStroke(
                            1.5.dp,
                            colors.textPrimary,
                        )
                    } else {
                        null
                    },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 88.dp)
                        .semantics {
                            contentDescription = candidate.label
                        },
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
        // Full-width Share action (reference sheet's light stadium
        // button, in highlight tokens): upload glyph + label.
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
                        painter = painterResource(
                            dev.essencia.mobile.R.drawable.ic_share_upload,
                        ),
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
                saveLauncher.launch(shareFileName(note, format.extension))
            },
        )
    }
}

@Composable
private fun ShareDocBar(modifier: Modifier = Modifier) {
    val colors = EssenciaTheme.colors
    Box(
        modifier = modifier
            .height(10.dp)
            .clip(CircleShape)
            .background(colors.textSecondary),
    )
}

// ---------------------------------------------------------------------------
// File building (IO): one block model rendered to PNG / PDF / Markdown.
// ---------------------------------------------------------------------------

private fun shareFileName(note: CaptureFfi, extension: String): String {
    val slug = note.title.lowercase()
        .map { if (it.isLetterOrDigit()) it else '-' }
        .joinToString("")
        .replace(Regex("-+"), "-")
        .trim('-')
        .take(48)
        .trim('-')
    val base = slug.ifBlank { "capture-${note.id.take(8)}" }
    return "$base.$extension"
}

private fun buildShareFile(
    context: android.content.Context,
    format: ShareFormat,
    note: CaptureFfi,
    tasks: List<TaskFfi>,
    imageFile: File?,
    markdown: () -> String?,
    palette: EssenciaColorPalette,
    scaledDensity: Float,
): File {
    val dir = File(context.cacheDir, "share").apply { mkdirs() }
    val file = File(dir, shareFileName(note, format.extension))
    when (format) {
        ShareFormat.MARKDOWN -> {
            val text = markdown() ?: fallbackMarkdown(note, tasks)
            file.writeText(text, Charsets.UTF_8)
        }
        ShareFormat.IMAGE -> {
            val decoded = imageFile?.takeIf { it.isFile }?.let { decodeScaled(it, 2048) }
            val bitmap = decoded ?: renderTextBitmap(
                shareBlocks(note, tasks, palette),
                palette,
                scaledDensity,
            )
            file.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (decoded == null) bitmap.recycle()
        }
        ShareFormat.PDF -> renderPdf(
            file,
            shareBlocks(note, tasks, palette),
            palette,
        )
    }
    return file
}

private fun fallbackMarkdown(note: CaptureFfi, tasks: List<TaskFfi>): String =
    buildString {
        append("# ${note.title}\n\n")
        if (note.summary.isNotBlank()) append("${note.summary}\n\n")
        if (note.body.isNotBlank()) append("${note.body}\n\n")
        note.transcript?.takeIf { it.isNotBlank() }?.let {
            append("## Transcript\n\n$it\n\n")
        }
        if (tasks.isNotEmpty()) {
            append("## Tasks\n\n")
            tasks.forEach { append("- ${it.title}\n") }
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

// One styled paragraph of the rendered card / PDF. Sizes are in sp;
// each renderer scales them to its own units.
private data class ShareBlock(
    val text: String,
    val sizeSp: Float,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val color: Int,
    val spacingAfterSp: Float = 12f,
)

private fun shareBlocks(
    note: CaptureFfi,
    tasks: List<TaskFfi>,
    palette: EssenciaColorPalette,
): List<ShareBlock> {
    val primary = palette.textPrimary.toArgb()
    val secondary = palette.textSecondary.toArgb()
    val blocks = mutableListOf<ShareBlock>()
    blocks += ShareBlock(
        note.title.ifBlank { "(untitled)" },
        sizeSp = 20f,
        bold = true,
        color = primary,
        spacingAfterSp = 8f,
    )
    val meta = listOfNotNull(
        note.createdAt?.takeIf { it.isNotBlank() },
        captureKindTitle(note.kind).takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    if (meta.isNotBlank()) {
        blocks += ShareBlock(meta, 12f, color = secondary, spacingAfterSp = 14f)
    }
    if (note.summary.isNotBlank()) {
        blocks += ShareBlock(
            note.summary,
            14f,
            italic = true,
            color = primary,
            spacingAfterSp = 12f,
        )
    }
    note.body.split("\n\n").map { it.trim() }.filter { it.isNotEmpty() }
        .forEach { paragraph ->
            blocks += ShareBlock(paragraph, 14f, color = primary)
        }
    note.transcript?.takeIf { it.isNotBlank() }?.let { transcript ->
        blocks += ShareBlock(
            "TRANSCRIPT",
            12f,
            bold = true,
            color = secondary,
            spacingAfterSp = 6f,
        )
        blocks += ShareBlock(transcript, 14f, color = primary, spacingAfterSp = 14f)
    }
    if (note.links.isNotEmpty()) {
        blocks += ShareBlock(
            "LINKS",
            12f,
            bold = true,
            color = secondary,
            spacingAfterSp = 6f,
        )
        note.links.forEach { link ->
            val suffix = buildString {
                if (link.title.isNotBlank()) append(" — ${link.title}")
                if (link.domain.isNotBlank()) append(" (${link.domain})")
            }
            blocks += ShareBlock("- ${link.url}$suffix", 13f, color = primary)
        }
        blocks += ShareBlock("", 13f, color = primary, spacingAfterSp = 2f)
    }
    if (tasks.isNotEmpty()) {
        blocks += ShareBlock(
            "TASKS",
            12f,
            bold = true,
            color = secondary,
            spacingAfterSp = 6f,
        )
        tasks.forEach { task ->
            val check = if (task.status == "completed") "x" else " "
            val due = task.dueLabel.takeIf { it.isNotBlank() }
                ?.let { " (due: $it)" }
                .orEmpty()
            blocks += ShareBlock("- [$check] ${task.title}$due", 13f, color = primary)
        }
    }
    return blocks
}

private fun paintFor(block: ShareBlock, scale: Float): TextPaint =
    TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = block.sizeSp * scale
        color = block.color
        val style = when {
            block.bold && block.italic -> Typeface.BOLD_ITALIC
            block.bold -> Typeface.BOLD
            block.italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        typeface = Typeface.create("sans-serif", style)
    }

private fun layoutFor(block: ShareBlock, paint: TextPaint, widthPx: Int): StaticLayout =
    StaticLayout.Builder.obtain(
        SpannableStringBuilder(block.text),
        0,
        block.text.length,
        paint,
        widthPx,
    )
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setLineSpacing(0f, 1.18f)
        .build()

private fun renderTextBitmap(
    blocks: List<ShareBlock>,
    palette: EssenciaColorPalette,
    scaledDensity: Float,
): Bitmap {
    val width = 1080
    val pad = 80
    val contentWidth = width - pad * 2
    val laidOut = blocks.filter { it.text.isNotBlank() }.map { block ->
        val paint = paintFor(block, scaledDensity)
        block to layoutFor(block, paint, contentWidth)
    }
    val spacingPx = { block: ShareBlock -> block.spacingAfterSp * scaledDensity }
    val totalHeight = pad * 2 +
        laidOut.sumOf { (block, layout) -> layout.height + spacingPx(block).toInt() }
    val bitmap = Bitmap.createBitmap(
        width,
        totalHeight.coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    val canvas = android.graphics.Canvas(bitmap)
    canvas.drawColor(palette.background.toArgb())
    var y = pad.toFloat()
    for ((block, layout) in laidOut) {
        canvas.save()
        canvas.translate(pad.toFloat(), y)
        layout.draw(canvas)
        canvas.restore()
        y += layout.height + spacingPx(block)
    }
    return bitmap
}

private fun renderPdf(
    file: File,
    blocks: List<ShareBlock>,
    palette: EssenciaColorPalette,
) {
    val document = PdfDocument()
    val pageWidth = 612
    val pageHeight = 792
    val margin = 48
    val contentWidth = pageWidth - margin * 2
    val scale = 1.15f
    var pageNumber = 1
    var pageInfo = PdfDocument.PageInfo.Builder(
        pageWidth,
        pageHeight,
        pageNumber,
    ).create()
    var page = document.startPage(pageInfo)
    var canvas = page.canvas
    canvas.drawColor(palette.background.toArgb())
    var y = margin.toFloat()

    fun nextPage() {
        document.finishPage(page)
        pageNumber++
        pageInfo = PdfDocument.PageInfo.Builder(
            pageWidth,
            pageHeight,
            pageNumber,
        ).create()
        page = document.startPage(pageInfo)
        canvas = page.canvas
        canvas.drawColor(palette.background.toArgb())
        y = margin.toFloat()
    }

    for (block in blocks.filter { it.text.isNotBlank() }) {
        val paint = paintFor(block, scale)
        val layout = layoutFor(block, paint, contentWidth)
        for (line in 0 until layout.lineCount) {
            val lineTop = layout.getLineTop(line)
            val lineBottom = layout.getLineBottom(line)
            val lineHeight = (lineBottom - lineTop).toFloat()
            if (y + lineHeight > pageHeight - margin) nextPage()
            val start = layout.getLineStart(line)
            val end = layout.getLineEnd(line)
            val text = block.text.substring(start, end).trimEnd('\n')
            val baseline = y + (layout.getLineBaseline(line) - lineTop)
            canvas.drawText(text, margin.toFloat(), baseline, paint)
            y += lineHeight
        }
        y += block.spacingAfterSp * scale
    }
    document.finishPage(page)
    FileOutputStream(file).use { out -> document.writeTo(out) }
    document.close()
}
