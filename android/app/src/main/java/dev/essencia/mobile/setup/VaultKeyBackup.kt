package dev.essencia.mobile.setup

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.RecoveredVaultKeyFfi
import uniffi.essencia_core.estimatePassphraseEntropyBits
import uniffi.essencia_core.exportVaultRecoveryEnvelope
import uniffi.essencia_core.generateVaultKey
import uniffi.essencia_core.importVaultRecoveryEnvelope

/**
 * Vault-key recovery and rotation (ADR-0110 Step 2b, §6.3): one
 * "Vault key backup" group on Settings > Sync plus the fresh-install
 * onboarding restore entry. Three user-initiated foreground flows:
 *
 * - **Export** — passphrase + confirm sheet with the live core entropy
 *   meter, then one `.essencia-key` file through SAF CreateDocument.
 * - **Restore** — SAF OpenDocument, passphrase sheet, core import; an
 *   empty vault adopts the key directly, a vault with data offers the
 *   ADR-0090 merge-or-erase choice (import never replaces silently,
 *   §5.5).
 * - **Rotate** — two-step destructive confirmation carrying the honest
 *   caveat (§5.3), a fresh key, `rewrapVault`, persisted identity, and
 *   every paired device removed (they must pair again).
 *
 * Hard invariants honored here: no key material (plaintext or ESSAKEY1)
 * ever enters `backup.json`, a log line, a toast body, or the clipboard
 * (§5.1); the passphrase is dropped from state the moment it is handed
 * off (§5.2); every core call runs on Dispatchers.IO; all errors are
 * the core's secret-free text plus a next action, rendered copyable.
 */

/**
 * Pure vault-key recovery rules (ADR-0110 §5): the export passphrase
 * floor, the restore-adoption plan, and the rotation state machine.
 * JVM-testable — no Android runtime, no FFI, no disk. The core re-checks
 * the floor authoritatively at seal time; these gates block weak input
 * in the sheet before the call (invariant 2).
 */
object VaultRecoveryLogic {

    /** Mirrors the core's `MIN_PASSPHRASE_CHARS` (ADR-0110 §5.2). */
    const val MIN_PASSPHRASE_CHARS = 12

    /** Mirrors the core's `MIN_ENTROPY_BITS` (ADR-0110 §5.2). */
    const val MIN_ENTROPY_BITS = 60

    /** The one file an export writes (ADR-0110 §3). */
    const val ENVELOPE_FILE_NAME = ".essencia-key"

    /** Why the export sheet blocks its Execute action. */
    enum class ExportGate { Ready, TooShort, TooWeak }

    /**
     * Unicode scalar count — matches the core's `chars().count()`, not
     * the UTF-16 length (an emoji pair is one character).
     */
    fun passphraseCharCount(passphrase: String): Int =
        passphrase.codePointCount(0, passphrase.length)

    /** Export gate: the character floor first (core order), then the
     *  live entropy estimate from the core meter. */
    fun exportGate(passphrase: String, entropyBits: Int): ExportGate {
        if (passphraseCharCount(passphrase) < MIN_PASSPHRASE_CHARS) {
            return ExportGate.TooShort
        }
        if (entropyBits < MIN_ENTROPY_BITS) {
            return ExportGate.TooWeak
        }
        return ExportGate.Ready
    }

    /** ADR-0110 §5.5 + ADR-0090: an empty vault adopts the restored key
     *  directly; a vault with data offers the explicit merge-or-erase
     *  choice — import never silently replaces a live vault key. */
    sealed interface RestorePlan {
        data object DirectAdopt : RestorePlan
        data object ChooseMergeOrErase : RestorePlan
    }

    fun restorePlan(vaultHasData: Boolean): RestorePlan =
        if (vaultHasData) {
            RestorePlan.ChooseMergeOrErase
        } else {
            RestorePlan.DirectAdopt
        }

