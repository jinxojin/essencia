package dev.essencia.mobile.capture

import androidx.lifecycle.Lifecycle
import dev.essencia.mobile.assistant.AssistScreenshotAction
import dev.essencia.mobile.assistant.resolveAssistScreenshotAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayComposeHostTest {

    @Test
    fun lifecycleMovesFromInitializedToResumedToDestroyed() {
        val owner = OverlayViewTreeOwner()
        assertEquals(Lifecycle.State.INITIALIZED, owner.currentState())

        owner.moveToResumed()
        assertEquals(Lifecycle.State.RESUMED, owner.currentState())

        owner.moveToPaused()
        assertEquals(Lifecycle.State.STARTED, owner.currentState())

        owner.moveToResumed()
        assertEquals(Lifecycle.State.RESUMED, owner.currentState())

        owner.moveToDestroyed()
        assertEquals(Lifecycle.State.DESTROYED, owner.currentState())
    }

    @Test
    fun destroyIsIdempotentAndPreventsReResuming() {
        val owner = OverlayViewTreeOwner()
        owner.moveToResumed()
        owner.moveToDestroyed()
        assertEquals(Lifecycle.State.DESTROYED, owner.currentState())

        // Second teardown and post-destroy resume are safe no-ops.
        owner.moveToDestroyed()
        owner.moveToResumed()
        owner.moveToPaused()
        assertEquals(Lifecycle.State.DESTROYED, owner.currentState())
    }

    @Test
    fun destroyBeforeAttachLeavesDestroyedState() {
        val owner = OverlayViewTreeOwner()
        owner.moveToDestroyed()
        assertEquals(Lifecycle.State.DESTROYED, owner.currentState())
    }

    @Test
    fun composerImageDetectionSupportsFilePathAndInMemoryBitmap() {
        assertFalse(hasComposerImage(imagePath = "", hasInMemoryBitmap = false))
        assertFalse(hasComposerImage(imagePath = "   ", hasInMemoryBitmap = false))
        assertTrue(hasComposerImage(imagePath = "/cache/shot.jpg", hasInMemoryBitmap = false))
        assertTrue(hasComposerImage(imagePath = "", hasInMemoryBitmap = true))
        assertTrue(hasComposerImage(imagePath = "/cache/shot.jpg", hasInMemoryBitmap = true))
    }

    @Test
    fun composerTextPlaceholderMatchesImagePresenceAcrossHosts() {
        assertEquals("Write a note…", composerTextPlaceholder(hasImage = false))
        assertEquals("Add text about this screenshot…", composerTextPlaceholder(hasImage = true))
    }

    @Test
    fun composerAutoProcessGateStillGuardsOverlayPath() {
        var enqueued = false
        enqueueAutoProcessIfEnabled(
            isEnabled = { false },
            enqueue = { enqueued = true },
        )
        assertFalse(enqueued)

        enqueueAutoProcessIfEnabled(
            isEnabled = { true },
            enqueue = { enqueued = true },
        )
        assertTrue(enqueued)
    }

    @Test
    fun micPermissionActionHandlesOverlayHostsWithoutActivityResultRegistry() {
        assertEquals(
            MicPermissionAction.START_RECORDING,
            resolveMicPermissionAction(hasPermission = true, canRequestInPlace = true),
        )
        assertEquals(
            MicPermissionAction.START_RECORDING,
            resolveMicPermissionAction(hasPermission = true, canRequestInPlace = false),
        )
        assertEquals(
            MicPermissionAction.REQUEST_IN_PLACE,
            resolveMicPermissionAction(hasPermission = false, canRequestInPlace = true),
        )
        assertEquals(
            MicPermissionAction.DENY_WITHOUT_LAUNCHER,
            resolveMicPermissionAction(hasPermission = false, canRequestInPlace = false),
        )
    }

    @Test
    fun outlineOriginTracksTriggerButtonAndDeviceModel() {
        val essential3a = resolveOutlineOrigin(
            PushToTalkSource.ESSENTIAL_KEY,
            model = "A059",
            device = "Asteroids",
        )
        val power3a = resolveOutlineOrigin(
            PushToTalkSource.POWER_BUTTON,
            model = "A059",
            device = "Asteroids",
        )
        val volume3a = resolveOutlineOrigin(
            PushToTalkSource.VOLUME_DOWN,
            model = "A059",
            device = "Asteroids",
        )
        assertEquals(OutlineOriginEdge.RIGHT, essential3a.edge)
        assertEquals(OutlineOriginEdge.RIGHT, power3a.edge)
        assertEquals(OutlineOriginEdge.LEFT, volume3a.edge)
        assertTrue(essential3a.yFraction > power3a.yFraction)

        val essential3 = resolveOutlineOrigin(
            PushToTalkSource.ESSENTIAL_KEY,
            model = "A024",
            device = "Metroid",
        )
        val power3 = resolveOutlineOrigin(
            PushToTalkSource.POWER_BUTTON,
            model = "A024",
            device = "Metroid",
        )
        assertEquals(OutlineOriginEdge.RIGHT, essential3.edge)
        assertEquals(0.56f, essential3.yFraction, 0.001f)
        assertEquals(0.40f, power3.yFraction, 0.001f)

        val fallbackVol = resolveOutlineOrigin(
            PushToTalkSource.VOLUME_DOWN,
            model = "UnknownPhone",
            device = "unknown",
        )
        assertEquals(OutlineOriginEdge.LEFT, fallbackVol.edge)
        assertEquals(0.36f, fallbackVol.yFraction, 0.001f)

        // Cover remaining Nothing Phone / CMF model branches.
        val essential3aPro = resolveOutlineOrigin(
            PushToTalkSource.ESSENTIAL_KEY,
            model = "A059P",
            device = "Asteroids",
        )
        assertEquals(OutlineOriginEdge.RIGHT, essential3aPro.edge)
        assertEquals(0.58f, essential3aPro.yFraction, 0.001f)

        val cmf2Pro = resolveOutlineOrigin(
            PushToTalkSource.ESSENTIAL_KEY,
            model = "A001",
            device = "cmf",
        )
        assertEquals(OutlineOriginEdge.RIGHT, cmf2Pro.edge)
        assertEquals(0.58f, cmf2Pro.yFraction, 0.001f)

        for (legacyModel in listOf("A063", "A065", "A142")) {
            val powerLegacy = resolveOutlineOrigin(
                PushToTalkSource.POWER_BUTTON,
                model = legacyModel,
                device = "",
            )
            val volLegacy = resolveOutlineOrigin(
                PushToTalkSource.VOLUME_DOWN,
                model = legacyModel,
                device = "",
            )
            assertEquals(OutlineOriginEdge.RIGHT, powerLegacy.edge)
            assertEquals(0.40f, powerLegacy.yFraction, 0.001f)
            assertEquals(OutlineOriginEdge.LEFT, volLegacy.edge)
            assertEquals(0.35f, volLegacy.yFraction, 0.001f)
        }
    }

    @Test
    fun outlineWrapGeometryIsSymmetricForRightAndLeftEdges() {
        val rightOrigin = OutlineOrigin(OutlineOriginEdge.RIGHT, 0.58f)
        val gRight = computeOutlineWrapGeometry(
            width = 1080f,
            height = 2400f,
            inset = 6f,
            cornerRadius = 90f,
            origin = rightOrigin,
        )
        assertEquals(gRight.right, gRight.startX, 0.001f)
        assertEquals(gRight.left, gRight.meetX, 0.001f)
        assertEquals(gRight.upperLength, gRight.lowerLength, 0.01f)
        assertEquals(2400f, gRight.anchorY + gRight.meetY, 0.01f)

        val leftOrigin = OutlineOrigin(OutlineOriginEdge.LEFT, 0.36f)
        val gLeft = computeOutlineWrapGeometry(
            width = 1080f,
            height = 2400f,
            inset = 6f,
            cornerRadius = 90f,
            origin = leftOrigin,
        )
        assertEquals(gLeft.left, gLeft.startX, 0.001f)
        assertEquals(gLeft.right, gLeft.meetX, 0.001f)
        assertEquals(gLeft.upperLength, gLeft.lowerLength, 0.01f)
        assertEquals(2400f, gLeft.anchorY + gLeft.meetY, 0.01f)

        // Zero corner radius and tiny degenerate sizes stay well-formed.
        val gSharp = computeOutlineWrapGeometry(
            width = 100f,
            height = 200f,
            inset = 0f,
            cornerRadius = 0f,
            origin = rightOrigin,
        )
        assertEquals(0f, gSharp.radius, 0.001f)
        assertEquals(gSharp.upperLength, gSharp.lowerLength, 0.01f)

        val gTiny = computeOutlineWrapGeometry(
            width = 4f,
            height = 4f,
            inset = 10f,
            cornerRadius = 50f,
            origin = leftOrigin,
        )
        assertEquals(0f, gTiny.radius, 0.001f)
        assertEquals(gTiny.left, gTiny.right, 0.001f)
        assertEquals(gTiny.top, gTiny.bottom, 0.001f)
    }

    @Test
    fun outlineWrapGeometryTopCenterIsSymmetric() {
        val g = computeOutlineWrapGeometry(
            width = 1080f,
            height = 2400f,
            inset = 6f,
            cornerRadius = 90f,
            origin = OutlineOrigin.TOP_CENTER,
        )
        assertEquals(OutlineOriginEdge.TOP, OutlineOrigin.TOP_CENTER.edge)
        // Starts at top-center, meets at bottom-center, equal arms.
        assertEquals(540f, g.startX, 0.001f)
        assertEquals(g.top, g.anchorY, 0.001f)
        assertEquals(540f, g.meetX, 0.001f)
        assertEquals(g.bottom, g.meetY, 0.001f)
        assertEquals(g.upperLength, g.lowerLength, 0.01f)

        // Off-center anchors mirror across the vertical midline.
        val gOff = computeOutlineWrapGeometry(
            width = 1080f,
            height = 2400f,
            inset = 6f,
            cornerRadius = 90f,
            origin = OutlineOrigin(OutlineOriginEdge.TOP, 0.25f),
        )
        assertEquals(270f, gOff.startX, 0.001f)
        assertEquals(810f, gOff.meetX, 0.001f)
        assertEquals(gOff.upperLength, gOff.lowerLength, 0.01f)
    }

    @Test
    fun outlineStrokeWidthRampsAcrossWrapShrinkSettleAndCancel() {
        assertEquals(5f, resolveOutlineStrokeDp(false, outlineProgress = 0.4f, shrinkFraction = 1f), 0.001f)
        assertEquals(5f, resolveOutlineStrokeDp(false, outlineProgress = 1f, shrinkFraction = 1f), 0.001f)
        assertEquals(3f, resolveOutlineStrokeDp(false, outlineProgress = 1f, shrinkFraction = 0.5f), 0.001f)
        assertEquals(1f, resolveOutlineStrokeDp(false, outlineProgress = 1f, shrinkFraction = 0f), 0.001f)
        assertEquals(1f, resolveOutlineStrokeDp(true, outlineProgress = 1f, shrinkFraction = 0f), 0.001f)
        assertEquals(0.5f, resolveOutlineStrokeDp(true, outlineProgress = 1f, shrinkFraction = 0.5f), 0.001f)
        assertEquals(0f, resolveOutlineStrokeDp(true, outlineProgress = 1f, shrinkFraction = 1f), 0.001f)
    }

    @Test
    fun cropHandlesAppearOnlyAfterEntrySettlesAndHideOnCancelOrExit() {
        assertFalse(resolveCropHandlesVisible(entrySettled = false, reverseShrink = false, exiting = false))
        assertFalse(resolveCropHandlesVisible(entrySettled = false, reverseShrink = true, exiting = false))
        assertFalse(resolveCropHandlesVisible(entrySettled = true, reverseShrink = true, exiting = false))
        // Send-exit hides the handles for the whole exit window
        // (ADR-0051 amendment, 2026-12-21) even after settle.
        assertFalse(resolveCropHandlesVisible(entrySettled = true, reverseShrink = false, exiting = true))
        assertTrue(resolveCropHandlesVisible(entrySettled = true, reverseShrink = false, exiting = false))
    }

    @Test
    fun exitChoreographyLayersStayOrderedWithinTheWindow() {
        // Dock (layer 1) finishes inside the total window…
        assertTrue(EXIT_DOCK_DURATION_MS in 1..EXIT_TOTAL_DURATION_MS)
        // …the image slide and the backdrop fade each end exactly at
        // the window close…
        assertEquals(EXIT_TOTAL_DURATION_MS, EXIT_IMAGE_DELAY_MS + EXIT_IMAGE_DURATION_MS)
        assertEquals(EXIT_TOTAL_DURATION_MS, EXIT_BACKDROP_DELAY_MS + EXIT_BACKDROP_DURATION_MS)
        // …and the backdrop starts no earlier than the image slide.
        assertTrue(EXIT_BACKDROP_DELAY_MS >= EXIT_IMAGE_DELAY_MS)
        assertTrue(EXIT_BACKDROP_DELAY_MS < EXIT_TOTAL_DURATION_MS)
        assertTrue(EXIT_IMAGE_DELAY_MS > 0)
    }

    @Test
    fun exitWindowClosesWhenTheLastParallelLayerLands() {
        // Parallel exit (ADR-0051 amendment): the coroutineScope joins
        // the layer jobs — the window closes exactly when the last one
        // lands, never the old sequential delay(55)+delay(60)+
        // delay(285) dead hang (400ms).
        assertEquals(EXIT_TOTAL_DURATION_MS, exitWindowMs(noImageEntry = false))
        // No later layer than the window: the exit can never wait past
        // the image slide / backdrop fade landings.
        assertTrue(exitWindowMs(noImageEntry = false) <= EXIT_IMAGE_DELAY_MS + EXIT_IMAGE_DURATION_MS)
        assertTrue(exitWindowMs(noImageEntry = false) <= EXIT_BACKDROP_DELAY_MS + EXIT_BACKDROP_DURATION_MS)
        // No-image entries have no image/backdrop layers: the dock
        // alone closes the exit.
        assertEquals(EXIT_DOCK_DURATION_MS, exitWindowMs(noImageEntry = true))
    }

    @Test
    fun cancelFinishRequiresBothLegsExceptForNoImageEntries() {
        assertFalse(shouldFinishCancel(dockReversed = false, imageReversed = false, noImageEntry = false))
        assertFalse(shouldFinishCancel(dockReversed = true, imageReversed = false, noImageEntry = false))
        assertFalse(shouldFinishCancel(dockReversed = false, imageReversed = true, noImageEntry = false))
        assertTrue(shouldFinishCancel(dockReversed = true, imageReversed = true, noImageEntry = false))
        // No-image entries have no image leg to land — the dock leg
        // alone finishes the cancel (the old gate hung there).
        assertTrue(shouldFinishCancel(dockReversed = true, imageReversed = false, noImageEntry = true))
        assertFalse(shouldFinishCancel(dockReversed = false, imageReversed = true, noImageEntry = true))
    }

    @Test
    fun composerBottomInsetRespectsNavigationBarOnlyForOverlayHosts() {
        // Activity host (respects nothing): IME inset alone.
        assertEquals(120f, composerBottomInsetPx(120f, 48f, respectNavigationBarInset = false), 0.001f)
        // Keyboard up: the IME inset already spans the nav area — no
        // stacking even for overlay hosts.
        assertEquals(120f, composerBottomInsetPx(120f, 48f, respectNavigationBarInset = true), 0.001f)
        // Keyboard down: overlay hosts clear the live nav bar…
        assertEquals(48f, composerBottomInsetPx(0f, 48f, respectNavigationBarInset = true), 0.001f)
        // …the Activity host keeps IME-only clearance.
        assertEquals(0f, composerBottomInsetPx(0f, 48f, respectNavigationBarInset = false), 0.001f)
    }

    @Test
    fun micDeniedCopyAdaptsToImagePresenceAndReaskAvailability() {
        assertEquals(
            "Microphone permission denied. Allow it in system settings, or switch to text for this screenshot.",
            micDeniedMessage(hasImage = true, canRequestInPlace = true),
        )
        assertEquals(
            "Microphone permission denied. Allow it in system settings, or switch to text.",
            micDeniedMessage(hasImage = false, canRequestInPlace = true),
        )
        assertEquals(
            "Microphone permission denied. This screenshot cannot take voice input.",
            micDeniedMessage(hasImage = true, canRequestInPlace = false),
        )
        assertEquals(
            "Microphone permission denied. Voice input is unavailable here.",
            micDeniedMessage(hasImage = false, canRequestInPlace = false),
        )
    }

    @Test
    fun cropCornerRadiusStaysUnifiedSoDotsNeverSnapAtDragStart() {
        val base = 100f
        // Full and edge-touching crops share one radius — the cutout, the
        // yellow border, and the dots (arcInset = r*(1-0.7071)) can no
        // longer jump between a 38dp and a 24dp outline mid-gesture.
        assertEquals(base, resolveCropCornerRadiusPx(base, 1080f, 2400f), 0.001f)
        assertEquals(base, resolveCropCornerRadiusPx(base, 400f, 300f), 0.001f)
        // Tiny crops clamp to half the shorter side, continuously with the
        // drag, and degenerate sizes stay well-formed.
        assertEquals(30f, resolveCropCornerRadiusPx(base, 80f, 60f), 0.001f)
        assertEquals(10f, resolveCropCornerRadiusPx(base, 20f, 20f), 0.001f)
        assertEquals(0f, resolveCropCornerRadiusPx(base, 0f, 50f), 0.001f)
        // Dot anchors ride the curve: inset is proportional to the radius.
        val r = resolveCropCornerRadiusPx(base, 80f, 60f)
        assertEquals(30f * (1f - 0.7071f), r * (1f - 0.7071f), 0.001f)
    }

    @Test
    fun assistScreenshotActionFallsBackToKeyServiceBeforeDockOnly() {
        assertEquals(
            AssistScreenshotAction.SHOW_NATIVE,
            resolveAssistScreenshotAction(hasScreenshot = true, hasKeyService = true),
        )
        assertEquals(
            AssistScreenshotAction.SHOW_NATIVE,
            resolveAssistScreenshotAction(hasScreenshot = true, hasKeyService = false),
        )
        assertEquals(
            AssistScreenshotAction.FALLBACK_KEY_SERVICE,
            resolveAssistScreenshotAction(hasScreenshot = false, hasKeyService = true),
        )
        assertEquals(
            AssistScreenshotAction.SHOW_DOCK_ONLY,
            resolveAssistScreenshotAction(hasScreenshot = false, hasKeyService = false),
        )
    }
}
