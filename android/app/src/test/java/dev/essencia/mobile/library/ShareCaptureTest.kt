package dev.essencia.mobile.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CaptureLinkFfi
import uniffi.essencia_core.TapeSegmentFfi
import uniffi.essencia_core.TaskFfi
import java.io.File
import java.time.ZoneId

class ShareCaptureTest {

    private fun sampleNote(
        kind: String = "screenshot",
        title: String = "Weekend packing list",
        summary: String = "Essential items for the mountain trip.",
        body: String = "Check weather forecast.\n\nPack layers.",
        transcript: String? = "Remember the headlamp.",
        tags: List<String> = listOf("travel", "hiking", "Travel"),
        links: List<CaptureLinkFfi> = listOf(
            CaptureLinkFfi(
                url = "https://example.com/checklist",
                title = "Checklist",
                domain = "example.com",
            ),
        ),
        createdAt: String? = "2026-12-18T19:40:00Z",
    ) = CaptureFfi(
        id = "cap-share-1",
        sourceId = "mobile",
        kind = kind,
        title = title,
        summary = summary,
        body = body,
        createdAt = createdAt,
        audioPath = null,
        audioAsset = null,
        audioDuration = null,
        transcript = transcript,
        imageCaption = null,
        imageAsset = null,
        aiStatus = "completed",
        aiDiscardedImage = false,
        tags = tags,
        aiHlc = "",
        aiOriginDevice = "",
        links = links,
        collectionIds = emptyList(),
        trashedAt = null,
        hlc = "",
        originDevice = "dev",
        deleted = false,
    )

    private fun sampleTask(
        id: String,
        title: String,
        status: String = "open",
        dueLabel: String = "",
    ) = TaskFfi(
        id = id,
        sourceId = "mobile",
        captureId = "cap-share-1",
        title = title,
        dueLabel = dueLabel,
        dueAt = null,
        status = status,
        hlc = "",
        originDevice = "dev",
        deleted = false,
    )

    @Test
    fun exportModelIncludesTagsTasksLinksAndFormatsKindAndTimestamp() {
        val model = buildShareExportModel(
            note = sampleNote(),
            tasks = listOf(
                sampleTask("t1", "Pack tent", status = "completed", dueLabel = "Today 18:00"),
                sampleTask("t2", "Buy snacks", status = "open", dueLabel = "Tomorrow 09:00"),
            ),
            imageFile = null,
        )
        // screenshot kind + no image file + spoken transcript falls back
        // to the VOICE NOTE badge (the picture is gone).
        assertEquals("VOICE NOTE", model.kindLabel)
        assertEquals("VOICE NOTE", formatExportKindLabel("voice"))
        assertEquals("PHOTO", formatExportKindLabel("photo"))
        assertEquals("WEB", formatExportKindLabel("web"))
        assertEquals("NOTE", formatExportKindLabel("note"))
        // Device-local conversion: derive expectations with the same
        // default zone the model uses so the test passes in any timezone.
        val (expectedTs, expectedDate) = formatExportTimestamp("2026-12-18T19:40:00Z")
        assertEquals(expectedTs, model.timestampLabel)
        assertEquals(expectedDate, model.dateOnlyLabel)
        assertEquals(listOf("travel", "hiking"), model.tags)
        assertEquals(2, model.bodyParagraphs.size)
        assertEquals("Remember the headlamp.", model.transcript)
        assertEquals(2, model.tasks.size)
        assertTrue(model.tasks[0].completed)
        assertFalse(model.tasks[1].completed)
        assertEquals("Today 18:00", model.tasks[0].dueLabel)
        assertEquals(1, model.links.size)
        assertEquals("example.com", model.links[0].domain)
    }

    @Test
    fun imageShareActionRoutesCardVsPhotoOnlyCorrectly() {
        assertEquals(
            ShareExportAction.EXPORT_RAW_PHOTO,
            resolveImageShareAction(hasImageFile = true, style = ImageShareStyle.PHOTO_ONLY),
        )
        assertEquals(
            ShareExportAction.RENDER_CARD_PNG,
            resolveImageShareAction(hasImageFile = true, style = ImageShareStyle.CARD),
        )
        // Without a photo file, PHOTO_ONLY safely falls back to rendering the card.
        assertEquals(
            ShareExportAction.RENDER_CARD_PNG,
            resolveImageShareAction(hasImageFile = false, style = ImageShareStyle.PHOTO_ONLY),
        )
        assertEquals(
            ShareExportAction.RENDER_CARD_PNG,
            resolveImageShareAction(hasImageFile = false, style = ImageShareStyle.CARD),
        )
    }