    /**
     * Every local signal that means this vault holds something (ADR-0110
     * §5.5). Trash rows, tasks, collections, space events, paired devices,
     * and sealed sync events each count: adopting over any of them would
     * silently strand that data under a key the user cannot reach. Callers
     * read each list with a 1-row limit, so the check never loads content.
     */
    fun hasExistingVaultData(
        hasActiveCaptures: Boolean,
        hasTrashedCaptures: Boolean,
        hasTasks: Boolean,
        hasCollections: Boolean,
        hasSpaceEvents: Boolean,
        hasPairedDevices: Boolean,
        sealedEventCount: Long,
    ): Boolean =
        hasActiveCaptures || hasTrashedCaptures || hasTasks || hasCollections ||
            hasSpaceEvents || hasPairedDevices || sealedEventCount > 0L

    /** Rotation sheet states: the caveat is always shown before the
     *  destructive confirm (invariant 3); retry re-enters Running
     *  without re-reading the caveat (it stays on screen). */
    enum class RotationStep { Caveat, Armed, Running, Done, Failed }

    /** User/engine events driving [rotateStep]. */
    enum class RotateEvent { Continue, Cancel, Rotate, Succeeded, Failed }

    fun rotateStep(current: RotationStep, event: RotateEvent): RotationStep =
        when (current) {
            RotationStep.Caveat -> when (event) {
                RotateEvent.Continue -> RotationStep.Armed
                else -> current
            }
            RotationStep.Armed -> when (event) {
                RotateEvent.Rotate -> RotationStep.Running
                RotateEvent.Cancel -> RotationStep.Caveat
                else -> current
            }
            RotationStep.Running -> when (event) {
                RotateEvent.Succeeded -> RotationStep.Done
                RotateEvent.Failed -> RotationStep.Failed
                else -> current
            }
            // Cancel from a terminal step only closes the sheet; the
            // flow's reset effect restores Caveat on the next open.
            RotationStep.Done -> when (event) {
                RotateEvent.Cancel -> RotationStep.Caveat
                else -> current
            }
            RotationStep.Failed -> when (event) {
                RotateEvent.Rotate -> RotationStep.Running
                RotateEvent.Cancel -> RotationStep.Caveat
                else -> current
            }
        }

    /** Counts from a finished rotation: re-sealed events and unpaired peers. */
    data class RotationOutcome(val sealedEvents: Int, val unpairedDevices: Int)

    /**
     * A rotation step failed. [rolledBack] tells the caller how much of the
     * log moved: `true` means the old key re-sealed it again, so captures stay
     * readable; `false` after a re-seal means the log seals under a new key the
     * identity store never took, and the user must not restart the app.
     */
    class RotationFailedException(
        cause: Throwable,
        val rolledBack: Boolean,
    ) : Exception("vault key rotation failed", cause)

