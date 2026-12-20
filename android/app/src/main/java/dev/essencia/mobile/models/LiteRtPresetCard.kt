package dev.essencia.mobile.models

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaPillRow
import dev.essencia.mobile.components.EssenciaProgressBar
import dev.essencia.mobile.home.LiteRtProbeResult
import dev.essencia.mobile.home.formatLiteRtEngineCheck
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Inference engine selector (experimental, 2026-12-19): llama.cpp
 * (Stable) vs LiteRT-LM (Experimental). The selection persists in
 * [EngineConfigStore] and decides which model entries the Local AI
 * page shows — GGUF packs stay untouched under Stable. Switching back
 * to Stable is always one tap (the pill itself), which doubles as the
 * fallback action when the experimental engine fails.
 */
@Composable
internal fun InferenceEngineSelectorCard(
    engine: InferenceEngine,
    onEngineChange: (InferenceEngine) -> Unit,
) {
    val colors = EssenciaTheme.colors
    EssenciaCard(padding = EssenciaSpacing.md) {
        ModelsCardTitle("Inference engine")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "Which on-device engine processes captures. Stable is the " +
                "default; Experimental runs a .litertlm bundle " +
                "through LiteRT-LM.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssenciaPillRow(modifier = Modifier.fillMaxWidth()) {
            InferenceEngine.entries.forEach { option ->
                EssenciaPill(
                    label = if (option == InferenceEngine.LLAMA_STABLE) {
                        "Stable — llama.cpp"
                    } else {
                        "Experimental — LiteRT-LM"
                    },
                    selected = engine == option,
                    modifier = Modifier.weight(1f),
                    onClick = { onEngineChange(option) },
                )
            }
        }
    }
}

/**
 * The experimental LiteRT-LM model card (LiteRT-LM engine only):
 * the built-in Gemma 4 E2B bundle plus every imported / adb-sideloaded
 * `.litertlm` under `models/litert/` as selectable preset rows (custom
 * import, 2026-12-20). The active preset's actions live below: the
 * built-in keeps its checksum-verified download
 * ([ModelDownloader], `.part` + resume) and Delete; imported bundles
 * get Remove (never touching the built-in file). **Test engine**
 * always probes the ACTIVE preset (scaffold-owned
 * [dev.essencia.mobile.home.LiteRtEngineDriver.probe]) — inline
 * result + the same floating banner as the Stable engine check, with
 * a one-tap switch back to llama.cpp (Stable) on failure. The
 * directory is rescanned on load so adb-pushed files appear
 * automatically; failures are never silent.
 */
