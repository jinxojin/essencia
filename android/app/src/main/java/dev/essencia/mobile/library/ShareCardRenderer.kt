package dev.essencia.mobile.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.StyleSpan
import java.io.File
import java.util.Locale

internal fun decodeScaled(file: File, maxDimension: Int): Bitmap? {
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

internal fun renderPdfFirstPagePreview(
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

internal fun makeTextPaint(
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

internal fun buildLayout(
    text: CharSequence,
    paint: TextPaint,
    widthPx: Int,
    lineSpacingMult: Float = 1.22f,
    maxLines: Int = Int.MAX_VALUE,
): StaticLayout = StaticLayout.Builder.obtain(
    text,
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

/**
 * Summary layout with the structured-summary headings bolded
 * (2026-12-30 share handout): Tape `Key decisions:`-style headings get a
 * StyleSpan over their exact raw range from [summaryBoldHeadingRanges];
 * plain summaries pass through unchanged. Both the Image Card and the
 * PDF build their summary callout through this so the two renderers stay
 * visually identical.
 */
internal fun buildSummaryLayout(
    summary: String,
    paint: TextPaint,
    widthPx: Int,
    lineSpacingMult: Float = 1.24f,
): StaticLayout {
    val text = SpannableStringBuilder(summary)
    summaryBoldHeadingRanges(summary).forEach { range ->
        text.setSpan(
            StyleSpan(Typeface.BOLD),
            range.first,
            range.last + 1,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
    return buildLayout(text, paint, widthPx, lineSpacingMult = lineSpacingMult)
}

internal fun drawRoundedImageFrame(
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

internal fun drawSummaryCallout(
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

internal fun drawTagPillRows(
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

internal fun measureTaskRowHeight(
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

internal fun drawVectorTaskRow(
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
        buildSummaryLayout(it, summaryPaint, innerW)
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