    /**
     * The one rotation sequence (ADR-0110 §6.3, invariant 3): generate, then
     * re-seal, then persist, then unpair. Persist runs before unpairing, so a
     * persist failure never strips the paired devices; a persist failure after
     * the re-seal re-seals back to [oldKey] on a best-effort basis and never
     * reports success. Cancellation always propagates.
     */
    suspend fun executeRotation(
        oldKey: String?,
        /** Suspending so the caller keeps key generation off the main thread. */
        generateKey: suspend () -> String,
        rewrap: suspend (String) -> Int,
        persist: suspend (String) -> Unit,
        unpairAll: suspend () -> Int,
    ): RotationOutcome {
        val newKey = generateKey()
        val sealedEvents = try {
            rewrap(newKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing committed: the log still seals under the old key.
            throw RotationFailedException(e, rolledBack = false)
        }
        try {
            persist(newKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val rolledBack = oldKey != null && runCatching { rewrap(oldKey) }.isSuccess
            throw RotationFailedException(e, rolledBack)
        }
        return RotationOutcome(sealedEvents, unpairAll())
    }
}

/**
 * Scaffold-owned vault-key operations (ADR-0110 §6.3): the recovery
 * sheets call these; the scaffold backs them with `WorkspaceSession`
 * (adopt reopen with or without the local wipe, in-place persist). Key
 * material stays in memory only — the callbacks read it at the moment
 * of use and hand it to IO; nothing here logs, toasts, or copies it.
 */
class VaultKeyActions(
    val vaultKeyBase64: () -> String?,
    val adoptVault: (newVaultBase64: String, wipeLocalData: Boolean) -> Unit,
    /** Suspending on purpose: the rotate and merge flows await the identity
     *  write so a failed persist rolls the re-seal back (ADR-0110 §6.3). */
    val persistVaultKey: suspend (newVaultBase64: String) -> Unit,
)

/**
 * SAF file IO for the one `.essencia-key` file (ADR-0110 §3). Call from
 * Dispatchers.IO — document reads and writes block. The envelope text is
 * sealed key material: it goes straight to the chosen document and is
 * never logged, toasted, or copied (invariant 1).
 */
object VaultKeyFileIO {

    fun writeEnvelope(context: Context, uri: Uri, envelopeText: String) {
        val stream = context.contentResolver.openOutputStream(uri)
            ?: error("could not write the recovery file")
        stream.use { it.write(envelopeText.toByteArray(Charsets.UTF_8)) }
    }

    fun readEnvelope(context: Context, uri: Uri): String =
        context.contentResolver.openInputStream(uri)
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: error("could not read that file")
}

/**
 * Export flow (ADR-0110 §6.3): passphrase + confirm sheet with the live
 * core entropy meter, then SAF CreateDocument writes the sealed
 * `.essencia-key`. The sheet's one Execute action is "Export recovery
 * key"; the picker and the seal/write run off the main thread.
 */
@Composable
internal fun VaultKeyExportFlow(
    vaultActions: VaultKeyActions,
    deviceId: String?,
    active: Boolean,
    onClose: () -> Unit,
    onBusyChange: (Boolean) -> Unit,
    onNotice: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var passphrase by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var bits by remember { mutableIntStateOf(0) }
    // Handoff to the picker callback: set when Export is tapped, then
    // cleared by the callback. Survives the sheet close on purpose.
    var pendingPassphrase by remember { mutableStateOf<String?>(null) }
    var sealing by remember { mutableStateOf(false) }

    // Close: wipe the drafts so the next open starts blank. The pending
    // handoff and the sealing flag are owned by the picker callback.
    LaunchedEffect(active) {
        if (!active) {
            passphrase = ""
            confirm = ""
            bits = 0
        }
    }
    LaunchedEffect(sealing) { onBusyChange(sealing) }

    // Live entropy estimate (invariant 2): the core estimator runs off
    // the main thread; the bits state updates on the main thread.
    LaunchedEffect(active, passphrase) {
        if (!active) return@LaunchedEffect
        bits = withContext(Dispatchers.IO) {
            estimatePassphraseEntropyBits(passphrase).toInt()
        }
    }

    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val sealedPassphrase = pendingPassphrase
        pendingPassphrase = null
        if (uri == null || sealedPassphrase == null) {
            return@rememberLauncherForActivityResult
        }
        val vaultKey = vaultActions.vaultKeyBase64()
        val id = deviceId
        if (vaultKey == null || id == null) {
            onError("Export failed. The vault key is unavailable. Try again.")
            return@rememberLauncherForActivityResult
        }
        sealing = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val envelopeText =
                        exportVaultRecoveryEnvelope(sealedPassphrase, vaultKey, id)
                    VaultKeyFileIO.writeEnvelope(context, uri, envelopeText)
                }
                onNotice("Recovery key saved. Keep the file safe.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(
                    "Export failed. " + WorkspaceBackup.formatError(e, "unknown error") +
                        " Check the passphrase and the save location, then try again.",
                )
            } finally {
                sealing = false
            }
        }
    }

    if (!active) return
    val gate = VaultRecoveryLogic.exportGate(passphrase, bits)
    val passphrasesMatch = passphrase == confirm
    val canExport = gate == VaultRecoveryLogic.ExportGate.Ready &&
        passphrasesMatch && !sealing
    EssenciaModalSheet(onDismiss = onClose) {
        ColumnScrollableSheet {
            SettingsCardTitle("Export recovery key")
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            SettingsCardDescription(
                "Seal this vault key behind a passphrase. Save the file in a " +
                    "safe place. Essencia cannot recover the file for you.",
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                placeholder = "Passphrase",
                singleLine = true,
                enabled = !sealing,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (passphrase.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                // Live meter: tabular mono bits, red under the 60-bit floor.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "$bits bits",
                        color = if (bits < VaultRecoveryLogic.MIN_ENTROPY_BITS) {
                            colors.error
                        } else {
                            colors.textSecondary
                        },
                        fontSize = EssenciaTypeSizes.small,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    Text(
                        text = "Minimum 60 bits.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        maxLines = 1,
                    )
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaTextField(
                value = confirm,
                onValueChange = { confirm = it },
                placeholder = "Confirm passphrase",
                singleLine = true,
                enabled = !sealing,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (confirm.isNotEmpty() && !passphrasesMatch) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    text = "Passphrases do not match.",
                    color = colors.error,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            // Root button-pair rule: equal-weight actions, md apart.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                AdwButton(
                    label = "Cancel",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Ghost,
                    enabled = !sealing,
                    onClick = onClose,
                )
                AdwButton(
                    label = "Export recovery key",
                    modifier = Modifier.weight(1f),
                    variant = EssenciaButtonVariant.Execute,
                    enabled = canExport,
                    onClick = {
                        pendingPassphrase = passphrase
                        onClose()
                        exportPicker.launch(VaultRecoveryLogic.ENVELOPE_FILE_NAME)
                    },
                )
            }
        }
    }
}

