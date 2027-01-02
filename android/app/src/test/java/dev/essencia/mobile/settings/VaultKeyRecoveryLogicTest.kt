package dev.essencia.mobile.settings

import dev.essencia.mobile.settings.VaultRecoveryLogic.ExportGate
import dev.essencia.mobile.settings.VaultRecoveryLogic.RestorePlan
import dev.essencia.mobile.settings.VaultRecoveryLogic.RotateEvent
import dev.essencia.mobile.settings.VaultRecoveryLogic.RotationStep
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure vault-key recovery rules (ADR-0110 §5): the export passphrase
 * floor, the restore-adoption plan, the emptiness probe behind it, the
 * rotation state machine, and the rotation sequence.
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

    // --- Emptiness probe (§5.5): every category alone blocks a silent adopt. ---

    private fun data(
        captures: Boolean = false,
        trashed: Boolean = false,
        tasks: Boolean = false,
        collections: Boolean = false,
        spaceEvents: Boolean = false,
        paired: Boolean = false,
        sealedEvents: Long = 0L,
    ): Boolean = VaultRecoveryLogic.hasExistingVaultData(
        hasActiveCaptures = captures,
        hasTrashedCaptures = trashed,
        hasTasks = tasks,
        hasCollections = collections,
        hasSpaceEvents = spaceEvents,
        hasPairedDevices = paired,
        sealedEventCount = sealedEvents,
    )

    @Test
    fun emptyVaultHasNoData() {
        assertFalse(data())
        assertSame(RestorePlan.DirectAdopt, VaultRecoveryLogic.restorePlan(data()))
    }

    @Test
    fun eachIndividualSignalOffersMergeOrErase() {
        val signals = listOf(
            "captures" to { data(captures = true) },
            "trashed captures" to { data(trashed = true) },
            "tasks" to { data(tasks = true) },
            "collections" to { data(collections = true) },
            "space events" to { data(spaceEvents = true) },
            "paired devices" to { data(paired = true) },
            "sealed events" to { data(sealedEvents = 1L) },
        )
        for ((name, probe) in signals) {
            assertTrue("$name alone means the vault holds data", probe())
            assertSame(
                "$name alone must offer the ADR-0090 choice",
                RestorePlan.ChooseMergeOrErase,
                VaultRecoveryLogic.restorePlan(probe()),
            )
        }
    }

    @Test
    fun zeroSealedEventsAloneAreNotData() {
        assertFalse(data(sealedEvents = 0L))
    }

    // --- Rotation sequence: generate -> rewrap -> persist -> unpair. ---

    private class Rotation {
        val calls = mutableListOf<String>()
    }

    /** Runs one rotation with injected failures; the outcome or the failure
     *  is null, never both. */
    private fun runRotation(
        rotation: Rotation,
        oldKey: String?,
        failPersist: Boolean,
        failRewrapKey: String?,
    ): Pair<VaultRecoveryLogic.RotationOutcome?, VaultRecoveryLogic.RotationFailedException?> =
        runBlocking {
            try {
                VaultRecoveryLogic.executeRotation(
                    oldKey = oldKey,
                    generateKey = {
                        rotation.calls += "generate"
                        "new"
                    },
                    rewrap = { key ->
                        rotation.calls += "rewrap:$key"
                        if (key == failRewrapKey) error("rewrap failed") else 3
                    },
                    persist = { key ->
                        rotation.calls += "persist:$key"
                        if (failPersist && key == "new") error("persist failed")
                    },
                    unpairAll = {
                        rotation.calls += "unpair"
                        2
                    },
                ) to null
            } catch (e: VaultRecoveryLogic.RotationFailedException) {
                null to e
            }
        }

    @Test
    fun happyPathRunsRewrapPersistThenUnpair() {
        val rotation = Rotation()
        val (outcome, failure) = runRotation(rotation, oldKey = "old", false, null)
        assertEquals(
            listOf("generate", "rewrap:new", "persist:new", "unpair"),
            rotation.calls,
        )
        assertNull(failure)
        assertNotNull(outcome)
        assertEquals(3, outcome!!.sealedEvents)
        assertEquals(2, outcome.unpairedDevices)
    }

    @Test
    fun persistFailureReSealsTheOldKeyAndSkipsUnpair() {
        val rotation = Rotation()
        val (outcome, failure) = runRotation(rotation, oldKey = "old", true, null)
        assertEquals(
            listOf("generate", "rewrap:new", "persist:new", "rewrap:old"),
            rotation.calls,
        )
        assertNull("No paired device leaves while the key is unpersisted", outcome)
        assertNotNull(failure)
        assertTrue("The rollback put the log back on the old key", failure!!.rolledBack)
    }

    @Test
    fun persistFailureWithFailedRollbackReportsNoRollback() {
        val rotation = Rotation()
        val (outcome, failure) = runRotation(rotation, oldKey = "old", true, "old")
        assertEquals(
            listOf("generate", "rewrap:new", "persist:new", "rewrap:old"),
            rotation.calls,
        )
        assertNull(outcome)
        assertFalse(failure!!.rolledBack)
    }

    @Test
    fun persistFailureWithoutAnOldKeyCannotRollBack() {
        val rotation = Rotation()
        val (outcome, failure) = runRotation(rotation, oldKey = null, true, null)
        assertEquals(listOf("generate", "rewrap:new", "persist:new"), rotation.calls)
        assertNull(outcome)
        assertFalse("No old key means nothing to re-seal back to", failure!!.rolledBack)
    }

    @Test
    fun rewrapFailureNeverPersistsOrUnpairs() {
        val rotation = Rotation()
        val (outcome, failure) = runRotation(rotation, oldKey = "old", false, "new")
        assertEquals(listOf("generate", "rewrap:new"), rotation.calls)
        assertNull(outcome)
        assertFalse("Nothing committed, so nothing rolled back", failure!!.rolledBack)
    }
}