    @Test
    fun tagChipLayoutWrapsCleanlyAcrossRows() {
        val (chips, totalHeight) = layoutTagChips(
            labels = listOf("travel", "mountain-hiking", "gear", "weekend"),
            maxWidth = 220f,
            hPad = 10f,
            gapX = 8f,
            gapY = 6f,
            chipHeight = 24f,
            measureText = { it.length * 8f },
        )
        assertEquals(4, chips.size)
        assertTrue(chips.all { it.x >= 0f && it.x + it.width <= 220f })
        assertTrue(chips.any { it.y > 0f })
        assertTrue(totalHeight > 24f)
        assertEquals(chips.maxOf { it.y + it.height }, totalHeight, 0.001f)
    }

    @Test
    fun cardHeightRespectsMinimumForShortNotes() {
        // Short 1-line note stays >= 680px card height.
        assertEquals(680f, computeCardHeight(contentHeight = 140f, padY = 52f, minCardHeight = 680f), 0.001f)
        // Long capture expands smoothly past the minimum.
        assertEquals(1104f, computeCardHeight(contentHeight = 1000f, padY = 52f, minCardHeight = 680f), 0.001f)
    }

    @Test
    fun imageFrameFitPreservesAspectRatioWithinBounds() {
        val (w1, h1) = computeImageFrameSize(srcWidth = 2000, srcHeight = 1000, maxWidth = 800f, maxHeight = 560f)
        assertEquals(800f, w1, 0.001f)
        assertEquals(400f, h1, 0.001f)

        val (w2, h2) = computeImageFrameSize(srcWidth = 1080, srcHeight = 2400, maxWidth = 800f, maxHeight = 560f)
        assertEquals(560f, h2, 0.001f)
        assertEquals(252f, w2, 0.01f)

        assertEquals(0f to 0f, computeImageFrameSize(0, 100, 800f, 560f))
    }

    @Test
    fun orphanHeaderProtectionBreaksBeforeHeaderPlusFirstItem() {
        assertFalse(shouldBreakBeforeSection(y = 500f, pageBottom = 714f, headerHeight = 20f, firstItemHeight = 40f))
        assertTrue(shouldBreakBeforeSection(y = 680f, pageBottom = 714f, headerHeight = 20f, firstItemHeight = 40f))
    }

    @Test
    fun fallbackMarkdownIncludesTagsCompletedTasksAndDueLabels() {
        val md = fallbackMarkdown(
            note = sampleNote(tags = listOf("travel", "hiking")),
            tasks = listOf(
                sampleTask("t1", "Pack tent", status = "completed", dueLabel = "Today 18:00"),
                sampleTask("t2", "Buy snacks", status = "open"),
            ),
        )
        assertTrue(md.contains("#travel"))
        assertTrue(md.contains("#hiking"))
        assertTrue(md.contains("- [x] Pack tent (due: Today 18:00)"))
        assertTrue(md.contains("- [ ] Buy snacks"))
        assertTrue(md.contains("[Checklist](https://example.com/checklist)"))
        assertTrue(md.contains("## Transcript"))
    }

    @Test
    fun imageLikeKindFallsBackWithoutImageFile() {
        // (a) screenshot + imageFile=null + spoken transcript -> VOICE NOTE.
        val spoken = buildShareExportModel(
            note = sampleNote(kind = "screenshot", transcript = "Remember the headlamp."),
            tasks = emptyList(),
            imageFile = null,
        )
        assertEquals("VOICE NOTE", spoken.kindLabel)
        // (b) screenshot + imageFile=null + no transcript -> NOTE.
        val bare = buildShareExportModel(
            note = sampleNote(kind = "screenshot", transcript = null),
            tasks = emptyList(),
            imageFile = null,
        )
        assertEquals("NOTE", bare.kindLabel)
        // A real image file keeps the honest badge.
        val withImage = File.createTempFile("share-kind", ".jpg")
        withImage.deleteOnExit()
        val kept = buildShareExportModel(
            note = sampleNote(kind = "screenshot"),
            tasks = emptyList(),
            imageFile = withImage,
        )
        assertEquals("SCREENSHOT", kept.kindLabel)
    }