/**
 * Restore flow (ADR-0110 §6.3 + §5.5): SAF OpenDocument reads the one
 * `.essencia-key` file, the passphrase sheet runs the core import, and
 * the adoption follows [VaultRecoveryLogic.restorePlan] — direct adopt
 * on an empty vault (fresh-install path), the ADR-0090 merge-or-erase
 * choice on a vault with data. A generation counter discards results
 * that land after the sheet closed.
 */
@Composable
internal fun VaultKeyRestoreFlow(
    core: CoreHandle,
    vaultActions: VaultKeyActions,
    active: Boolean,
    onClose: () -> Unit,
    onBusyChange: (Boolean) -> Unit,
    onNotice: (String) -> Unit,
    onError: (String) -> Unit,
    onRestored: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Bumped on every close: in-flight results check it before touching
    // state, so a dismissed sheet never resurrects behind the user.
    var generation by remember { mutableIntStateOf(0) }
    var passphrase by remember { mutableStateOf("") }
    var envelope by remember { mutableStateOf<String?>(null) }
    var showPassphraseSheet by remember { mutableStateOf(false) }
    var readingFile by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }
    var recovered by remember { mutableStateOf<RecoveredVaultKeyFfi?>(null) }
    var showChoiceSheet by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        readingFile = true
        importError = null
        scope.launch {
            val startedGeneration = generation
            try {
                val text = withContext(Dispatchers.IO) {
                    VaultKeyFileIO.readEnvelope(context, uri)
                }
                if (generation != startedGeneration) return@launch
                envelope = text
                showPassphraseSheet = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == startedGeneration) {
                    onError("Could not read that file. Pick the recovery file again.")
                }
            } finally {
                readingFile = false
            }
        }
    }

    LaunchedEffect(active) {
        if (!active) {
            generation++
            passphrase = ""
            envelope = null
            showPassphraseSheet = false
            readingFile = false
            importing = false
            applying = false
            importError = null
            recovered = null
            showChoiceSheet = false
        } else {
            filePicker.launch(arrayOf("*/*"))
        }
    }
    LaunchedEffect(readingFile, importing, applying) {
        onBusyChange(readingFile || importing || applying)
    }

    fun submitPassphrase() {
        val text = envelope ?: return
        val submitted = passphrase
        // Drop the draft the moment it is handed off (invariant 2).
        passphrase = ""
        importing = true
        importError = null
        scope.launch {
            val startedGeneration = generation
            try {
                val result = withContext(Dispatchers.IO) {
                    val imported = importVaultRecoveryEnvelope(text, submitted)
                    // Every data class counts (ADR-0110 §5.5): trash rows,
                    // tasks, collections, space events, peers, and sealed
                    // events all stop a silent adopt.
                    val hasLocalData = VaultRecoveryLogic.hasExistingVaultData(
                        hasActiveCaptures = core.listCaptures(1u).isNotEmpty(),
                        hasTrashedCaptures = core.listTrashedCaptures(1u).isNotEmpty(),
                        hasTasks = core.listTasks(1u).isNotEmpty(),
                        hasCollections = core.listCollections(1u).isNotEmpty(),
                        hasSpaceEvents = core.listSpaceEvents(1u).isNotEmpty(),
                        hasPairedDevices = core.pairedDevices().isNotEmpty(),
                        sealedEventCount = core.sealedEventCount().toLong(),
                    )
                    imported to hasLocalData
                }
                if (generation != startedGeneration) return@launch
                recovered = result.first
                if (VaultRecoveryLogic.restorePlan(result.second) ==
                    VaultRecoveryLogic.RestorePlan.DirectAdopt
                ) {
                    // Empty vault: adopt directly, then re-pair (§5.5).
                    vaultActions.adoptVault(result.first.vaultKeyBase64, false)
                    onNotice("Vault key restored. Pair a device to sync.")
                    onRestored()
                    onClose()
                } else {
                    // Vault with data: the explicit ADR-0090 choice.
                    showPassphraseSheet = false
                    showChoiceSheet = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == startedGeneration) {
                    importError = "Restore failed. " +
                        WorkspaceBackup.formatError(e, "unknown error") +
                        " Check the file and passphrase, then try again."
                }
            } finally {
                importing = false
            }
        }
    }

    fun eraseAndAdopt() {
        val key = recovered?.vaultKeyBase64 ?: return
        applying = true
        scope.launch {
            try {
                vaultActions.adoptVault(key, true)
                onNotice("Vault key restored. Pair a device to sync.")
                onRestored()
                onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                importError = "Restore failed. " +
                    WorkspaceBackup.formatError(e, "unknown error") +
                    " Try again."
            } finally {
                applying = false
            }
        }
    }

    fun mergeAndAdopt() {
        val key = recovered?.vaultKeyBase64 ?: return
        val oldKey = vaultActions.vaultKeyBase64()
        applying = true
        scope.launch {
            val startedGeneration = generation
            var sealed = 0
            try {
                // The re-seal and the identity write commit together: both run
                // under NonCancellable with no early return between them, so a
                // sheet close mid-flight cannot leave the log sealed under a
                // key the identity store never took.
                withContext(NonCancellable) {
                    sealed = withContext(Dispatchers.IO) { core.rewrapVault(key).toInt() }
                    vaultActions.persistVaultKey(key)
                }
                if (generation != startedGeneration) return@launch
                onNotice("Vault merged. $sealed events re-sealed.")
                onRestored()
                onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Best-effort: put the log back on the old key before telling
                // the user anything, then name the outcome honestly. It runs
                // under NonCancellable so a mid-flight sheet close cannot skip
                // the rollback.
                val rolledBack = oldKey != null &&
                    runCatching {
                        withContext(NonCancellable + Dispatchers.IO) {
                            core.rewrapVault(oldKey).toInt()
                        }
                    }.isSuccess
                if (generation == startedGeneration) {
                    importError = if (rolledBack) {
                        "Merge failed. " + WorkspaceBackup.formatError(e, "unknown error") +
                            " This phone is back on its old key. Try again."
                    } else {
                        "Merge failed. " + WorkspaceBackup.formatError(e, "unknown error") +
                            " Events stay sealed under a key this phone did not save. " +
                            "Do not restart the app."
                    }
                }
            } finally {
                applying = false
            }
        }
    }

    if (showPassphraseSheet && envelope != null) {
        EssenciaModalSheet(onDismiss = onClose) {
            ColumnScrollableSheet {
                SettingsCardTitle("Restore recovery key")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsCardDescription("Enter the passphrase for this file.")
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                EssenciaTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    placeholder = "Passphrase",
                    singleLine = true,
                    enabled = !importing,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                val bannerError = importError
                if (bannerError != null) {
                    EssenciaBanner(
                        message = bannerError,
                        tone = EssenciaBannerTone.Error,
                        copyText = bannerError,
                        onDismiss = { importError = null },
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    AdwButton(
                        label = "Cancel",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Ghost,
                        enabled = !importing,
                        onClick = onClose,
                    )
                    AdwButton(
                        label = if (importing) "Restoring…" else "Restore vault key",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Execute,
                        enabled = !importing && passphrase.isNotEmpty(),
                        onClick = { submitPassphrase() },
                    )
                }
            }
        }
    }
    val restored = recovered
    if (showChoiceSheet && restored != null) {
        EssenciaModalSheet(onDismiss = { if (!applying) onClose() }) {
            ColumnScrollableSheet {
                SettingsCardTitle("Use the restored key?")
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsCardDescription(
                    "Merge re-seals this phone's events under the restored key. " +
                        "Sync then combines both histories. Erase erases this " +
                        "phone and adopts the restored key.",
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                // Public pairing material only — never key material.
                Text(
                    text = "Exported device ${restored.deviceId}",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                val bannerError = importError
                if (bannerError != null) {
                    EssenciaBanner(
                        message = bannerError,
                        tone = EssenciaBannerTone.Error,
                        copyText = bannerError,
                        onDismiss = { importError = null },
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    AdwButton(
                        label = "Cancel",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Ghost,
                        enabled = !applying,
                        onClick = onClose,
                    )
                    AdwButton(
                        label = if (applying) "Applying…" else "Merge & adopt",
                        modifier = Modifier.weight(1f),
                        variant = EssenciaButtonVariant.Execute,
                        enabled = !applying,
                        onClick = { mergeAndAdopt() },
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                AdwButton(
                    label = "Erase & adopt",
                    modifier = Modifier.fillMaxWidth(),
                    variant = EssenciaButtonVariant.Destructive,
                    enabled = !applying,
                    onClick = { eraseAndAdopt() },
                )
            }
        }
    }
}

/**
 * Rotate flow (ADR-0110 §6.3, invariant 3): two-step destructive
 * confirmation carrying the honest caveat, then a fresh key,
 * `rewrapVault` on this device, the persisted identity, and every
 * paired device removed (they must pair again). The Done step offers a
 * fresh `.essencia-key` export. Result counts only — never key
 * material — render in the mono panel.
 */
@Composable
internal fun VaultKeyRotateFlow(
    core: CoreHandle,
    vaultActions: VaultKeyActions,
    active: Boolean,
    onClose: () -> Unit,
    onBusyChange: (Boolean) -> Unit,
    onRotated: () -> Unit,
    onOfferExport: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var step by remember {
        mutableStateOf(VaultRecoveryLogic.RotationStep.Caveat)
    }
    var resultText by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(active) {
        if (!active) {
            step = VaultRecoveryLogic.RotationStep.Caveat
            resultText = null
            errorText = null
        }
    }
    LaunchedEffect(step) {
        onBusyChange(step == VaultRecoveryLogic.RotationStep.Running)
    }

    fun startRotation() {
        errorText = null
        scope.launch {
            val oldKey = vaultActions.vaultKeyBase64()
            // Set once the re-seal commits, so the failure copy can say
            // honestly whether the captures still sit under the old key.
            var resealed = false
            try {
                // Committed operation: once confirmed, the re-seal, the
                // persisted identity, and the device removal land together
                // even if the sheet scope tears down mid-flight.
                val outcome = withContext(NonCancellable) {
                    VaultRecoveryLogic.executeRotation(
                        oldKey = oldKey,
                        generateKey = {
                            withContext(Dispatchers.IO) { generateVaultKey() }
                        },
                        rewrap = { newKey ->
                            val sealed = withContext(Dispatchers.IO) {
                                core.rewrapVault(newKey).toInt()
                            }
                            resealed = true
                            sealed
                        },
                        persist = { newVault -> vaultActions.persistVaultKey(newVault) },
                        unpairAll = {
                            withContext(Dispatchers.IO) {
                                var unpaired = 0
                                for (peer in core.pairedDevices()) {
                                    if (runCatching {
                                            core.removePairedDevice(peer.deviceId)
                                        }.getOrDefault(false)
                                    ) {
                                        unpaired++
                                    }
                                }
                                unpaired
                            }
                        },
                    )
                }
                resultText = "${outcome.sealedEvents} events re-sealed · " +
                    "${outcome.unpairedDevices} devices unpaired"
                step = VaultRecoveryLogic.rotateStep(
                    step,
                    VaultRecoveryLogic.RotateEvent.Succeeded,
                )
                onRotated()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A pre-commit failure or a completed rollback leaves the
                // captures on the old key. After a re-seal with no rollback the
                // log seals under a key the identity store never took: say so.
                // Anything else (key generation, the peer list) gets the plain
                // failure copy, never a safety claim.
                errorText = if (e is VaultRecoveryLogic.RotationFailedException) {
                    val capturesSafe = e.rolledBack || !resealed
                    if (capturesSafe) {
                        "Rotation failed. " + WorkspaceBackup.formatError(e, "unknown error") +
                            " Your captures are safe. Try again."
                    } else {
                        "Rotation failed. " + WorkspaceBackup.formatError(e, "unknown error") +
                            " Events stay sealed under a key this phone did not save. " +
                            "Do not restart the app. Rotate again."
                    }
                } else {
                    "Rotation failed. " + WorkspaceBackup.formatError(e, "unknown error") +
                        " Try again."
                }
                step = VaultRecoveryLogic.rotateStep(
                    step,
                    VaultRecoveryLogic.RotateEvent.Failed,
                )
            }
        }
    }

    if (!active) return
    EssenciaModalSheet(
        // The caveat sheet never closes mid-rotation: the DB re-seal and
        // the persisted identity must land together.
        onDismiss = {
            if (step != VaultRecoveryLogic.RotationStep.Running) onClose()
        },
    ) {
        ColumnScrollableSheet {
            SettingsCardTitle("Rotate vault key")
            when (step) {
                VaultRecoveryLogic.RotationStep.Caveat,
                VaultRecoveryLogic.RotationStep.Armed,
                -> {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    SettingsCardDescription(
                        "Rotation creates a new vault key. Every paired " +
                            "device stops syncing and must pair again. " +
                            "Events sealed earlier stay readable under " +
                            "the old key.",
                    )
                    val bannerError = errorText
                    if (bannerError != null) {
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        EssenciaBanner(
                            message = bannerError,
                            tone = EssenciaBannerTone.Error,
                            copyText = bannerError,
                            onDismiss = { errorText = null },
                        )
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                    ) {
                        AdwButton(
                            label = "Cancel",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = {
                                step = VaultRecoveryLogic.rotateStep(
                                    step,
                                    VaultRecoveryLogic.RotateEvent.Cancel,
                                )
                                onClose()
                            },
                        )
                        if (step == VaultRecoveryLogic.RotationStep.Armed) {
                            AdwButton(
                                label = "Rotate vault key",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Destructive,
                                onClick = {
                                    step = VaultRecoveryLogic.rotateStep(
                                        step,
                                        VaultRecoveryLogic.RotateEvent.Rotate,
                                    )
                                    startRotation()
                                },
                            )
                        } else {
                            AdwButton(
                                label = "Continue",
                                modifier = Modifier.weight(1f),
                                variant = EssenciaButtonVariant.Secondary,
                                onClick = {
                                    step = VaultRecoveryLogic.rotateStep(
                                        step,
                                        VaultRecoveryLogic.RotateEvent.Continue,
                                    )
                                },
                            )
                        }
                    }
                }
                VaultRecoveryLogic.RotationStep.Running -> {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    Text(
                        text = "Rotating…",
                        color = EssenciaTheme.colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                }
                VaultRecoveryLogic.RotationStep.Done -> {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    SettingsMonoPanel(resultText.orEmpty())
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                    ) {
                        AdwButton(
                            label = "Export recovery key",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Execute,
                            onClick = {
                                step = VaultRecoveryLogic.rotateStep(
                                    step,
                                    VaultRecoveryLogic.RotateEvent.Cancel,
                                )
                                onClose()
                                onOfferExport()
                            },
                        )
                        AdwButton(
                            label = "Close",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = onClose,
                        )
                    }
                }
                VaultRecoveryLogic.RotationStep.Failed -> {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    EssenciaBanner(
                        message = errorText ?: "Rotation failed.",
                        tone = EssenciaBannerTone.Error,
                        copyText = errorText ?: "Rotation failed.",
                        onDismiss = {
                            errorText = null
                            step = VaultRecoveryLogic.RotationStep.Caveat
                        },
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                    ) {
                        AdwButton(
                            label = "Try again",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Secondary,
                            onClick = {
                                step = VaultRecoveryLogic.rotateStep(
                                    step,
                                    VaultRecoveryLogic.RotateEvent.Rotate,
                                )
                                startRotation()
                            },
                        )
                        AdwButton(
                            label = "Close",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = onClose,
                        )
                    }
                }
            }
        }
    }
}

/** Scrollable sheet body: long caveat copy scrolls instead of clipping. */
@Composable
private fun ColumnScrollableSheet(
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        content = content,
    )
}