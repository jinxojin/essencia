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
    fun cropHandlesAppearOnlyAfterEntrySettlesAndHideOnCancel() {
        assertFalse(resolveCropHandlesVisible(entrySettled = false, reverseShrink = false))
        assertFalse(resolveCropHandlesVisible(entrySettled = false, reverseShrink = true))
        assertFalse(resolveCropHandlesVisible(entrySettled = true, reverseShrink = true))
        assertTrue(resolveCropHandlesVisible(entrySettled = true, reverseShrink = false))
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