@Composable
internal fun LiteRtPresetCard(
    onProbeEngine: ((LiteRtProbeResult) -> Unit) -> Unit = {},
    onSwitchToStable: () -> Unit = {},
    fallbackNotice: String? = null,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val modelsDir = File(context.filesDir, "models")
    val modelFile = LiteRtPreset.modelFile(modelsDir)
    val cancelFlag = remember { AtomicBoolean(false) }
    var imported by remember { mutableStateOf<List<LiteRtImportedModel>>(emptyList()) }
    var activeId by remember { mutableStateOf(LiteRtPreset.ID) }
    var builtinInstalled by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var probing by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<LiteRtProbeResult?>(null) }

    /** Rescan `models/litert/` + re-read the persisted selection (adb-
      *  pushed files appear here); a vanished active import reverts to
      *  the built-in preset. */
    fun refreshPresets() {
        scope.launch {
            val (storedId, scanned, builtinOk) = withContext(Dispatchers.IO) {
                val config = EngineConfigStore.load(context)
                Triple(
                    config.activeLiteRtPresetId,
                    LiteRtImport.scanImported(modelsDir),
                    modelFile.isFile && modelFile.length() == LiteRtPreset.SIZE_BYTES,
                )
            }
            imported = scanned
            builtinInstalled = builtinOk
            val storedValid = storedId == LiteRtPreset.ID ||
                scanned.any { it.fileName == storedId }
            activeId = if (storedValid) storedId else LiteRtPreset.ID
        }
    }
    LaunchedEffect(modelsDir) { refreshPresets() }

    /** One-tap preset selection: persists the active bundle; the Test
      *  engine probe and capture routing both follow it. */
    fun selectPreset(id: String) {
        if (id == activeId) return
        activeId = id
        EngineConfigStore.save(
            context,
            EngineConfigStore.load(context).copy(activeLiteRtPresetId = id),
        )
        probeResult = null
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        var target: File? = null
        scope.launch {
            try {
                val entry = withContext(Dispatchers.IO) {
                    val displayName = queryLitertDisplayName(context, uri) ?: "model"
                    // Honest suffix validation: .gguf / .bin / .part are
                    // not LiteRT-LM bundles.
                    if (!LiteRtImport.isLitertFile(displayName)) {
                        throw IllegalArgumentException(
                            "Only .litertlm files can be imported.",
                        )
                    }
                    LiteRtPreset.storageDir(modelsDir).mkdirs()
                    val dest = LiteRtImport.uniqueImportFile(modelsDir, displayName)
                    target = dest
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("could not open selected file")
                    input.use { stream -> dest.outputStream().use { out -> stream.copyTo(out) } }
                    LiteRtImportedModel(
                        fileName = dest.name,
                        displayName = dest.name.substringBeforeLast('.', dest.name),
                        sizeBytes = dest.length(),
                    )
                }
                selectPreset(entry.fileName)
                refreshPresets()
                AppToasts.show("Imported ${entry.displayName}.")
            } catch (e: CancellationException) {
                target?.delete()
                AppToasts.show("Import cancelled.")
            } catch (e: Exception) {
                // Clean up the partial copy — never leave .part debris.
                target?.delete()
                AppToasts.show(e.message ?: "import failed")
            }
        }
    }

    /** Remove an imported bundle (built-in file untouched; the store
      *  reverts the selection when the removed file was active). */
    fun removeImported(fileName: String) {
        scope.launch {
            val removed = withContext(Dispatchers.IO) {
                EngineConfigStore.removeImportedLiteRt(context, modelsDir, fileName)
            }
            AppToasts.show(
                if (removed) "Removed $fileName." else "Could not remove $fileName.",
            )
            probeResult = null
            refreshPresets()
        }
    }

    EssenciaCard(padding = EssenciaSpacing.md) {
        ModelsCardTitle("Experimental model")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "Which .litertlm bundle processes captures on the experimental " +
                "engine. Whisper handles audio for both engines.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

        // Preset rows: built-in Gemma 4 E2B first, then every
        // imported/sideloaded bundle (name + mono size meta, check
        // marker on the active one).
        val presets = buildList {
            add(
                LiteRtPresetRowData(
                    id = LiteRtPreset.ID,
                    name = LiteRtPreset.LABEL,
                    meta = formatModelSize(LiteRtPreset.SIZE_BYTES) +
                        " · " + LiteRtPreset.LICENSE_LABEL +
                        if (!builtinInstalled) " · not downloaded" else "",
                ),
            )
            imported.forEach { entry ->
                add(
                    LiteRtPresetRowData(
                        id = entry.fileName,
                        name = entry.displayName,
                        meta = formatModelSize(entry.sizeBytes) + " · imported",
                    ),
                )
            }
        }
        presets.forEachIndexed { index, preset ->
            if (index > 0) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
            val selected = preset.id == activeId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .semantics {
                        role = Role.Button
                        contentDescription = "Use ${preset.name} as the experimental model"
                    }
                    .clickable { selectPreset(preset.id) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        preset.name,
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                    Text(
                        preset.meta,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (selected) {
                    Spacer(modifier = Modifier.size(EssenciaSpacing.sm))
                    Icon(
                        painter = painterResource(dev.essencia.mobile.R.drawable.ic_check),
                        contentDescription = "Active",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
        EssenciaButton(
            label = "Import .litertlm file",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            onClick = { importLauncher.launch(arrayOf("*/*")) },
        )

        // Active-preset actions: the built-in keeps download/test/
        // delete; an imported bundle gets test/remove.
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        if (activeId == LiteRtPreset.ID) {
            BuiltInPresetActions(
                modelFile = modelFile,
                modelsDir = modelsDir,
                installed = builtinInstalled,
                downloading = downloading,
                progress = progress,
                cancelFlag = cancelFlag,
                probing = probing,
                probeResult = probeResult,
                onProbeEngine = onProbeEngine,
                onSwitchToStable = onSwitchToStable,
                onProbeResult = { result ->
                    probing = false
                    probeResult = result
                    AppToasts.show(
                        when (result) {
                            is LiteRtProbeResult.Success -> formatLiteRtEngineCheck(result)
                            is LiteRtProbeResult.Failure ->
                                "Engine check failed: ${result.message}"
                        },
                    )
                },
                onInstalledChange = { builtinInstalled = it },
                onDownloadingChange = { downloading = it },
                onProgressChange = { progress = it },
                onProbeStarted = {
                    probing = true
                    probeResult = null
                    AppToasts.show("Running engine check…")
                },
                onAfterDelete = { probeResult = null },
            )
        } else {
            val entry = imported.firstOrNull { it.fileName == activeId }
            if (entry != null) {
                ImportedPresetActions(
                    entry = entry,
                    probing = probing,
                    probeResult = probeResult,
                    onProbeEngine = onProbeEngine,
                    onSwitchToStable = onSwitchToStable,
                    onProbeStarted = {
                        probing = true
                        probeResult = null
                        AppToasts.show("Running engine check…")
                    },
                    onProbeResult = { result ->
                        probing = false
                        probeResult = result
                        AppToasts.show(
                            when (result) {
                                is LiteRtProbeResult.Success ->
                                    formatLiteRtEngineCheck(result)
                                is LiteRtProbeResult.Failure ->
                                    "Engine check failed: ${result.message}"
                            },
                        )
                    },
                    onRemove = { removeImported(entry.fileName) },
                )
            }
        }

        // Live capture-fallback notice (scaffold state): recent
        // experimental-engine failures stay visible here too, not
        // only in the scaffold banner — never silent.
        if (fallbackNotice != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaBanner(
                message = fallbackNotice,
                tone = EssenciaBannerTone.Error,
            )
        }
        if (activeId == LiteRtPreset.ID && engineNeedsDownloadHint(builtinInstalled)) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaDivider()
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "Until this model is downloaded, captures cannot run on " +
                    "the experimental engine — switch back to llama.cpp " +
                    "(Stable) above to keep processing.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
    }
}

/** One selectable experimental preset row (built-in or imported). */
internal data class LiteRtPresetRowData(
    val id: String,
    val name: String,
    val meta: String,
)

/** Actions for the built-in Gemma 4 E2B preset: checksum-verified
 *  download (`.part` + resume, [ModelDownloader]), Test engine, and
 *  Delete — the exact chrome the experimental card shipped with. */
@Composable
private fun BuiltInPresetActions(
    modelFile: File,
    modelsDir: File,
    installed: Boolean,
    downloading: Boolean,
    progress: Float,
    cancelFlag: AtomicBoolean,
    probing: Boolean,
    probeResult: LiteRtProbeResult?,
    onProbeEngine: ((LiteRtProbeResult) -> Unit) -> Unit,
    onSwitchToStable: () -> Unit,
    onProbeResult: (LiteRtProbeResult) -> Unit,
    onInstalledChange: (Boolean) -> Unit,
    onDownloadingChange: (Boolean) -> Unit,
    onProgressChange: (Float) -> Unit,
    onProbeStarted: () -> Unit,
    onAfterDelete: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val scope = rememberCoroutineScope()

    fun probeInstalled() {
        scope.launch {
            onInstalledChange(
                withContext(Dispatchers.IO) {
                    modelFile.isFile && modelFile.length() == LiteRtPreset.SIZE_BYTES
                },
            )
        }
    }

    when {
        downloading -> {
            // Same honest download chrome as the pack rows:
            // progress hairline + percentage + Cancel.
            EssenciaProgressBar(progress = progress)
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "Downloading… ${(progress * 100).toInt()}%",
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
        installed -> {
            // Test engine (scaffold-owned driver probe): constant
            // label, busy = disabled + the mono status line below
            // (never a text swap); result renders inline.
            EssenciaButton(
                label = "Test engine",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                enabled = !probing,
                onClick = {
                    if (probing) return@EssenciaButton
                    onProbeStarted()
                    onProbeEngine(onProbeResult)
                },
            )
            ProbeResultLine(probing = probing, probeResult = probeResult, onSwitchToStable = onSwitchToStable)
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            EssenciaButton(
                label = "Delete",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Destructive,
                onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { modelFile.delete() }
                        onAfterDelete()
                        probeInstalled()
                    }
                },
            )
        }
        else -> {
            EssenciaButton(
                label = "Download",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = {
                    if (downloading) return@EssenciaButton
                    cancelFlag.set(false)
                    onDownloadingChange(true)
                    onProgressChange(0f)
                    scope.launch {
                        try {
                            val needed = withContext(Dispatchers.IO) {
                                (
                                    LiteRtPreset.SIZE_BYTES -
                                        File(
                                            modelFile.parentFile,
                                            LiteRtPreset.FILE_NAME + ".part",
                                        ).length()
                                    ).coerceAtLeast(0L)
                            }
                            val usable = withContext(Dispatchers.IO) {
                                ModelsDiskProbe.availableStorageBytes(modelsDir)
                            }
                            if (usable < needed + 50_000_000L) {
                                AppToasts.show(
                                    "Not enough free space on this phone " +
                                        "for ${LiteRtPreset.LABEL}.",
                                )
                                return@launch
                            }
                            withContext(Dispatchers.IO) {
                                ModelDownloader.download(
                                    url = LiteRtPreset.DOWNLOAD_URL,
                                    dest = modelFile,
                                    expectedSha256 = LiteRtPreset.SHA256,
                                    expectedSizeBytes = LiteRtPreset.SIZE_BYTES,
                                    isCancelled = { cancelFlag.get() },
                                    onProgress = { downloadedBytes, total ->
                                        if (total > 0) {
                                            onProgressChange(
                                                (downloadedBytes.toFloat() / total.toFloat())
                                                    .coerceIn(0f, 1f),
                                            )
                                        }
                                    },
                                )
                            }
                            AppToasts.show("Installed ${LiteRtPreset.LABEL}.")
                        } catch (e: CancellationException) {
                            AppToasts.show("Download cancelled.")
                        } catch (e: Exception) {
                            AppToasts.show(e.message ?: "download failed")
                        } finally {
                            onDownloadingChange(false)
                            probeInstalled()
                        }
                    }
                },
            )
        }
    }
}

/** Actions for an imported/sideloaded preset: Test engine (probes the
 *  ACTIVE bundle, which is this one) + Remove. The built-in bundle is
 *  never touched here — [EngineConfigStore.removeImportedLiteRt]
 *  refuses it by name. */
@Composable
private fun ImportedPresetActions(
    entry: LiteRtImportedModel,
    probing: Boolean,
    probeResult: LiteRtProbeResult?,
    onProbeEngine: ((LiteRtProbeResult) -> Unit) -> Unit,
    onSwitchToStable: () -> Unit,
    onProbeStarted: () -> Unit,
    onProbeResult: (LiteRtProbeResult) -> Unit,
    onRemove: () -> Unit,
) {
    EssenciaButton(
        label = "Test engine",
        modifier = Modifier.fillMaxWidth(),
        variant = EssenciaButtonVariant.Secondary,
        enabled = !probing,
        onClick = {
            if (probing) return@EssenciaButton
            onProbeStarted()
            onProbeEngine(onProbeResult)
        },
    )
    ProbeResultLine(probing = probing, probeResult = probeResult, onSwitchToStable = onSwitchToStable)
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    EssenciaButton(
        label = "Remove",
        modifier = Modifier.fillMaxWidth(),
        variant = EssenciaButtonVariant.Destructive,
        onClick = onRemove,
    )
}

/** Shared inline engine-check result: busy status line, success summary
 *  (bench shape), or the failure banner + one-tap Stable switch. */
@Composable
private fun ProbeResultLine(
    probing: Boolean,
    probeResult: LiteRtProbeResult?,
    onSwitchToStable: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
    when (val result = probeResult) {
        null -> Text(
            if (probing) "Testing…" else "Sends one tiny prompt through the engine to verify it runs on this phone.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        is LiteRtProbeResult.Success -> Text(
            // Same shape as the llama.cpp bench summary (bench.rs):
            // backend · decode tok/s · first token ms (+ token count;
            // threads/prefill are not measurable through the LiteRT
            // SDK).
            formatLiteRtEngineCheck(result),
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            fontFamily = FontFamily.Monospace,
            style = TextStyle(fontFeatureSettings = "tnum"),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        is LiteRtProbeResult.Failure -> Column {
            EssenciaBanner(
                message = result.message,
                tone = EssenciaBannerTone.Error,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Use llama.cpp (Stable)",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = onSwitchToStable,
            )
        }
    }
}

/** Picker display name for the imported document (same query the
 *  GGUF custom import uses). */
private fun queryLitertDisplayName(context: Context, uri: Uri): String? {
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

/** Pure helper: the "not downloaded yet" hint only shows when the
 *  bundle is absent (unit-testable copy decision). */
internal fun engineNeedsDownloadHint(installed: Boolean): Boolean = !installed