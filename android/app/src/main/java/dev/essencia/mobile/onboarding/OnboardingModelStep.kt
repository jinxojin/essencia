package dev.essencia.mobile.onboarding

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.semantics.selected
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
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.models.CustomModel
import dev.essencia.mobile.models.CustomModelKind
import dev.essencia.mobile.models.LiteRtImport
import dev.essencia.mobile.models.LiteRtImportedModel
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.STANDARD_TIER_SPEECH_MODEL_ID
import dev.essencia.mobile.models.formatModelSize
import dev.essencia.mobile.openableDisplayName
import dev.essencia.mobile.setup.SettingsCardDescription
import dev.essencia.mobile.setup.SettingsCardTitle
import dev.essencia.mobile.setup.formatBytes
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Step 1 — Local Models (ADR-0108 phase 4): Lite vs Standard tier cards
 * with the [recommendOnboardingTier] badge and an equal-height
 * "Import your own model" card (2026-12-22 polish): collapsed, each box
 * shows only name + size (+ the RECOMMENDED chip) with a 48.dp chevron
 * dropdown revealing every model in the pack (name · task · size). A
 * metered-network / free-space callout comes from
 * [OnboardingHardware.probeHardwareProfile]; the SAF import path reuses
 * the controller's importers, and an import auto-selects the imported
 * custom models (the card also selects on tap once imports exist) —
 * that selection flips the one Primary CTA to a plain "Continue" that
 * installs no tier. Tier selection keeps "Download & continue": the tier
 * install starts on the scaffold-hoisted controller (non-blocking) and
 * the tour advances immediately; the shell bar carries progress from
 * there. When every file of the selected tier is already on disk the CTA
 * flips to a plain "Continue" (and the free-space warning hides).
 */