    @Test
    fun bracketOnlyTranscriptOmittedWhenCaptureHasContent() {
        // (c) imageFile present -> bracket-only transcript omitted.
        val img = File.createTempFile("share-blank", ".jpg")
        img.deleteOnExit()
        val withImg = buildShareExportModel(
            note = sampleNote(kind = "screenshot", transcript = "[BLANK_AUDIO]"),
            tasks = emptyList(),
            imageFile = img,
        )
        assertEquals(null, withImg.transcript)
        // (d) no image file but non-empty summary -> omitted as well.
        val withSummary = buildShareExportModel(
            note = sampleNote(kind = "screenshot", transcript = "[BLANK_AUDIO]"),
            tasks = emptyList(),
            imageFile = null,
        )
        assertEquals(null, withSummary.transcript)
        // (e) empty voice-only stub keeps the marker so the export is
        // never blank.
        val stub = buildShareExportModel(
            note = sampleNote(kind = "voice", summary = "", transcript = "[BLANK_AUDIO]"),
            tasks = emptyList(),
            imageFile = null,
        )
        assertEquals("[BLANK_AUDIO]", stub.transcript)
        assertEquals("VOICE NOTE", stub.kindLabel)
        val musicStub = buildShareExportModel(
            note = sampleNote(kind = "voice", summary = "", transcript = "[Music]"),
            tasks = emptyList(),
            imageFile = null,
        )
        assertEquals("[Music]", musicStub.transcript)
    }

    @Test
    fun bracketOnlyNonSpeechDetectionMatchesPipelineGate() {
        assertTrue(isBracketOnlyNonSpeech("[BLANK_AUDIO]"))
        assertTrue(isBracketOnlyNonSpeech("[Music]"))
        assertTrue(isBracketOnlyNonSpeech("[Silence]"))
        assertTrue(isBracketOnlyNonSpeech("[BLANK_AUDIO] [Music]"))
        assertTrue(isBracketOnlyNonSpeech("  [Music]\t\n[Silence]  "))
        assertFalse(isBracketOnlyNonSpeech(""))
        assertFalse(isBracketOnlyNonSpeech("Remember the headlamp."))
        assertFalse(isBracketOnlyNonSpeech("[Music] hello"))
        assertFalse(isBracketOnlyNonSpeech("hello [Music]"))
        assertFalse(isBracketOnlyNonSpeech("[unclosed"))
    }

    @Test
    fun voiceOnlyCaptureDoesNotRenderTranscriptTwice() {
        // compose_body keeps the transcript as the whole body for voice-only
        // captures — the export must show it once, under TRANSCRIPT.
        val note = sampleNote(
            kind = "voice",
            body = "Remember the headlamp.",
            transcript = "Remember the headlamp.",
        )
        val model = buildShareExportModel(note = note, tasks = emptyList(), imageFile = null)
        assertEquals(emptyList<String>(), model.bodyParagraphs)
        assertEquals("Remember the headlamp.", model.transcript)
        val md = fallbackMarkdown(note = note, tasks = emptyList())
        assertEquals(1, Regex("Remember the headlamp\\.").findAll(md).count())
    }

    @Test
    fun typedCaptureStripsEmbeddedTranscriptSection() {
        // compose_body appends "\n\nTranscript: <voice>" for typed+voice
        // captures — typed text stays, the duplicate leaves the body.
        val note = sampleNote(
            body = "Check weather forecast.\n\nPack layers.\n\nTranscript: Remember the headlamp.",
            transcript = "Remember the headlamp.",
        )
        val model = buildShareExportModel(note = note, tasks = emptyList(), imageFile = null)
        assertEquals(listOf("Check weather forecast.", "Pack layers."), model.bodyParagraphs)
        assertEquals("Remember the headlamp.", model.transcript)
        val md = fallbackMarkdown(note = note, tasks = emptyList())
        assertTrue(md.contains("Pack layers.\n\n## Transcript"))
        assertFalse(md.contains("Transcript: Remember"))
        assertEquals(1, Regex("Remember the headlamp\\.").findAll(md).count())
    }

