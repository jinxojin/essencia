package dev.essencia.mobile.library

import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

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

        // Summary callout (orphan-protected with its header; structured
        // headings bolded like the Image Card — buildSummaryLayout).
        if (model.summary.isNotBlank()) {
            val summaryInnerW = (contentWidth - 3f - 20f).toInt()
            val summaryLayout = buildSummaryLayout(model.summary, summaryPaint, summaryInnerW)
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