@Composable
internal fun OnboardingModelStep(
    controller: ModelsController,
    onContinue: () -> Unit,
    /** Publishes this step's floating-CTA spec (2026-12-22: the CTA
      *  moved to the shell's pinned bottom button; the install-aware
      *  label/enabled/onClick logic stays here). */
    onCta: (OnboardingCta?) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val models by controller.state.collectAsState()

    var hardware by remember { mutableStateOf<HardwareProfile?>(null) }
    LaunchedEffect(Unit) {
        // Mount probe (ADR-0108 phase 4 fix): the hoisted controller's
        // snapshot can be stale on a fresh install, so re-probe the disk
        // before deriving the installed-tier state.
        controller.refreshInstalledModels()
        hardware = OnboardingHardware.probeHardwareProfile(context)
    }
    val recommended = hardware?.let { recommendOnboardingTier(it) }

    val litePack = ModelCatalog.packById("lite")
    val standardBytes = LiteRtPreset.SIZE_BYTES +
        (ModelCatalog.modelById(STANDARD_TIER_SPEECH_MODEL_ID)?.sizeBytes ?: 0L)

    // Expandable model-list rows (2026-12-22 polish): Lite lists every
    // pack ingredient; Standard lists the LiteRT-LM bundle + the catalog
    // speech model — the exact files each tier installs.
    val liteRows = litePack?.models.orEmpty().map {
        TierModelRow(it.displayName, it.task.rowLabel, formatModelSize(it.sizeBytes))
    }
    val standardRows = buildList {
        add(TierModelRow(LiteRtPreset.LABEL, ModelTask.TEXT.rowLabel,
            formatModelSize(LiteRtPreset.SIZE_BYTES)))
        ModelCatalog.modelById(STANDARD_TIER_SPEECH_MODEL_ID)?.let {
            add(TierModelRow(it.displayName, it.task.rowLabel, formatModelSize(it.sizeBytes)))
        }
    }

    var selectedTier by remember { mutableStateOf<OnboardingTier?>(null) }
    // Imported-custom selection (2026-12-22 polish): selecting it skips
    // any tier download — the CTA becomes a plain "Continue" and
    // installLiteTier()/installStandardTier() are never called.
    var customSelected by remember { mutableStateOf(false) }
    val hasCustomImports =
        models.customs.isNotEmpty() || models.litertImports.isNotEmpty()
    val usingCustom = customSelected && hasCustomImports
    val tier = if (usingCustom) null else selectedTier ?: recommended
    // Auto-select on import completion: a false->true flip during this
    // session means the tour just imported a file, so the imported models
    // become the selection. A mount-time import list is left alone — the
    // owner picks a tier or taps the card.
    var prevHasImports by remember { mutableStateOf(hasCustomImports) }
    LaunchedEffect(hasCustomImports) {
        if (hasCustomImports && !prevHasImports) customSelected = true
        prevHasImports = hasCustomImports
    }
    val downloadBusy = models.activeDownloadProgress != null ||
        models.litertDownloading ||
        models.downloadingId != null
    // Every file of the selected tier present on disk (exact sizes via
    // the refreshed snapshot): the CTA flips to a plain "Continue" and
    // the free-space warning stays hidden — nothing will download.
    val standardWhisperId =
        ModelCatalog.modelById(STANDARD_TIER_SPEECH_MODEL_ID)?.id
    val tierAlreadyInstalled = when (tier) {
        OnboardingTier.LITE ->
            litePack != null && litePack.models.all { it.id in models.installedIds }
        OnboardingTier.STANDARD ->
            models.litertBuiltinInstalled &&
                standardWhisperId != null && standardWhisperId in models.installedIds
        null -> false
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val displayName = openableDisplayName(context, uri) ?: ""
        if (LiteRtImport.isLitertFile(displayName)) {
            controller.importLitert(uri)
        } else {
            controller.importCustom(uri)
        }
    }

    SettingsCardTitle("Local models")
    Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
    SettingsCardDescription(
        "On-device AI reads and processes your captures. " +
            "Pick a tier — the download runs while you finish setup.",
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))

    TierCard(
        name = "Lite",
        recommended = recommended == OnboardingTier.LITE,
        selected = tier == OnboardingTier.LITE,
        meta = litePack?.let { formatModelSize(it.totalSizeBytes) }.orEmpty(),
        modelRows = liteRows,
        onClick = {
            selectedTier = OnboardingTier.LITE
            customSelected = false
        },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    TierCard(
        name = "Standard",
        recommended = recommended == OnboardingTier.STANDARD,
        selected = tier == OnboardingTier.STANDARD,
        meta = formatModelSize(standardBytes),
        modelRows = standardRows,
        onClick = {
            selectedTier = OnboardingTier.STANDARD
            customSelected = false
        },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    val customStatus = summarizeCustomModels(
        customs = models.customs,
        litertImports = models.litertImports,
        installedCatalogIds = models.installedIds,
    )
    // Floating dismissible warnings (2026-12-22 polish): model-role
    // compatibility and low free-space warnings ride the floating
    // AppToasts pill instead of clunky inline banners. Dismissing hides
    // a warning until its condition clears and returns.
    val lowSpaceWarning = hardware?.let { profile ->
        val selectedBytes = when (tier) {
            OnboardingTier.LITE -> litePack?.totalSizeBytes
            OnboardingTier.STANDARD -> standardBytes
            null -> null
        }
        if (profile.freeStorageBytes > 0 && selectedBytes != null &&
            profile.freeStorageBytes < selectedBytes && !tierAlreadyInstalled
        ) {
            "Only ${formatBytes(profile.freeStorageBytes)} free — " +
                "${formatModelSize(selectedBytes)} needed for this tier."
        } else {
            null
        }
    }
    val activeWarnings = buildList {
        if (hasCustomImports) addAll(customStatus.warnings)
        if (lowSpaceWarning != null) add(lowSpaceWarning)
    }
    var dismissedWarnings by remember { mutableStateOf(emptySet<String>()) }
    var lastShownWarning by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(activeWarnings, dismissedWarnings) {
        val stillActiveDismissed = dismissedWarnings.intersect(activeWarnings.toSet())
        if (stillActiveDismissed != dismissedWarnings) {
            dismissedWarnings = stillActiveDismissed
        }
        val next = activeWarnings.firstOrNull { it !in stillActiveDismissed }
        val prev = lastShownWarning
        if (next == null) {
            if (prev != null) {
                AppToasts.hide(prev)
                lastShownWarning = null
            }
        } else if (next != prev) {
            if (prev != null) AppToasts.hide(prev)
            lastShownWarning = next
            AppToasts.show(next) {
                dismissedWarnings = dismissedWarnings + next
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            lastShownWarning?.let { AppToasts.hide(it) }
        }
    }

    ImportCard(
        enabled = !downloadBusy,
        selectable = hasCustomImports,
        selected = usingCustom,
        status = if (hasCustomImports) customStatus else null,
        onImportAnother = { importLauncher.launch(arrayOf("*/*")) },
        onClick = {
            // No imports yet: the tap is the SAF import entry. Imports
            // exist: the tap selects them (2026-12-22 polish) and the
            // CTA downloads nothing.
            if (hasCustomImports) {
                customSelected = true
            } else {
                importLauncher.launch(arrayOf("*/*"))
            }
        },
    )

    hardware?.let { profile ->
        if (profile.meteredNetwork) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                text = "This device is on a metered network — model " +
                    "downloads use mobile data.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
            )
        }
    }

    // Floating-CTA spec (2026-12-22): republished whenever the label,
    // enabled state, or install action inputs change.
    LaunchedEffect(tier, usingCustom, downloadBusy, tierAlreadyInstalled) {
        onCta(
            OnboardingCta(
                label = onboardingCtaLabel(tierAlreadyInstalled, usingCustom),
                enabled = !downloadBusy && (tier != null || usingCustom),
                variant = EssenciaButtonVariant.Primary,
                onClick = {
                    // Custom selection never touches the tier installers
                    // (2026-12-22 polish): the imported files are already
                    // on disk, so the CTA only advances the tour.
                    if (onboardingCtaInstallsTier(usingCustom)) {
                        when (tier) {
                            // installLiteTier always queues the pack's
                            // missing files — usePack would no-op on the
                            // fresh-install default (ADR-0108 phase 4 fix).
                            OnboardingTier.LITE -> controller.installLiteTier()
                            OnboardingTier.STANDARD -> controller.installStandardTier()
                            null -> Unit
                        }
                    }
                    onContinue()
                },
            ),
        )
    }
}

