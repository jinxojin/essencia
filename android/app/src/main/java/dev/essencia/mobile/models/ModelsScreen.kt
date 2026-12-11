package dev.essencia.mobile.models

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaProgressBar
import dev.essencia.mobile.capture.AutoProcessQueue
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaSwitch
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Model packs + custom imports (ADR-0008 slices 2–3): Lite mirrors
 * the desktop Lite preset; Standard upgrades the text/vision
 * models. Downloads are checksum-verified before use. When the
 * native engine is compiled in and a text model is installed, the
 * engine check benchmarks this device and persists the winning
 * configuration (ADR-0008 §6).
 */
@Composable
fun ModelsScreen(onBack: () -> Unit, transport: uniffi.essencia_mobile.TransportHandle? = null) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val registry = remember { ModelRegistry(context) }
    val modelsDir = remember { File(context.filesDir, "models") }
    val customDir = remember { File(modelsDir, "custom").apply { mkdirs() } }

    var refreshTick by remember { mutableStateOf(0) }
    var selectedPackId by remember { mutableStateOf(registry.selectedPackId) }
    var customs by remember { mutableStateOf(registry.customs()) }
    var downloadingId by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableStateOf(0f) }
    var benchRunning by remember { mutableStateOf(false) }
    var autoProcessEnabled by remember {
        mutableStateOf(AutoProcessQueue.isEnabled(context))
    }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    val cancelFlag = remember { AtomicBoolean(false) }

    fun isInstalled(model: CatalogModel): Boolean {
        val file = File(modelsDir, model.fileName)
        return file.isFile && file.length() == model.sizeBytes
    }

    fun startDownload(model: CatalogModel) {
        if (downloadingId != null) return
        // Free-space guard (reference pattern): refuse before any
        // bytes move when the pack file cannot fit, with margin.
        val needed = model.sizeBytes -
            File(modelsDir, model.fileName + ".part").length()
        if (modelsDir.usableSpace < needed + 50_000_000L) {
            message = "Not enough free space on this phone for ${model.displayName}."
            messageIsError = true
            return
        }
        cancelFlag.set(false)
        downloadingId = model.id
        downloadProgress = 0f
        scope.launch {
            try {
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
                                    (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            }
                        },
                    )
                }
                message = "Installed ${model.displayName}."
                messageIsError = false
            } catch (e: CancellationException) {
                message = "Download cancelled."
                messageIsError = false
            } catch (e: Exception) {
                message = e.message ?: "download failed"
                messageIsError = true
            } finally {
                downloadingId = null
                refreshTick++
            }
        }
    }

    fun startPackDownload(pack: ModelPack) {
        val missing = pack.models.firstOrNull { !isInstalled(it) } ?: run {
            message = "${pack.displayName} pack is already fully installed."
            messageIsError = false
            return
        }
        startDownload(missing)
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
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
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw ModelDownloadException("could not open selected file")
                    input.use { stream -> target.outputStream().use { stream.copyTo(it) } }
                    val header = target.inputStream().use { stream ->
                        val bytes = ByteArray(4)
                        var offset = 0
                        while (offset < bytes.size) {
                            val read = stream.read(bytes, offset, bytes.size - offset)
                            if (read < 0) break
                            offset += read
                        }
                        bytes
                    }
                    val kind = ModelImport.detectKind(header)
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
            } catch (e: Exception) {
                message = e.message ?: "import failed"
                messageIsError = true
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(rememberScrollState())
            .padding(EssenciaSpacing.lg),
    ) {
        // Read refreshTick so install/delete changes recompose this screen.
        @Suppress("UNUSED_EXPRESSION")
        refreshTick
        EssenciaButton(
            label = "Back",
            variant = EssenciaButtonVariant.Ghost,
            onClick = onBack,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text("Models", fontSize = EssenciaTypeSizes.xl, color = colors.textDisplay)
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "On-device processing models, downloaded only when you ask. " +
                "Text, transcription, and vision run locally when you tap " +
                "Process on a capture — nothing is uploaded.",
            fontSize = EssenciaTypeSizes.small,
            color = colors.textSecondary,
        )

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaSectionLabel("ENGINE CHECK")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        // Calibration status + runner (ADR-0008 §6): benchmarks the
        // installed text model on this device and persists the winner.
        val benchSummary = registry.benchSummary
        Text(
            benchSummary ?: "Engine check: not run yet. Run it after installing " +
                "a text model — it picks the fastest correct engine settings " +
                "for this phone.",
            fontSize = EssenciaTypeSizes.small,
            color = colors.textSecondary,
            fontFamily = FontFamily.Monospace,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaButton(
            label = if (benchRunning) "Checking…" else "Run engine check",
            variant = EssenciaButtonVariant.Secondary,
            enabled = transport != null && !benchRunning &&
                registry.resolvedModelPath(ModelTask.TEXT) != null,
            onClick = {
                val currentTransport = transport ?: return@EssenciaButton
                val path = registry.resolvedModelPath(ModelTask.TEXT)
                    ?: return@EssenciaButton
                benchRunning = true
                scope.launch {
                    try {
                        val outcome = withContext(Dispatchers.IO) {
                            currentTransport.benchmarkTextModel(path)
                        }
                        registry.benchSummary = outcome.summary
                        registry.benchBackend = outcome.backend.ifEmpty { null }
                        registry.benchThreads = outcome.threads.toInt()
                        message = outcome.summary
                        messageIsError = outcome.backend.isEmpty()
                    } catch (e: Exception) {
                        message = e.message ?: "engine check failed"
                        messageIsError = true
                    } finally {
                        benchRunning = false
                        refreshTick++
                    }
                }
            },
        )

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        val pack = ModelCatalog.packById(selectedPackId) ?: ModelCatalog.PACKS.first()
        for (task in ModelTask.entries) {
            val selection = registry.taskOverride(task) ?: pack.forTask(task)?.id ?: "none"
            Text(
                "${task.name} → $selection",
                fontSize = EssenciaTypeSizes.caption,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
            )
        }

        // Automatic processing (ADR-0010): on by default; off restores
        // manual per-capture Process. Persisted in AutoProcessQueue prefs.
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Process captures automatically",
                    fontSize = EssenciaTypeSizes.body,
                    color = colors.textPrimary,
                )
                Text(
                    "Right after capture, on this phone, while the app is " +
                        "open. The engine loads, processes, then unloads.",
                    fontSize = EssenciaTypeSizes.small,
                    color = colors.textSecondary,
                )
            }
            EssenciaSwitch(
                checked = autoProcessEnabled,
                contentDescription = "Process captures automatically",
                onCheckedChange = { enabled ->
                    autoProcessEnabled = enabled
                    AutoProcessQueue.setEnabled(context, enabled)
                },
            )
        }

        message?.let { msg ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaBanner(
                message = msg,
                tone = if (messageIsError) EssenciaBannerTone.Error else EssenciaBannerTone.Neutral,
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("PACKS")

        for (eachPack in ModelCatalog.PACKS) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            Text(
                "${eachPack.displayName} pack — ${formatModelSize(eachPack.totalSizeBytes)}",
                fontSize = EssenciaTypeSizes.body,
                color = colors.textPrimary,
            )
            Text(
                eachPack.description,
                fontSize = EssenciaTypeSizes.small,
                color = colors.textMuted,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (eachPack.id == selectedPackId) {
                    EssenciaStatusChip("SELECTED PACK")
                } else {
                    EssenciaButton(
                        label = "Use this pack",
                        variant = EssenciaButtonVariant.Secondary,
                        onClick = {
                            registry.selectedPackId = eachPack.id
                            selectedPackId = eachPack.id
                            refreshTick++
                        },
                    )
                }
                // The pack-level fetch is this section's primary action;
                // per-model downloads below stay Secondary so only one
                // filled button competes per pack (mobile-ui §1.1).
                EssenciaButton(
                    label = "Download missing",
                    variant = EssenciaButtonVariant.Primary,
                    enabled = downloadingId == null,
                    onClick = { startPackDownload(eachPack) },
                )
            }
            eachPack.models.forEach { model ->
                val installed = isInstalled(model)
                val isDownloading = downloadingId == model.id
                EssenciaCard {
                    Text(
                        model.displayName,
                        fontSize = EssenciaTypeSizes.body,
                        color = colors.textPrimary,
                    )
                    Text(
                        "${model.task.name} · ${formatModelSize(model.sizeBytes)} · ${model.licenseLabel}",
                        fontSize = EssenciaTypeSizes.caption,
                        color = colors.textMuted,
                        fontFamily = FontFamily.Monospace,
                    )
                    when {
                        isDownloading -> {
                            EssenciaProgressBar(progress = downloadProgress)
                            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                            Text(
                                "Downloading… ${(downloadProgress * 100).toInt()}%",
                                fontSize = EssenciaTypeSizes.small,
                                color = colors.textSecondary,
                                fontFamily = FontFamily.Monospace,
                            )
                            EssenciaButton(
                                label = "Cancel download",
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { cancelFlag.set(true) },
                            )
                        }
                        installed -> {
                            Text(
                                "Installed",
                                fontSize = EssenciaTypeSizes.small,
                                color = colors.textSecondary,
                                fontFamily = FontFamily.Monospace,
                            )
                            EssenciaButton(
                                label = "Delete",
                                variant = EssenciaButtonVariant.Destructive,
                                onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            File(modelsDir, model.fileName).delete()
                                        }
                                        refreshTick++
                                    }
                                },
                            )
                        }
                        else -> {
                            EssenciaButton(
                                label = "Download",
                                variant = EssenciaButtonVariant.Secondary,
                                enabled = downloadingId == null,
                                onClick = { startDownload(model) },
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaSectionLabel("CUSTOM MODELS")
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "Import your own GGUF (text/vision) or whisper.cpp .bin (speech) files.",
            fontSize = EssenciaTypeSizes.small,
            color = colors.textMuted,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaButton(
            label = "Import model file",
            variant = EssenciaButtonVariant.Secondary,
            onClick = { importLauncher.launch(arrayOf("*/*")) },
        )

        if (customs.isEmpty()) {
            Text(
                "No custom models imported yet.",
                fontSize = EssenciaTypeSizes.small,
                color = colors.textMuted,
            )
        }
        customs.forEach { custom ->
            EssenciaCard {
                Text(
                    custom.displayName,
                    fontSize = EssenciaTypeSizes.body,
                    color = colors.textPrimary,
                )
                Text(
                    "${custom.kind.name} · ${formatModelSize(custom.sizeBytes)}",
                    fontSize = EssenciaTypeSizes.caption,
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                )
                Row {
                    if (ModelImport.kindSupportsTask(custom.kind, ModelTask.TEXT)) {
                        EssenciaButton(
                            label = "Use for text",
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = {
                                registry.setTaskOverride(
                                    ModelTask.TEXT,
                                    ModelRegistry.customRef(custom.fileName),
                                )
                                refreshTick++
                            },
                        )
                    }
                    if (ModelImport.kindSupportsTask(custom.kind, ModelTask.SPEECH)) {
                        EssenciaButton(
                            label = "Use for speech",
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = {
                                registry.setTaskOverride(
                                    ModelTask.SPEECH,
                                    ModelRegistry.customRef(custom.fileName),
                                )
                                refreshTick++
                            },
                        )
                    }
                    if (ModelImport.kindSupportsTask(custom.kind, ModelTask.VISION)) {
                        EssenciaButton(
                            label = "Use for vision",
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = {
                                registry.setTaskOverride(
                                    ModelTask.VISION,
                                    ModelRegistry.customRef(custom.fileName),
                                )
                                refreshTick++
                            },
                        )
                    }
                    EssenciaButton(
                        label = "Delete",
                        variant = EssenciaButtonVariant.Destructive,
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    File(customDir, custom.fileName).delete()
                                }
                                registry.removeCustom(custom.fileName)
                                customs = registry.customs()
                                refreshTick++
                            }
                        },
                    )
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        }
    }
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
