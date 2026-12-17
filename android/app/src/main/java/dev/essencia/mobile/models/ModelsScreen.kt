package dev.essencia.mobile.models

import android.app.Activity
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.result.IntentSenderRequest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.components.EssenciaProgressBar
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Model packs + custom imports (ADR-0008 slices 2–3), embedded in
 * Settings > Local AI (ADR-0029; extracted from the former standalone
 * Models screen): Lite mirrors the desktop Lite preset; Standard
 * upgrades the text/vision models. Downloads are checksum-verified
 * before use. When the native engine is compiled in and a text model
 * is installed, the engine check benchmarks this device and persists
 * the winning configuration (ADR-0008 §6).
 *
 * Hosts own scrolling/padding — this content is a plain column of
 * section cards so it can live inside the Settings detail scroll.
 * [onActiveConfigChange] fires whenever the active model config
 * (builtin pack or preset) switches, so hosts above can refresh
 * config-dependent UI (e.g. the Engine configuration card's
 * pack-dependent Reasoning row) immediately.
 */
@Composable
fun ModelsContent(
    transport: uniffi.essencia_mobile.TransportHandle? = null,
    onActiveConfigChange: () -> Unit = {},
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val registry = remember { ModelRegistry(context) }
    val modelsDir = remember { File(context.filesDir, "models") }
    val customDir = remember { File(modelsDir, "custom").apply { mkdirs() } }

    var refreshTick by remember { mutableStateOf(0) }
    var selectedPackId by remember { mutableStateOf(registry.selectedPackId) }
    var customs by remember { mutableStateOf(registry.customs()) }
    // Named presets + active config (ADR-0081): the single selection
    // pointer replaces loose per-task overrides.
    var presets by remember { mutableStateOf(registry.presets()) }
    var activeConfigKey by remember { mutableStateOf(registry.activeConfigKey) }
    var expandedPresets by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showPresetNameSheet by remember { mutableStateOf(false) }
    var renamingPresetId by remember { mutableStateOf<String?>(null) }
    var presetNameDraft by remember { mutableStateOf("") }
    var presetNameError by remember { mutableStateOf<String?>(null) }
    var pickerPresetId by remember { mutableStateOf<String?>(null) }
    var pickerTask by remember { mutableStateOf<ModelTask?>(null) }
    // Preset configure sheet (2026-12-14): follow-up to creating a
    // preset, and the target of incomplete presets' Configure button.
    var configuringPresetId by remember { mutableStateOf<String?>(null) }
    var pendingDeletePreset by remember { mutableStateOf<ModelPreset?>(null) }
    var pendingDeleteCustom by remember { mutableStateOf<CustomModel?>(null) }
    var pendingConsentCustom by remember { mutableStateOf<CustomModel?>(null) }
    // Pack model files delete behind a confirm (2026-12-15): the
    // per-file Delete button used to erase up to ~1.3 GB instantly.
    var pendingDeletePackModel by remember { mutableStateOf<CatalogModel?>(null) }
    var downloadingId by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableStateOf(0f) }
    var benchRunning by remember { mutableStateOf(false) }
    // Pack ingredient lists start collapsed (ADR-0031); the single
    // chevron expands both packs' models in two columns (ADR-0082).
    var packsExpanded by remember { mutableStateOf(false) }
    // Imported-file list inside the Custom models card starts
    // collapsed behind "Manage imported files" (ADR-0082).
    var showImportedFiles by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    val cancelFlag = remember { AtomicBoolean(false) }

    fun isInstalled(model: CatalogModel): Boolean {
        val file = File(modelsDir, model.fileName)
        return file.isFile && file.length() == model.sizeBytes
    }

    /**
     * Snapshot of catalog model ids present on disk right now (file
     * exists at the catalog size). The pack grid's Download/Delete
     * buttons read this snapshot — never a stale composition-time
     * guess — and it is re-probed at every existence check point:
     * engine-check completion, download completion, per-model
     * delete, pack selection, and expanding the pack box, so a
     * file removed outside the app flips its button back to
     * Download at the next check (ADR-0082 amendment). Action-time
     * decisions (usePack's missing list) still probe live.
     */
    fun probeInstalledModels(): Set<String> =
        ModelCatalog.PACKS.asSequence()
            .flatMap { it.models.asSequence() }
            .filter { isInstalled(it) }
            .map { it.id }
            .toSet()

    var installedIds by remember { mutableStateOf(probeInstalledModels()) }

    fun refreshInstalledModels() {
        installedIds = probeInstalledModels()
        // Also bump refreshTick so scopes that read existence live
        // (Active models' "(missing)" labels) recompose at the same
        // check points instead of keeping a pre-check snapshot.
        refreshTick++
    }

    /** Runs the engine check against the active config's text model. */
    fun runEngineCheck() {
        val currentTransport = transport ?: return
        if (benchRunning) return
        val path = registry.resolvedModelPath(ModelTask.TEXT) ?: return
        benchRunning = true
        // Global toast floats above the dock for the whole run
        // (2026-12-15): the disabled button alone read as "stuck".
        AppToasts.show("Running engine check…")
        scope.launch {
            // Result reports through the floating global toast
            // (2026-12-15): pinned above the dock until dismissed,
            // winner + every candidate tried; only the winner
            // summary is persisted. The inline page banner is no
            // longer used for bench outcomes (easy to scroll past).
            val report = try {
                val outcome = withContext(Dispatchers.IO) {
                    currentTransport.benchmarkTextModel(path)
                }
                registry.benchSummary = outcome.summary
                registry.benchBackend = outcome.backend.ifEmpty { null }
                registry.benchThreads = outcome.threads.toInt()
                outcome.summary +
                    outcome.candidates.takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty()
            } catch (e: Exception) {
                e.message ?: "engine check failed"
            }
            benchRunning = false
            AppToasts.show(report)
            refreshInstalledModels()
            refreshTick++
        }
    }

    /**
     * Bench automatically when a configuration without one becomes
     * active (ADR-0081): calibrated threads belong to a config, and
     * reusing another model's bench would silently mis-size the
     * engine. No-op without transport or an installed text model.
     */
    fun maybeAutoBench() {
        if (benchRunning) return
        if (registry.benchSummary != null) return
        if (registry.resolvedModelPath(ModelTask.TEXT) == null) return
        runEngineCheck()
    }

    /** Display name for a preset slot ref, or "Not set". */
    fun presetSlotName(ref: String?): String {
        if (ref == null) return "Not set"
        return if (ref.startsWith("custom:")) {
            val fileName = ref.removePrefix("custom:")
            customs.firstOrNull { it.fileName == fileName }?.displayName ?: ref
        } else {
            ModelCatalog.modelById(ref)?.displayName ?: ref
        }
    }

    fun presetSlotMissing(ref: String?): Boolean {
        if (ref == null) return false
        return if (ref.startsWith("custom:")) {
            !File(customDir, ref.removePrefix("custom:")).isFile
        } else {
            val model = ModelCatalog.modelById(ref) ?: return true
            !isInstalled(model)
        }
    }

    fun presetSizeBytes(preset: ModelPreset): Long =
        ModelTask.entries.sumOf { task ->
            when (val ref = preset.refFor(task)) {
                null -> 0L
                else -> if (ref.startsWith("custom:")) {
                    customs.firstOrNull {
                        ModelRegistry.customRef(it.fileName) == ref
                    }?.sizeBytes ?: 0L
                } else {
                    ModelCatalog.modelById(ref)?.sizeBytes ?: 0L
                }
            }
        }

    /** "In: Big (text), Quiet (speech)" — or "Not in any preset". */
    fun usedByLine(custom: CustomModel): String {
        val ref = ModelRegistry.customRef(custom.fileName)
        val hits = presets.flatMap { preset ->
            ModelTask.entries.mapNotNull { task ->
                if (preset.refFor(task) == ref) {
                    "${preset.name} (${task.name.lowercase()})"
                } else {
                    null
                }
            }
        }
        return if (hits.isEmpty()) "Not in any preset" else "In: ${hits.joinToString(", ")}"
    }

    /**
     * Downloads [queue] sequentially in one foreground coroutine
     * (ADR-0032): one model at a time so progress/cancel stay honest,
     * the free-space guard runs before each file, and a failure or
     * cancel stops the rest of the queue. [completionMessage] is
     * shown when the whole queue lands; null falls back to the last
     * model's installed message (single-model downloads).
     */
    fun startDownloads(queue: List<CatalogModel>, completionMessage: String?) {
        if (downloadingId != null || queue.isEmpty()) return
        cancelFlag.set(false)
        downloadingId = queue.first().id
        downloadProgress = 0f
        scope.launch {
            var completedAll = true
            try {
                for (model in queue) {
                    if (cancelFlag.get()) {
                        message = "Download cancelled."
                        messageIsError = false
                        completedAll = false
                        break
                    }
                    // Free-space guard (reference pattern): refuse
                    // before any bytes move when the file cannot fit,
                    // with margin (less any resumed .part bytes).
                    val needed = model.sizeBytes -
                        File(modelsDir, model.fileName + ".part").length()
                    if (modelsDir.usableSpace < needed + 50_000_000L) {
                        message = "Not enough free space on this phone " +
                            "for ${model.displayName}."
                        messageIsError = true
                        completedAll = false
                        break
                    }
                    downloadingId = model.id
                    downloadProgress = 0f
                    withContext(Dispatchers.IO) {
                        ModelDownloader.download(
                            url = model.downloadUrl,
                            dest = File(modelsDir, model.fileName),
                            expectedSha256 = model.sha256,
                            expectedSizeBytes = model.sizeBytes,
                            isCancelled = { cancelFlag.get() },
                            onProgress = { downloaded, total ->
                                if (total > 0) {
                                    downloadProgress =
                                        (downloaded.toFloat() / total.toFloat())
                                            .coerceIn(0f, 1f)
                                }
                            },
                        )
                    }
                    refreshTick++
                }
                if (completedAll) {
                    message = completionMessage
                        ?: "Installed ${queue.last().displayName}."
                    messageIsError = false
                    if (completionMessage != null) maybeAutoBench()
                }
            } catch (e: CancellationException) {
                message = "Download cancelled."
                messageIsError = false
            } catch (e: Exception) {
                message = e.message ?: "download failed"
                messageIsError = true
            } finally {
                downloadingId = null
                refreshInstalledModels()
                refreshTick++
            }
        }
    }

    fun startDownload(model: CatalogModel) {
        startDownloads(listOf(model), null)
    }

    /**
     * "Use this pack" (ADR-0032, replacing the separate select +
     * Download-missing actions): select the pack, then automatically
     * download whatever ingredient models the app does not already
     * detect as installed. Expand first so the progress is visible
     * where it happens.
     */
    fun usePack(pack: ModelPack) {
        registry.selectedPackId = pack.id
        selectedPackId = pack.id
        activeConfigKey = registry.activeConfigKey
        onActiveConfigChange()
        val missing = pack.models.filter { !isInstalled(it) }
        if (missing.isNotEmpty()) {
            packsExpanded = true
            startDownloads(missing, "${pack.displayName} pack is ready.")
        } else {
            maybeAutoBench()
        }
        refreshInstalledModels()
        refreshTick++
    }

    // Two-tier custom removal (2026-12-15): Remove from app deletes
    // only the app-private copy (+ unregisters, clears slots);
    // Delete from phone also deletes the Downloads original via
    // MediaStore (direct delete, else the system consent dialog).
    fun removeCustomFromApp(custom: CustomModel, doneMessage: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                File(customDir, custom.fileName).delete()
            }
            registry.removeCustom(custom.fileName)
            customs = registry.customs()
            presets = registry.presets()
            activeConfigKey = registry.activeConfigKey
            pendingDeleteCustom = null
            pendingConsentCustom = null
            refreshTick++
            message = doneMessage
            messageIsError = false
        }
    }

    val deleteConsentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val custom = pendingConsentCustom
        pendingConsentCustom = null
        if (custom != null) {
            val granted = result.resultCode == Activity.RESULT_OK
            removeCustomFromApp(
                custom,
                if (granted) {
                    "Deleted ${custom.displayName} from this phone."
                } else {
                    "Removed ${custom.displayName} from Essencia. Download kept."
                },
            )
        } else {
            pendingDeleteCustom = null
        }
    }

    fun requestDeleteFromPhone(custom: CustomModel) {
        scope.launch {
            val uri = withContext(Dispatchers.IO) { findDownloadCopy(context, custom) }
            if (uri == null) {
                removeCustomFromApp(custom, "Deleted ${custom.displayName} from this phone.")
                return@launch
            }
            try {
                val deleted = withContext(Dispatchers.IO) {
                    context.contentResolver.delete(uri, null, null) > 0
                }
                removeCustomFromApp(
                    custom,
                    if (deleted) {
                        "Deleted ${custom.displayName} from this phone."
                    } else {
                        "Removed ${custom.displayName} from Essencia. Download kept."
                    },
                )
            } catch (e: SecurityException) {
                pendingConsentCustom = custom
                val request = MediaStore.createDeleteRequest(
                    context.contentResolver,
                    listOf(uri),
                )
                deleteConsentLauncher.launch(
                    IntentSenderRequest.Builder(request.intentSender).build(),
                )
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            var createdTarget: File? = null
            try {
                val imported = withContext(Dispatchers.IO) {
                    val displayName = queryDisplayName(context, uri) ?: "model"
                    var fileName = ModelImport.safeFileName(displayName)
                    var target = File(customDir, fileName)
                    var counter = 2
                    while (target.exists()) {
                        fileName = "model-$counter-${ModelImport.safeFileName(displayName)}"
                        target = File(customDir, fileName)
                        counter++
                    }
                    createdTarget = target
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw ModelDownloadException("could not open selected file")
                    input.use { stream -> target.outputStream().use { stream.copyTo(it) } }
                    val header = target.inputStream().use { stream ->
                        // 16 MiB window: magic check needs 4 bytes, the
                        // GGUF text/projector probe needs the header
                        // (metadata + tensor names).
                        val bytes = ByteArray(16 * 1024 * 1024)
                        var offset = 0
                        while (offset < bytes.size) {
                            val read = stream.read(bytes, offset, bytes.size - offset)
                            if (read < 0) break
                            offset += read
                        }
                        bytes.copyOf(offset)
                    }
                    val kind = ModelImport.detectKind(header)?.let { detected ->
                        if (detected == CustomModelKind.GGUF) {
                            ModelImport.classifyGguf(header, fileName)
                        } else {
                            detected
                        }
                    }
                    if (kind == null) {
                        target.delete()
                        throw ModelDownloadException(
                            "Not a GGUF or whisper.cpp model file.",
                        )
                    }
                    CustomModel(
                        displayName = displayName,
                        fileName = fileName,
                        kind = kind,
                        sizeBytes = target.length(),
                    )
                }
                registry.addCustom(imported)
                customs = registry.customs()
                refreshTick++
                message = "Imported ${imported.displayName}."
                messageIsError = false
            } catch (e: CancellationException) {
                createdTarget?.delete()
                throw e
            } catch (e: Exception) {
                createdTarget?.delete()
                message = e.message ?: "import failed"
                messageIsError = true
            }
        }
    }

    // Local AI density rhythm (ADR-0083): page cards pad at md,
    // inter-card gaps are md, divider-separated groups use
    // sm + hairline + sm, header->action and meta->control gaps
    // are smd, title->description stays xs. No lg/xl vertical
    // spacing on this page; global EssenciaSpacing unchanged.
    Column(modifier = Modifier.fillMaxWidth()) {
        // Read refreshTick so install/delete changes recompose this content.
        @Suppress("UNUSED_EXPRESSION")
        refreshTick

        // Engine check (ADR-0008 §6): benchmarks the installed text
        // model on this device and persists the winner.
        EssenciaCard(padding = EssenciaSpacing.md) {
            ModelsCardTitle("Engine check")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Benchmarks the installed text model on this phone and " +
                    "keeps the fastest correct settings.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            val benchSummary = registry.benchSummary
            if (benchSummary != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(EssenciaRadius.small))
                        .background(colors.surfaceRaised)
                        .padding(EssenciaSpacing.smd),
                ) {
                    Text(
                        benchSummary,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                }
            } else {
                Text(
                    "Not run yet for this configuration. It runs " +
                        "automatically when you switch configurations, " +
                        "or run it now.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                // Constant label (essencia-design-eng): busy = disabled
                // + the bench panel state below, never a text swap.
                label = "Run engine check",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                enabled = transport != null && !benchRunning &&
                    registry.resolvedModelPath(ModelTask.TEXT) != null,
                onClick = { runEngineCheck() },
            )
        }

        // Floating global toast (2026-12-15): every Models message
        // (import results, errors) reports above the dock, pinned
        // until dismissed; dismissing clears the message state.
        LaunchedEffect(message) {
            message?.let { msg ->
                AppToasts.show(msg) { message = null }
            }
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))

        // Active model per task (ADR-0031): stacked rows — mono task
        // label over the resolved model's human display name, full
        // width. (Side-by-side label/value squeezed long ids into
        // uneven, truncated columns.)
        EssenciaCard(padding = EssenciaSpacing.md) {
            ModelsCardTitle("Active models")
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            ModelTask.entries.forEachIndexed { index, task ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
                val missing = registry.isSlotMissing(task)
                val resolvedName = registry.resolvedModelName(task) ?: "None"
                EssenciaSectionLabel(task.name)
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    if (missing) "$resolvedName (missing)" else resolvedName,
                    color = if (missing) colors.textMuted else colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Named presets (ADR-0081): a preset is one chosen model per
        // task. Slots start empty; the picker lists installed files.
        // Section separation (2026-12-14): generous lg above the
        // label (away from Active models), tight sm below it to
        // the first card; md only between preset cards.
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("MODEL PRESETS")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        presets.forEachIndexed { presetIndex, preset ->
            if (presetIndex > 0) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            }
            EssenciaCard(padding = EssenciaSpacing.md) {
                val presetExpanded = preset.id in expandedPresets
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        preset.name,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        formatModelSize(presetSizeBytes(preset)),
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                    )
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = if (presetExpanded) {
                                    "Hide models in ${preset.name} preset"
                                } else {
                                    "Show models in ${preset.name} preset"
                                }
                            }
                            .clickable {
                                expandedPresets = if (presetExpanded) {
                                    expandedPresets - preset.id
                                } else {
                                    expandedPresets + preset.id
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(
                                dev.essencia.mobile.R.drawable.ic_chevron_down,
                            ),
                            contentDescription = null,
                            tint = colors.textMuted,
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer {
                                    rotationZ = if (presetExpanded) 180f else 0f
                                },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                if (registry.isPresetActive(preset.id)) {
                    EssenciaButton(
                        label = "Active preset",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = false,
                        onClick = {},
                    )
                } else if (ModelTask.entries.any { task ->
                        val ref = preset.refFor(task)
                        ref == null || presetSlotMissing(ref)
                    }) {
                    // Incomplete presets cannot activate (2026-12-14):
                    // unset or missing parts route to configuration.
                    EssenciaButton(
                        label = "Configure this preset",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Secondary,
                        onClick = { configuringPresetId = preset.id },
                    )
                } else {
                    EssenciaButton(
                        label = "Use this preset",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Primary,
                        onClick = {
                            registry.activatePreset(preset.id)
                            activeConfigKey = registry.activeConfigKey
                            onActiveConfigChange()
                            refreshTick++
                            maybeAutoBench()
                        },
                    )
                }
                if (presetExpanded) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    ModelTask.entries.forEachIndexed { index, task ->
                        if (index > 0) {
                            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                        }
                        val ref = preset.refFor(task)
                        val missing = presetSlotMissing(ref)
                        EssenciaSectionLabel(task.name)
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (missing) {
                                        "${presetSlotName(ref)} (missing)"
                                    } else {
                                        presetSlotName(ref)
                                    },
                                    color = if (missing) {
                                        colors.textMuted
                                    } else {
                                        colors.textPrimary
                                    },
                                    fontSize = EssenciaTypeSizes.body,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (task == ModelTask.VISION && ref != null) {
                                    Text(
                                        "Must match the text model",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.caption,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            EssenciaButton(
                                label = "Change",
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = {
                                    pickerPresetId = preset.id
                                    pickerTask = task
                                },
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                    ) {
                        EssenciaButton(
                            modifier = Modifier.weight(1f),
                            label = "Rename",
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = {
                                renamingPresetId = preset.id
                                presetNameDraft = preset.name
                                presetNameError = null
                                showPresetNameSheet = true
                            },
                        )
                        EssenciaButton(
                            modifier = Modifier.weight(1f),
                            label = "Delete",
                            variant = EssenciaButtonVariant.Destructive,
                            onClick = { pendingDeletePreset = preset },
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Text(
            "Downloaded only when you ask. Text, transcription, and vision " +
                "run locally — nothing is uploaded.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        // Lite + Standard share one box (ADR-0082, replacing the
        // per-pack cards of ADR-0031): one header with a single
        // chevron, the two pack actions side by side, and — expanded
        // — both packs' ingredient models in two columns
        // (Lite | Standard). Tighter pack box (ADR-0036): md padding,
        // not the lg detail-card air — collapsed packs stay small.
        EssenciaCard(padding = EssenciaSpacing.md) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Model packs",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                // The single expand/collapse toggle (ADR-0031/0082):
                // packs start collapsed so the card stays small.
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = if (packsExpanded) {
                                "Hide models in Lite and Standard packs"
                            } else {
                                "Show models in Lite and Standard packs"
                            }
                        }
                        .clickable {
                            packsExpanded = !packsExpanded
                            if (packsExpanded) refreshInstalledModels()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(
                            dev.essencia.mobile.R.drawable.ic_chevron_down,
                        ),
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier
                            .size(24.dp)
                            .graphicsLayer {
                                rotationZ = if (packsExpanded) 180f else 0f
                            },
                    )
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            // Two pack actions side by side (ADR-0082): the pack name
            // rides in the label because each button only owns half
            // the row. Selecting auto-downloads missing ingredients
            // (ADR-0032); the selected pack shows greyed-out and
            // unclickable in its slot (ADR-0031).
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                ModelCatalog.PACKS.forEach { pack ->
                    if (registry.isPackActive(pack.id)) {
                        EssenciaButton(
                            label = "${pack.displayName} selected",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Secondary,
                            enabled = false,
                            onClick = {},
                        )
                    } else {
                        EssenciaButton(
                            label = "Use ${pack.displayName}",
                            modifier = Modifier.weight(1f),
                            variant = EssenciaButtonVariant.Primary,
                            enabled = downloadingId == null,
                            onClick = { usePack(pack) },
                        )
                    }
                }
            }

            if (packsExpanded) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                // Ingredient models as aligned grid rows (ADR-0082
                // amendment): both packs share the task order
                // (text, vision, speech), so each model slot renders
                // as ONE row-group with a name row, two meta rows,
                // and a single action row — the Download/Delete
                // buttons therefore line up across the Lite |
                // Standard columns instead of staggering with each
                // column's text height. Installed state comes from
                // the disk-probe snapshot (refreshInstalledModels),
                // re-checked at engine-check completion; a missing
                // file flips its cell back to Download, and an
                // installed one shows Delete alone — no separate
                // "Installed" label.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                ) {
                    ModelCatalog.PACKS.forEach { pack ->
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                pack.displayName,
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                            Text(
                                formatModelSize(pack.totalSizeBytes),
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                ModelCatalog.PACKS.first().models.indices.forEach { modelIndex ->
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                    ) {
                        ModelCatalog.PACKS.forEach { pack ->
                            val model = pack.models[modelIndex]
                            Text(
                                model.displayName,
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                    ) {
                        ModelCatalog.PACKS.forEach { pack ->
                            val model = pack.models[modelIndex]
                            Text(
                                "${model.task.name} · ${formatModelSize(model.sizeBytes)}",
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                    ) {
                        ModelCatalog.PACKS.forEach { pack ->
                            val model = pack.models[modelIndex]
                            Text(
                                model.licenseLabel,
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
                    ) {
                        ModelCatalog.PACKS.forEach { pack ->
                            val model = pack.models[modelIndex]
                            val installed = model.id in installedIds
                            val isDownloading = downloadingId == model.id
                            when {
                                isDownloading -> {
                                    // One downloading signal only
                                    // (2026-12-15): progress hairline +
                                    // percentage + Cancel — no yellow
                                    // DOWNLOADING pill on top.
                                    Column(modifier = Modifier.weight(1f)) {
                                        EssenciaProgressBar(progress = downloadProgress)
                                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                        Text(
                                            "Downloading… ${(downloadProgress * 100).toInt()}%",
                                            color = colors.textSecondary,
                                            fontSize = EssenciaTypeSizes.small,
                                            fontFamily = FontFamily.Monospace,
                                            style = TextStyle(fontFeatureSettings = "tnum"),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                        EssenciaButton(
                                            label = "Cancel",
                                            modifier = Modifier.fillMaxWidth(),
                                            variant = EssenciaButtonVariant.Ghost,
                                            onClick = { cancelFlag.set(true) },
                                        )
                                    }
                                }
                                installed -> {
                                    EssenciaButton(
                                        label = "Delete",
                                        modifier = Modifier.weight(1f),
                                        variant = EssenciaButtonVariant.Destructive,
                                        onClick = { pendingDeletePackModel = model },
                                    )
                                }
                                else -> {
                                    EssenciaButton(
                                        label = "Download",
                                        modifier = Modifier.weight(1f),
                                        variant = EssenciaButtonVariant.Secondary,
                                        enabled = downloadingId == null,
                                        onClick = { startDownload(model) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }


        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaCard(padding = EssenciaSpacing.md) {
            ModelsCardTitle("Custom models")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Import your own GGUF (text/vision) or whisper.cpp .bin (speech) files.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Import model file",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = { importLauncher.launch(arrayOf("*/*")) },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaButton(
                label = "New preset",
                variant = EssenciaButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    renamingPresetId = null
                    presetNameDraft = ""
                    presetNameError = null
                    showPresetNameSheet = true
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            // "Manage imported files" (ADR-0082): the imported-models
            // list (used-by line + Delete per file) collapses behind
            // this toggle so the Custom models card stays a compact
            // import/new-preset box until the user manages files.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Manage imported files",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "${customs.size}",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = if (showImportedFiles) {
                                "Hide imported files"
                            } else {
                                "Show imported files"
                            }
                        }
                        .clickable { showImportedFiles = !showImportedFiles },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(
                            dev.essencia.mobile.R.drawable.ic_chevron_down,
                        ),
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier
                            .size(24.dp)
                            .graphicsLayer {
                                rotationZ = if (showImportedFiles) 180f else 0f
                            },
                    )
                }
            }
            if (showImportedFiles) {
                if (customs.isEmpty()) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                    Text(
                        "No custom models imported yet.",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                }
                customs.forEachIndexed { index, custom ->
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    // Clean list row (2026-12-15): name + one meta
                    // line left, Delete trailing — replaces the
                    // stacked name/kind/used-by + block-button pile.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                custom.displayName,
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                            Text(
                                "${ModelImport.kindLabel(custom.kind)} · " +
                                    "${formatModelSize(custom.sizeBytes)} · " +
                                    usedByLine(custom),
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        EssenciaButton(
                            label = "Remove",
                            variant = EssenciaButtonVariant.Destructive,
                            onClick = { pendingDeleteCustom = custom },
                        )
                    }
                }
            }
        }
    }

    // Preset name sheet (ADR-0081): create (empty slots) or rename.
    if (showPresetNameSheet) {
        EssenciaModalSheet(onDismiss = { showPresetNameSheet = false }) {
            Text(
                if (renamingPresetId == null) "New preset" else "Rename preset",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                if (renamingPresetId == null) {
                    "Next you'll choose a model for each job."
                } else {
                    "The preset's model picks stay the same."
                },
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaTextField(
                value = presetNameDraft,
                onValueChange = {
                    presetNameDraft = it
                    presetNameError = null
                },
                placeholder = "Preset name",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            presetNameError?.let { error ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    error,
                    color = colors.error,
                    fontSize = EssenciaTypeSizes.small,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = if (renamingPresetId == null) "Create preset" else "Save name",
                variant = EssenciaButtonVariant.Primary,
                enabled = presetNameDraft.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    try {
                        val cleanName = ModelRegistry.sanitizePresetName(presetNameDraft)
                        val renameId = renamingPresetId
                        var createdPresetId: String? = null
                        if (renameId == null) {
                            val newPreset = ModelPreset(
                                id = UUID.randomUUID().toString(),
                                name = cleanName,
                                textRef = null,
                                speechRef = null,
                                visionRef = null,
                            )
                            registry.addPreset(newPreset)
                            createdPresetId = newPreset.id
                        } else {
                            val existing = registry.presetById(renameId)
                                ?: return@EssenciaButton
                            registry.updatePreset(existing.copy(name = cleanName))
                        }
                        presets = registry.presets()
                        activeConfigKey = registry.activeConfigKey
                        showPresetNameSheet = false
                        // Follow-up (2026-12-14): a fresh preset opens
                        // straight into its configure sheet.
                        createdPresetId?.let { configuringPresetId = it }
                        refreshTick++
                    } catch (e: IllegalArgumentException) {
                        presetNameError = e.message ?: "Could not save this preset."
                    }
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Preset configure sheet (2026-12-14): inspector-like follow-up
    // to creating a preset, and where incomplete presets route
    // their Configure button — one model per task via the picker.
    val configuringPreset = configuringPresetId?.let { registry.presetById(it) }
    if (configuringPreset != null) {
        EssenciaModalSheet(onDismiss = { configuringPresetId = null }) {
            Text(
                configuringPreset.name,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "Choose a model for each job. A preset can be " +
                    "activated once every part is installed.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            ModelTask.entries.forEachIndexed { index, task ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                }
                val ref = configuringPreset.refFor(task)
                val missing = presetSlotMissing(ref)
                EssenciaSectionLabel(task.name)
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (missing) {
                                "${presetSlotName(ref)} (missing)"
                            } else {
                                presetSlotName(ref)
                            },
                            color = if (missing) {
                                colors.textMuted
                            } else {
                                colors.textPrimary
                            },
                            fontSize = EssenciaTypeSizes.body,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (task == ModelTask.VISION && ref != null) {
                            Text(
                                "Must match the text model",
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    EssenciaButton(
                        label = "Change",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = {
                            pickerPresetId = configuringPreset.id
                            pickerTask = task
                        },
                    )
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Done",
                variant = EssenciaButtonVariant.Primary,
                modifier = Modifier.fillMaxWidth(),
                onClick = { configuringPresetId = null },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Slot picker sheet (ADR-0081): installed candidates + Not set.
    val pickerPreset = pickerPresetId?.let { registry.presetById(it) }
    val pickerTaskValue = pickerTask
    if (pickerPreset != null && pickerTaskValue != null) {
        val task = pickerTaskValue
        // Pairing guard (2026-12-15): a catalog pick for one of
        // text/vision forbids catalog picks from the other pack for
        // the other slot (customs stay allowed — unverifiable here).
        val otherPackId = ModelRegistry.catalogPackIdForRef(
            when (task) {
                ModelTask.TEXT -> pickerPreset.visionRef
                ModelTask.VISION -> pickerPreset.textRef
                ModelTask.SPEECH -> null
            },
        )
        val candidates = buildList {
            add(Triple(null as String?, "Not set", true))
            customs.filter { ModelImport.kindSupportsTask(it.kind, task) }.forEach { custom ->
                add(Triple(ModelRegistry.customRef(custom.fileName), custom.displayName, true))
            }
            ModelCatalog.PACKS.forEach { pack ->
                pack.models
                    .filter { it.task == task && isInstalled(it) }
                    .forEach { model ->
                        val enabled = otherPackId == null || pack.id == otherPackId
                        add(Triple(model.id as String?, model.displayName, enabled))
                    }
            }
        }
        EssenciaModalSheet(
            onDismiss = {
                pickerPresetId = null
                pickerTask = null
            },
        ) {
            Text(
                when (task) {
                    ModelTask.TEXT -> "Text model"
                    ModelTask.SPEECH -> "Speech model"
                    ModelTask.VISION -> "Vision projector"
                },
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            val pairingHint = when (task) {
                ModelTask.VISION -> "Must match the preset's text model."
                ModelTask.TEXT ->
                    if (ModelRegistry.catalogPackIdForRef(pickerPreset.visionRef) != null) {
                        "Must match the preset's vision projector."
                    } else {
                        null
                    }
                ModelTask.SPEECH -> null
            }
            if (pairingHint != null) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    pairingHint,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            candidates.forEach { (ref, label, enabled) ->
                val selected = ref == pickerPreset.refFor(task)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable(enabled = enabled) {
                            val wasActiveText =
                                task == ModelTask.TEXT && registry.isPresetActive(pickerPreset.id)
                            val changedText =
                                wasActiveText && ref != pickerPreset.textRef
                            registry.updatePreset(pickerPreset.withRef(task, ref))
                            presets = registry.presets()
                            if (changedText) {
                                registry.benchSummary = null
                                registry.benchBackend = null
                                registry.benchThreads = 0
                            }
                            pickerPresetId = null
                            pickerTask = null
                            refreshTick++
                            if (changedText) {
                                onActiveConfigChange()
                                maybeAutoBench()
                            }
                        }
                        .semantics {
                            contentDescription = if (enabled) label else "$label, doesn't match"
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        label,
                        color = if (enabled) colors.textPrimary else colors.textMuted,
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!enabled && !selected) {
                        Text(
                            "Doesn't match",
                            color = colors.textMuted,
                            fontSize = EssenciaTypeSizes.caption,
                            maxLines = 1,
                        )
                    }
                    if (selected) {
                        Icon(
                            painter = painterResource(
                                dev.essencia.mobile.R.drawable.ic_check,
                            ),
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Delete preset confirm (ADR-0081): models stay imported.
    pendingDeletePreset?.let { preset ->
        EssenciaModalSheet(onDismiss = { pendingDeletePreset = null }) {
            Text(
                "Delete preset?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${preset.name}\" will be deleted. Its models stay " +
                    "imported on this phone.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { pendingDeletePreset = null },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Delete preset",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        registry.removePreset(preset.id)
                        presets = registry.presets()
                        activeConfigKey = registry.activeConfigKey
                        onActiveConfigChange()
                        pendingDeletePreset = null
                        refreshTick++
                    },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Remove/delete custom model (2026-12-15 two-tier): see
    // removeCustomFromApp/requestDeleteFromPhone above.
    pendingDeleteCustom?.let { custom ->
        val ref = ModelRegistry.customRef(custom.fileName)
        val usedBy = presets.flatMap { preset ->
            ModelTask.entries.mapNotNull { task ->
                if (preset.refFor(task) == ref) {
                    "${preset.name} (${task.name.lowercase()})"
                } else {
                    null
                }
            }
        }
        EssenciaModalSheet(onDismiss = { pendingDeleteCustom = null }) {
            Text(
                "Remove model?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${custom.displayName}\"." +
                    if (usedBy.isEmpty()) {
                        ""
                    } else {
                        " It is used in ${usedBy.joinToString(", ")} — " +
                            "those slots will be cleared."
                    } +
                    " Remove from app keeps your downloaded file. " +
                    "Delete from phone also deletes that download.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Remove from app",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    removeCustomFromApp(
                        custom,
                        "Removed ${custom.displayName} from Essencia.",
                    )
                },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaButton(
                label = "Delete from phone",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Destructive,
                onClick = { requestDeleteFromPhone(custom) },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaButton(
                label = "Cancel",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Ghost,
                onClick = { pendingDeleteCustom = null },
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }

    // Delete pack model file confirm (2026-12-15): same sheet shape
    // as the preset/custom deletes above.
    pendingDeletePackModel?.let { model ->
        EssenciaModalSheet(onDismiss = { pendingDeletePackModel = null }) {
            Text(
                "Delete model?",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "\"${model.displayName}\" will be deleted from this " +
                    "phone. You can download it again any time.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
            ) {
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Cancel",
                    variant = EssenciaButtonVariant.Secondary,
                    onClick = { pendingDeletePackModel = null },
                )
                EssenciaButton(
                    modifier = Modifier.weight(1f),
                    label = "Delete model",
                    variant = EssenciaButtonVariant.Destructive,
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                File(modelsDir, model.fileName).delete()
                            }
                            refreshInstalledModels()
                            refreshTick++
                            pendingDeletePackModel = null
                        }
                    },
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        }
    }
}


/** Section title inside a models card, matching Settings detail cards
 *  (body SemiBold tier, ADR-0030). */
@Composable
private fun ModelsCardTitle(text: String) {
    Text(
        text = text,
        color = EssenciaTheme.colors.textPrimary,
        fontSize = EssenciaTypeSizes.body,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Finds the Downloads original of an imported custom by display
 *  name (+ file name) and exact size — the file Delete-from-phone
 *  targets. Best-effort: imports copied from elsewhere (share
 *  intents, cloud providers) simply find nothing. */
private fun findDownloadCopy(
    context: android.content.Context,
    custom: CustomModel,
): android.net.Uri? {
    val resolver = context.contentResolver
    val projection = arrayOf(MediaStore.MediaColumns._ID)
    val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
        "${MediaStore.MediaColumns.SIZE}=?"
    for (name in listOf(custom.displayName, custom.fileName).distinct()) {
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            arrayOf(name, custom.sizeBytes.toString()),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return android.content.ContentUris.withAppendedId(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    cursor.getLong(0),
                )
            }
        }
    }
    return null
}

private fun queryDisplayName(context: android.content.Context, uri: android.net.Uri): String? {
    val cursor = context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null,
    )
    cursor?.use {
        if (it.moveToFirst()) {
            val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return it.getString(idx)
        }
    }
    return null
}