/** Pure CTA-label rule (ADR-0108 phase 4 fix, 2026-12-22 polish): a
 *  custom-model selection or a fully installed tier reads a plain
 *  "Continue"; a selected tier with missing files downloads first.
 *  Unit-tested on JVM. */
internal fun onboardingCtaLabel(
    tierAlreadyInstalled: Boolean,
    usingCustom: Boolean,
): String =
    if (tierAlreadyInstalled || usingCustom) "Continue" else "Download & continue"

/** Whether the Primary CTA still runs a tier installer. Only a custom
 *  selection skips it — the imported files are already on disk, so
 *  installLiteTier()/installStandardTier() must never fire. */
internal fun onboardingCtaInstallsTier(usingCustom: Boolean): Boolean = !usingCustom

/** One expandable model-list row: display name left, tabular-mono
 *  "task · size" readout flush right (2026-12-22 polish). */
private data class TierModelRow(val name: String, val task: String, val size: String)

/** UI label for a [ModelTask] in the expanded model list. */
private val ModelTask.rowLabel: String
    get() = when (this) {
        ModelTask.TEXT -> "Text"
        ModelTask.SPEECH -> "Speech"
        ModelTask.VISION -> "Vision"
        ModelTask.EMBEDDING -> "Embedding"
    }

/** One detected or missing model role for imported custom files. */
internal data class CustomModelRoleStatus(
    val label: String,
    val detectedName: String?,
)