    @Test
    fun undatedTaskSuppressesDuePillAndMarkdownSuffix() {
        val tasks = listOf(
            sampleTask("t1", "Pack tent", dueLabel = "No due date"),
            sampleTask("t2", "Buy snacks", dueLabel = "no due date"),
            sampleTask("t3", "Hike", dueLabel = "   "),
            sampleTask("t4", "Rest", dueLabel = "Tomorrow 09:00"),
        )
        val model = buildShareExportModel(note = sampleNote(), tasks = tasks, imageFile = null)
        assertEquals(listOf("", "", "", "Tomorrow 09:00"), model.tasks.map { it.dueLabel })
        val md = fallbackMarkdown(note = sampleNote(), tasks = tasks)
        assertFalse(md.contains("(due: No due date)"))
        assertFalse(md.contains("(due: no due date)"))
        assertTrue(md.contains("- [ ] Pack tent\n"))
        assertTrue(md.contains("- [ ] Buy snacks\n"))
        assertTrue(md.contains("- [ ] Hike\n"))
        assertTrue(md.contains("- [ ] Rest (due: Tomorrow 09:00)"))
    }

    @Test
    fun formatExportTimestampConvertsOffsetToProvidedZone() {
        val raw = "2026-12-18T19:40:00Z"
        assertEquals(
            "18 DEC 2026 · 19:40" to "18 DEC 2026",
            formatExportTimestamp(raw, ZoneId.of("UTC")),
        )
        assertEquals(
            "19 DEC 2026 · 03:40" to "19 DEC 2026",
            formatExportTimestamp(raw, ZoneId.of("Asia/Shanghai")),
        )
        // Naive timestamps carry no offset to convert.
        assertEquals(
            "18 DEC 2026 · 19:40",
            formatExportTimestamp("2026-12-18 19:40:00", ZoneId.of("Asia/Shanghai")).first,
        )
        assertEquals("" to "", formatExportTimestamp(null))
    }

    @Test
    fun tagsDedupedCaseInsensitivelyInModelAndMarkdown() {
        val note = sampleNote(tags = listOf("travel", "Travel", "TRAVEL", "hiking"))
        val model = buildShareExportModel(note = note, tasks = emptyList(), imageFile = null)
        assertEquals(listOf("travel", "hiking"), model.tags)
        val md = fallbackMarkdown(note = note, tasks = emptyList())
        assertTrue(md.contains("#travel"))
        assertFalse(md.contains("#Travel"))
        assertFalse(md.contains("#TRAVEL"))
        assertTrue(md.contains("#hiking"))
    }

    @Test
    fun tapeTagBadgesVoiceExportsAsTape() {
        // Canonical tape tag on a voice capture.
        val tape = buildShareExportModel(
            note = sampleNote(kind = "voice", tags = listOf("tape"), transcript = "Reviewed the plan."),
            tasks = emptyList(),
            imageFile = null,
        )
        assertEquals("TAPE", tape.kindLabel)
        // Legacy `meeting` spelling stays read-compatible.
        val legacy = buildShareExportModel(
            note = sampleNote(kind = "voice", tags = listOf("meeting"), transcript = "Reviewed the plan."),
            tasks = emptyList(),
            imageFile = null,
        )
        assertEquals("TAPE", legacy.kindLabel)
        // Tag match is trimmed and case-insensitive.
        assertTrue(isTapeCapture("voice", listOf("tape")))
        assertTrue(isTapeCapture("VOICE", listOf("  Meeting  ")))
        assertEquals("TAPE", formatExportKindLabel("voice", listOf("  TAPE  ")))
        // Untagged voice stays VOICE NOTE.
        assertEquals("VOICE NOTE", formatExportKindLabel("voice"))
        assertEquals("VOICE NOTE", formatExportKindLabel("voice", listOf("work")))
        assertFalse(isTapeCapture("voice", listOf("work")))
        // Typed captures never badge as tape, whatever their tags.
        assertFalse(isTapeCapture("note", listOf("tape")))
        assertEquals("NOTE", formatExportKindLabel("note", listOf("tape")))
        val typed = buildShareExportModel(
            note = sampleNote(kind = "note", tags = listOf("tape"), transcript = null),
            tasks = emptyList(),
            imageFile = null,
        )
        assertEquals("NOTE", typed.kindLabel)
    }

