package dev.essencia.mobile.models

import android.provider.OpenableColumns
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import dev.essencia.mobile.components.EssenciaAiBadge
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaProgressBar
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.theme.EssenciaRadius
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
 */
@Composable
fun ModelsContent(transport: uniffi.essencia_mobile.TransportHandle? = null) {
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
    // Pack ingredient lists start collapsed (ADR-0031); the chevron
    // expands a pack to manage its models.
    var expandedPacks by remember { mutableStateOf<Set<String>>(emptySet()) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    val cancelFlag = remember { AtomicBoolean(false) }

    fun isInstalled(model: CatalogModel): Boolean {
        val file = File(modelsDir, model.fileName)
        return file.isFile && file.length() == model.sizeBytes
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
                }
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
        val missing = pack.models.filter { !isInstalled(it) }
        if (missing.isNotEmpty()) {
            expandedPacks = expandedPacks + pack.id
            startDownloads(missing, "${pack.displayName} pack is ready.")
        }
        refreshTick++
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

    Column(modifier = Modifier.fillMaxWidth()) {
        // Read refreshTick so install/delete changes recompose this content.
        @Suppress("UNUSED_EXPRESSION")
        refreshTick

        // Engine check (ADR-0008 §6): benchmarks the installed text
        // model on this device and persists the winner.
        EssenciaCard(padding = EssenciaSpacing.lg) {
            ModelsCardTitle("Engine check")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Benchmarks the installed text model on this phone and " +
                    "keeps the fastest correct settings.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            val benchSummary = registry.benchSummary
            if (benchSummary != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(EssenciaRadius.small))
                        .background(colors.surfaceRaised)
                        .padding(EssenciaSpacing.md),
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
                    "Not run yet. Run it after installing a text model.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaButton(
                label = if (benchRunning) "Checking…" else "Run engine check",
                modifier = Modifier.fillMaxWidth(),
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
        }

        message?.let { msg ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaBanner(
                message = msg,
                tone = if (messageIsError) EssenciaBannerTone.Error else EssenciaBannerTone.Neutral,
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))

        // Active model per task (ADR-0031): stacked rows — mono task
        // label over the resolved model's human display name, full
        // width. (Side-by-side label/value squeezed long ids into
        // uneven, truncated columns.)
        val pack = ModelCatalog.packById(selectedPackId) ?: ModelCatalog.PACKS.first()
        EssenciaCard(padding = EssenciaSpacing.lg) {
            ModelsCardTitle("Active models")
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            ModelTask.entries.forEachIndexed { index, task ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                }
                val overrideRef = registry.taskOverride(task)
                val resolvedName = when {
                    overrideRef != null -> customs.firstOrNull {
                        ModelRegistry.customRef(it.fileName) == overrideRef
                    }?.displayName ?: overrideRef
                    else -> pack.forTask(task)?.displayName ?: "None"
                }
                EssenciaSectionLabel(task.name)
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    resolvedName,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        Text(
            "Downloaded only when you ask. Text, transcription, and vision " +
                "run locally — nothing is uploaded.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )

        for (eachPack in ModelCatalog.PACKS) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            // Tighter pack box (ADR-0036): md padding, not the lg
            // detail-card air — collapsed packs should stay small.
            EssenciaCard(padding = EssenciaSpacing.md) {
                val packExpanded = eachPack.id in expandedPacks
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${eachPack.displayName} pack",
                        color = colors.textPrimary,
                        fontSize = EssenciaTypeSizes.body,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        formatModelSize(eachPack.totalSizeBytes),
                        color = colors.textMuted,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                    )
                    // Expand/collapse the ingredient models (ADR-0031):
                    // packs start collapsed so the card stays small.
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = if (packExpanded) {
                                    "Hide models in ${eachPack.displayName} pack"
                                } else {
                                    "Show models in ${eachPack.displayName} pack"
                                }
                            }
                            .clickable {
                                expandedPacks = if (packExpanded) {
                                    expandedPacks - eachPack.id
                                } else {
                                    expandedPacks + eachPack.id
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
                                    rotationZ = if (packExpanded) 180f else 0f
                                },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                if (eachPack.id == selectedPackId) {
                    // Selected state as a greyed-out, unclickable button,
                    // full-width in the same slot as "Use this pack"
                    // (ADR-0031/0032; replaces the SELECTED PACK chip).
                    EssenciaButton(
                        label = "Selected pack",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Secondary,
                        enabled = false,
                        onClick = {},
                    )
                } else {
                    // The pack's one primary action (ADR-0032): selects
                    // the pack and auto-downloads any ingredient models
                    // not already detected as installed. Per-model
                    // downloads in the expanded list stay Secondary.
                    EssenciaButton(
                        label = "Use this pack",
                        modifier = Modifier.fillMaxWidth(),
                        variant = EssenciaButtonVariant.Primary,
                        enabled = downloadingId == null,
                        onClick = { usePack(eachPack) },
                    )
                }

                if (packExpanded) {
                eachPack.models.forEachIndexed { modelIndex, model ->
                    val installed = isInstalled(model)
                    val isDownloading = downloadingId == model.id
                    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                    EssenciaDivider()
                    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            model.displayName,
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Text(
                            "${model.task.name} · ${formatModelSize(model.sizeBytes)} · ${model.licenseLabel}",
                            color = colors.textMuted,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        when {
                            isDownloading -> {
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                EssenciaAiBadge("DOWNLOADING")
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                EssenciaProgressBar(progress = downloadProgress)
                                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "Downloading… ${(downloadProgress * 100).toInt()}%",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.small,
                                        fontFamily = FontFamily.Monospace,
                                        style = TextStyle(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    EssenciaButton(
                                        label = "Cancel download",
                                        variant = EssenciaButtonVariant.Ghost,
                                        onClick = { cancelFlag.set(true) },
                                    )
                                }
                            }
                            installed -> {
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "Installed",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.small,
                                        fontFamily = FontFamily.Monospace,
                                        style = TextStyle(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                        modifier = Modifier.weight(1f),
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
                            }
                            else -> {
                                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                                EssenciaButton(
                                    label = "Download",
                                    modifier = Modifier.fillMaxWidth(),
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

        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaCard(padding = EssenciaSpacing.lg) {
            ModelsCardTitle("Custom models")
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                "Import your own GGUF (text/vision) or whisper.cpp .bin (speech) files.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
            EssenciaButton(
                label = "Import model file",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                onClick = { importLauncher.launch(arrayOf("*/*")) },
            )
            if (customs.isEmpty()) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Text(
                    "No custom models imported yet.",
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            customs.forEachIndexed { index, custom ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                EssenciaDivider()
                Spacer(modifier = Modifier.height(EssenciaSpacing.xl))
                Text(
                    custom.displayName,
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    "${custom.kind.name} · ${formatModelSize(custom.sizeBytes)}",
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.caption,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                ) {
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