/** Pure summary of imported custom models (text/vision/speech) and any
 *  honest cross-role compatibility warnings. Unit-tested on JVM. */
internal data class CustomModelStatus(
    val text: CustomModelRoleStatus,
    val vision: CustomModelRoleStatus,
    val speech: CustomModelRoleStatus,
    val warnings: List<String>,
)

private val KNOWN_MODEL_FAMILIES = listOf(
    "qwen3.5", "qwen3", "qwen2.5", "gemma-4", "gemma4", "gemma-3", "gemma3",
    "llama-3", "llama3", "phi-4", "phi4", "mistral", "smolvlm",
)
private val MODEL_SIZE_TOKEN_REGEX = Regex("""(?<![a-z0-9])(\d+(?:\.\d+)?b)(?![a-z0-9])""")

private fun modelFamilyToken(fileName: String): String? {
    val lowered = fileName.lowercase()
    return KNOWN_MODEL_FAMILIES.firstOrNull { lowered.contains(it) }
        ?.replace("-", "")
}

private fun modelSizeToken(fileName: String): String? =
    MODEL_SIZE_TOKEN_REGEX.find(fileName.lowercase())?.groupValues?.get(1)

internal fun summarizeCustomModels(
    customs: List<CustomModel>,
    litertImports: List<LiteRtImportedModel>,
    installedCatalogIds: Set<String>,
): CustomModelStatus {
    val textGgufs = customs.filter {
        it.kind == CustomModelKind.GGUF_TEXT || it.kind == CustomModelKind.GGUF
    }
    val visionGgufs = customs.filter { it.kind == CustomModelKind.GGUF_VISION }
    val speechCustoms = customs.filter { it.kind == CustomModelKind.WHISPER_BIN }
    val litert = litertImports.firstOrNull()
    val catalogSpeech = ModelCatalog.PACKS
        .flatMap { it.models }
        .firstOrNull { it.task == ModelTask.SPEECH && it.id in installedCatalogIds }

    val textName = litert?.displayName ?: textGgufs.firstOrNull()?.displayName
    val visionName = when {
        litert != null -> "Built-in (${litert.displayName})"
        else -> visionGgufs.firstOrNull()?.displayName
    }
    val speechName = speechCustoms.firstOrNull()?.displayName ?: catalogSpeech?.displayName

    val warnings = buildList {
        if (litert != null && visionGgufs.isNotEmpty()) {
            add("LiteRT-LM uses built-in vision. GGUF projector is not compatible.")
        } else if (litert == null && visionGgufs.isNotEmpty() && textGgufs.isEmpty()) {
            add("Vision projector needs a matching GGUF text model.")
        } else if (litert == null && visionGgufs.isNotEmpty() && textGgufs.isNotEmpty()) {
            val textFile = textGgufs.first().fileName
            val visionFile = visionGgufs.first().fileName
            val tFamily = modelFamilyToken(textFile)
            val vFamily = modelFamilyToken(visionFile)
            val tSize = modelSizeToken(textFile)
            val vSize = modelSizeToken(visionFile)
            when {
                (tFamily != null && vFamily != null && tFamily != vFamily) ||
                    (tSize != null && vSize != null && tSize != vSize) ->
                    add("Text and vision models do not match. Import a matching projector.")
                tFamily == null || vFamily == null || tSize == null || vSize == null ->
                    add("Check that the vision projector matches the text model.")
            }
        }
    }

    return CustomModelStatus(
        text = CustomModelRoleStatus("Text", textName),
        vision = CustomModelRoleStatus("Vision", visionName),
        speech = CustomModelRoleStatus("Speech", speechName),
        warnings = warnings,
    )
}