    @Test
    fun summaryBoldHeadingRangesBoldOnlyStructuredHeadings() {
        val summary = "Overview of the tape.\n\n" +
            "Key decisions:\n- Ship the beta\n- Freeze scope\n\n" +
            "Key concepts:\n- Dual stamp\n\n" +
            "Key answers:\n- Yes\n\n" +
            "Key points:\n- One engine\n\n" +
            "Open items:\n- Verify on device\n\n" +
            "Highlights:\n- Zero regressions"
        val ranges = summaryBoldHeadingRanges(summary)
        assertEquals(6, ranges.size)
        assertEquals(
            listOf("Key decisions:", "Key concepts:", "Key answers:", "Key points:", "Open items:", "Highlights:"),
            ranges.map { summary.substring(it) },
        )
        // Every range covers exactly its heading line — never a newline.
        assertTrue(ranges.all { !summary.substring(it).contains('\n') })
        // The six headings match case-insensitively.
        assertTrue(isStructuredSummaryHeading("KEY DECISIONS:", null))
    }

    @Test
    fun summaryBoldHeadingRangesIgnoresMidSentenceColonsAndMarkdownBold() {
        // Mid-sentence colon, a colon line followed by prose, and a
        // **bold** line are not headings.
        val summary = "The plan: solid.\n\nNote:\nstill prose, not bullets.\n\n**Bold note**\n\nKey points:\n- x"
        val ranges = summaryBoldHeadingRanges(summary)
        assertEquals(1, ranges.size)
        assertEquals("Key points:", summary.substring(ranges.single()))
        assertFalse(isStructuredSummaryHeading("Note:", null))
        assertFalse(isStructuredSummaryHeading("Note:", "prose"))
        assertTrue(isStructuredSummaryHeading("Note:", "- bullet"))
        assertFalse(isSummaryBulletLine("**Bold note**"))
        assertTrue(isSummaryBulletLine("- Ship it"))
        assertTrue(isSummaryBulletLine("• Ship it"))
        assertTrue(isSummaryBulletLine("* Ship it"))
        assertFalse(isSummaryBulletLine("plain"))
    }

    @Test
    fun summaryBoldHeadingRangesHandlesCrlfAndCustomShortHeadings() {
        // \r\n keeps exact raw offsets; "A:" followed by a non-bullet is
        // not a custom heading.
        val crlf = "A:\r\nKey decisions:\r\n- x\r\n"
        val crlfRanges = summaryBoldHeadingRanges(crlf)
        assertEquals(1, crlfRanges.size)
        assertEquals("Key decisions:", crlf.substring(crlfRanges.single()))
        // Custom 2..40-char heading counts when a bullet follows.
        val custom = "Decisions:\n- Ship it"
        val customRanges = summaryBoldHeadingRanges(custom)
        assertEquals(1, customRanges.size)
        assertEquals("Decisions:", custom.substring(customRanges.single()))
        // A colon line followed by prose is not a custom heading.
        assertEquals(emptyList<IntRange>(), summaryBoldHeadingRanges("Decisions:\nship it"))
    }

    private fun sampleSegment(
        seq: UInt,
        startMs: ULong,
        endMs: ULong,
        speakerLabel: String,
        text: String,
    ) = TapeSegmentFfi(
        seq = seq,
        startMs = startMs,
        endMs = endMs,
        clusterId = 0u,
        speakerProfileId = null,
        speakerLabel = speakerLabel,
        text = text,
    )

    @Test
    fun formatSrtTimestampUsesCommaMillisAndZeroPadding() {
        assertEquals("00:00:00,000", formatSrtTimestamp(0L))
        assertEquals("00:00:05,250", formatSrtTimestamp(5_250L))
        assertEquals("01:02:03,009", formatSrtTimestamp(3_723_009L))
        assertEquals("00:00:00,000", formatSrtTimestamp(-1_000L))
    }

    @Test
    fun parseDurationLabelToMsHandlesMmSsAndHMmSs() {
        assertEquals(65_000L, parseDurationLabelToMs("01:05"))
        assertEquals(3_723_000L, parseDurationLabelToMs("1:02:03"))
        assertNull(parseDurationLabelToMs(null))
        assertNull(parseDurationLabelToMs(""))
        assertNull(parseDurationLabelToMs("00:75"))
    }

