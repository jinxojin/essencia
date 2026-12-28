package dev.essencia.mobile.setup

import dev.essencia.mobile.setup.VaultRecoveryLogic.ExportGate
import dev.essencia.mobile.setup.VaultRecoveryLogic.RestorePlan
import dev.essencia.mobile.setup.VaultRecoveryLogic.RotateEvent
import dev.essencia.mobile.setup.VaultRecoveryLogic.RotationStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Pure vault-key recovery rules (ADR-0110 §5): the export passphrase
 * floor, the restore-adoption plan, and the rotation state machine.
 * JVM-only — no Android runtime, no FFI, no disk. The core re-checks
 * the floor at seal time; these tests pin the sheet-side gates and the
 * rotation transitions the UI drives.
 */
class VaultKeyRecoveryLogicTest {

    // --- Constants mirror the core floors (ADR-0110 §5.2, §3). ---

    @Test
    fun floorsMatchCoreConstants() {
        assertEquals(12, VaultRecoveryLogic.MIN_PASSPHRASE_CHARS)
        assertEquals(60, VaultRecoveryLogic.MIN_ENTROPY_BITS)
        assertEquals(".essencia-key", VaultRecoveryLogic.ENVELOPE_FILE_NAME)
    }

    // --- Export gate: character floor first, then entropy (§5.2). ---

    @Test
    fun emptyPassphraseIsTooShort() {
        assertEquals(
            ExportGate.TooShort,
            VaultRecoveryLogic.exportGate("", entropyBits = 500),
        )
    }

    @Test
    fun elevenCharactersAreTooShortEvenWithHighEntropy() {
        assertEquals(
            ExportGate.TooShort,
            VaultRecoveryLogic.exportGate("a1b2c3d4e5f", entropyBits = 500),
        )
    }

    @Test
    fun exactlyTwelveCharactersAtTheBitFloorAreReady() {
        assertEquals(
            ExportGate.Ready,
            VaultRecoveryLogic.exportGate("abcdefghijkl", entropyBits = 60),
        )
    }

    @Test
    fun oneBitBelowTheFloorIsTooWeak() {
        assertEquals(
            ExportGate.TooWeak,
            VaultRecoveryLogic.exportGate("abcdefghijkl", entropyBits = 59),
        )
    }

    @Test
    fun characterCountUsesCodePointsNotUtf16Units() {
        // One emoji is one character (two UTF-16 units): the core counts
        // `chars()`, so six emoji are six characters, not twelve.
        assertEquals(6, VaultRecoveryLogic.passphraseCharCount("🔑🔑🔑🔑🔑🔑"))
        assertEquals(
            ExportGate.TooShort,
            VaultRecoveryLogic.exportGate("🔑🔑🔑🔑🔑🔑", entropyBits = 500),
        )
        // Twelve emoji: twelve characters, gate passes on the estimate.
        assertEquals(
            ExportGate.Ready,
            VaultRecoveryLogic.exportGate("🔑".repeat(12), entropyBits = 60),
        )
    }

    // --- Restore plan (§5.5 + ADR-0090). ---

    @Test
    fun emptyVaultAdoptsDirectly() {
        assertSame(
            RestorePlan.DirectAdopt,
            VaultRecoveryLogic.restorePlan(vaultHasData = false),
        )
    }

    @Test
    fun vaultWithDataOffersTheExplicitChoice() {
        assertSame(
            RestorePlan.ChooseMergeOrErase,
            VaultRecoveryLogic.restorePlan(vaultHasData = true),
        )
    }

    // --- Rotation state machine (invariant 3: caveat before confirm). ---

    @Test
    fun rotationHappyPathReachesDone() {
        var step = RotationStep.Caveat
        step = VaultRecoveryLogic.rotateStep(step, RotateEvent.Continue)
        assertEquals(RotationStep.Armed, step)
        step = VaultRecoveryLogic.rotateStep(step, RotateEvent.Rotate)
        assertEquals(RotationStep.Running, step)
        step = VaultRecoveryLogic.rotateStep(step, RotateEvent.Succeeded)
        assertEquals(RotationStep.Done, step)
    }

    @Test
    fun rotationFailureRetriesThroughRunning() {
        var step = RotationStep.Running
        step = VaultRecoveryLogic.rotateStep(step, RotateEvent.Failed)
        assertEquals(RotationStep.Failed, step)
        step = VaultRecoveryLogic.rotateStep(step, RotateEvent.Rotate)
        assertEquals(RotationStep.Running, step)
    }

    @Test
    fun cancelFromEveryNonRunningStepReturnsToTheCaveat() {
        for (start in listOf(RotationStep.Armed, RotationStep.Done, RotationStep.Failed)) {
            assertEquals(
                RotationStep.Caveat,
                VaultRecoveryLogic.rotateStep(start, RotateEvent.Cancel),
            )
        }
    }

    @Test
    fun illegalTransitionsAreNoOps() {
        // The machine never advances on an event it does not know.
        assertEquals(
            RotationStep.Caveat,
            VaultRecoveryLogic.rotateStep(RotationStep.Caveat, RotateEvent.Rotate),
        )
        assertEquals(
            RotationStep.Running,
            VaultRecoveryLogic.rotateStep(RotationStep.Running, RotateEvent.Continue),
        )
        assertEquals(
            RotationStep.Done,
            VaultRecoveryLogic.rotateStep(RotationStep.Done, RotateEvent.Rotate),
        )
        assertEquals(
            RotationStep.Caveat,
            VaultRecoveryLogic.rotateStep(RotationStep.Caveat, RotateEvent.Cancel),
        )
    }

    @Test
    fun destructiveConfirmIsOnlyReachableFromArmed() {
        // The caveat step has no Rotate edge: the user must read the
        // caveat and press Continue before the Destructive action arms.
        val caveat = RotationStep.Caveat
        assertSame(caveat, VaultRecoveryLogic.rotateStep(caveat, RotateEvent.Succeeded))
        assertSame(caveat, VaultRecoveryLogic.rotateStep(caveat, RotateEvent.Failed))
    }
}