/** Selectable tier card: single collapsed 48.dp row with title, size
 *  label right next to it, optional RECOMMENDED chip, and the 48.dp
 *  chevron dropdown pinned flush right. Expanding reveals every model
 *  in the pack below the row. */
@Composable
private fun TierCard(
    name: String,
    recommended: Boolean,
    selected: Boolean,
    meta: String,
    modelRows: List<TierModelRow>,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    var expanded by remember { mutableStateOf(false) }
    EssenciaCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Button
                this.selected = selected
                contentDescription = "$name tier"
            },
        borderColor = if (selected) colors.highlightFill else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = EssenciaSpacing.xxl),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = name,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotEmpty()) {
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                Text(
                    text = meta,
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
            }
            if (recommended) {
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                EssenciaStatusChip(label = "RECOMMENDED")
            }
            Spacer(modifier = Modifier.weight(1f))
            ChevronToggle(
                expanded = expanded,
                contentDescription = if (expanded) {
                    "Hide $name models"
                } else {
                    "Show $name models"
                },
                onToggle = { expanded = !expanded },
            )
        }
        if (expanded && modelRows.isNotEmpty()) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Column(verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs)) {
                modelRows.forEach { row ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = row.name,
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        Text(
                            text = "${row.task} · ${row.size}",
                            color = colors.textMuted,
                            fontSize = EssenciaTypeSizes.small,
                            fontFamily = FontFamily.Monospace,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** Equal-height import card: single collapsed 48.dp row matching
 *  [TierCard], expanding automatically to show detected, missing, and
 *  incompatible custom model roles once the user imports a file. Once
 *  imports exist the card is selectable ([selectable]/[selected]) and
 *  highlights with the same border as [TierCard]. */
@Composable
private fun ImportCard(
    enabled: Boolean,
    selectable: Boolean,
    selected: Boolean,
    status: CustomModelStatus?,
    onImportAnother: () -> Unit,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    EssenciaCard(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                role = Role.Button
                this.selected = selected
                contentDescription = if (selectable) {
                    "Use imported models"
                } else {
                    "Import your own model file"
                }
            }
            .clickable(enabled = enabled, onClick = onClick),
        borderColor = if (selected) colors.highlightFill else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = EssenciaSpacing.xxl),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Import your own model",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
            Text(
                text = "GGUF / LiteRT",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
        }
        if (status != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Column(verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.xs)) {
                listOf(status.text, status.vision, status.speech).forEach { role ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = role.label,
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                            modifier = Modifier.width(56.dp),
                        )
                        Text(
                            text = role.detectedName ?: "Missing",
                            color = if (role.detectedName != null) {
                                colors.textPrimary
                            } else {
                                colors.textMuted
                            },
                            fontSize = EssenciaTypeSizes.small,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaButton(
                label = "Import another file",
                modifier = Modifier.fillMaxWidth(),
                variant = EssenciaButtonVariant.Secondary,
                enabled = enabled,
                onClick = onImportAnother,
            )
        }
    }
}

/** 48.dp chevron dropdown toggle (SettingsLocalAiPage DetailsToggleRow
 *  pattern): raised rounded square, 24.dp chevron rotating 180° when
 *  expanded. Consumes its own taps — the enclosing card's selection tap
 *  never fires from it. */
@Composable
private fun ChevronToggle(
    expanded: Boolean,
    contentDescription: String,
    onToggle: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    Box(
        modifier = Modifier
            .size(EssenciaSpacing.xxl)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clip(RoundedCornerShape(EssenciaRadius.medium))
            .background(colors.surfaceRaised)
            .clickable(onClick = onToggle),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(dev.essencia.mobile.R.drawable.ic_chevron_down),
            contentDescription = null,
            tint = colors.textMuted,
            modifier = Modifier
                .size(24.dp)
                .graphicsLayer { rotationZ = if (expanded) 180f else 0f },
        )
    }
}