    @Test
    fun buildCaptureSrtPrefersTapeSegmentsAndEnforcesMonotonicNonOverlap() {
        val segments = listOf(
            // Deliberately out of order and overlapping.
            sampleSegment(seq = 2u, startMs = 3_000uL, endMs = 6_000uL, speakerLabel = "Bob", text = "Second line."),
            sampleSegment(seq = 1u, startMs = 0uL, endMs = 4_500uL, speakerLabel = "Alice", text = "First line."),
            sampleSegment(seq = 3u, startMs = 3_000uL, endMs = 3_000uL, speakerLabel = "", text = "Third line."),
            sampleSegment(seq = 4u, startMs = 10_000uL, endMs = 11_000uL, speakerLabel = "Skip", text = "   "),
        )
        val srt = buildCaptureSrt(
            transcript = "[00:00] Ignored transcript fallback.",
            tapeSegments = segments,
            durationMs = 20_000L,
        )!!
        val expected = buildString {
            append("1\n00:00:00,000 --> 00:00:03,000\nAlice: First line.\n\n")
            append("2\n00:00:03,000 --> 00:00:06,000\nBob: Second line.\n\n")
            append("3\n00:00:06,000 --> 00:00:20,000\nThird line.\n")
        }
        assertEquals(expected, srt)
    }

    @Test
    fun buildCaptureSrtFallsBackToTimestampedTranscriptAndUsesDurationOr5sTail() {
        val transcript = """
            [00:00] Alice: Hello team.
            [00:08] Let's review the roadmap.
        """.trimIndent()
        val withDuration = buildCaptureSrt(transcript, emptyList(), durationMs = 15_000L)!!
        assertTrue(withDuration.contains("1\n00:00:00,000 --> 00:00:08,000\nAlice: Hello team.\n"))
        assertTrue(withDuration.contains("2\n00:00:08,000 --> 00:00:15,000\nLet's review the roadmap.\n"))

        val withoutDuration = buildCaptureSrt(transcript, emptyList(), durationMs = null)!!
        assertTrue(withoutDuration.contains("2\n00:00:08,000 --> 00:00:13,000\nLet's review the roadmap.\n"))
    }

    @Test
    fun buildCaptureSrtReturnsNullWhenNeitherSegmentsNorTimestampedTranscriptExist() {
        assertNull(buildCaptureSrt(null, emptyList(), durationMs = 10_000L))
        assertNull(buildCaptureSrt("Plain un-timestamped note.", emptyList(), durationMs = 10_000L))
        assertNull(
            buildCaptureSrt(
                transcript = "",
                tapeSegments = listOf(sampleSegment(1u, 0uL, 2_000uL, "Alice", "  ")),
                durationMs = 10_000L,
            ),
        )
    }

    @Test
    fun buildCapturePlainTextHasNoMarkdownSyntaxAndDeduplicatesBody() {
        val note = sampleNote(
            title = "Weekly Sync",
            summary = "Short summary.",
            body = "Agenda item one.\n\nTranscript: Remember the headlamp.",
            transcript = "Remember the headlamp.",
            tags = listOf("work", "sync"),
        )
        val model = buildShareExportModel(
            note = note,
            tasks = listOf(sampleTask("t1", "Send recap", status = "open", dueLabel = "No due date")),
            imageFile = null,
        )
        val txt = buildCapturePlainText(model)
        assertFalse(txt.contains('#'))
        assertFalse(txt.contains("**"))
        assertFalse(txt.contains('`'))
        assertFalse(txt.contains("]("))
        assertTrue(txt.startsWith("Weekly Sync\n"))
        assertTrue(txt.contains("Short summary."))
        assertTrue(txt.contains("Agenda item one."))
        assertTrue(txt.contains("TRANSCRIPT\nRemember the headlamp."))
        // Transcript should appear only once (deduped out of body).
        assertEquals(1, Regex("Remember the headlamp\\.").findAll(txt).count())
        assertTrue(txt.contains("Open: Send recap"))
        assertTrue(txt.contains("Checklist - https://example.com/checklist"))
        assertTrue(txt.contains("TAGS\nwork, sync"))
    }
}
