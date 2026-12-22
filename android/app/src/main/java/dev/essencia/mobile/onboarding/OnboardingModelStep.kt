package dev.essencia.mobile.onboarding

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.models.LiteRtImport
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.STANDARD_TIER_SPEECH_MODEL_ID
import dev.essencia.mobile.models.formatModelSize
import dev.essencia.mobile.openableDisplayName
import dev.essencia.mobile.setup.SettingsCardDescription
import dev.essencia.mobile.setup.SettingsCardTitle
import dev.essencia.mobile.setup.formatBytes
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Step 1 — Local Models (ADR-0108 phase 4): Lite vs Standard tier cards
 * with the [recommendOnboardingTier] badge, honest size copy computed
 * from the real catalog/preset constants, a metered-network / free-space
 * callout from [OnboardingHardware.probeHardwareProfile], an "import own
 * model" SAF path reusing the controller's importers, and the one Primary
 * CTA — "Download & continue" starts the tier install on the
 * scaffold-hoisted controller (non-blocking) and the tour advances
 * immediately; the shell bar carries progress from there. When every
 * file of the selected tier is already on disk the CTA flips to a plain
 * "Continue" (and the free-space warning hides). "Set up AI later" is the
 * quiet Ghost.
 */
@Composable
internal fun OnboardingModelStep(
    controller: ModelsController,
    onContinue: () -> Unit,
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

    var selectedTier by remember { mutableStateOf<OnboardingTier?>(null) }
    val tier = selectedTier ?: recommended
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
        meta = litePack?.let { "${formatModelSize(it.totalSizeBytes)} · Whisper base included · Runs on modest phones" }
            ?: "Whisper base included",
        onClick = { selectedTier = OnboardingTier.LITE },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    TierCard(
        name = "Standard",
        recommended = recommended == OnboardingTier.STANDARD,
        selected = tier == OnboardingTier.STANDARD,
        meta = "${formatModelSize(standardBytes)} · Gemma 4 E2B + Whisper base · 8 GB+ RAM recommended",
        onClick = { selectedTier = OnboardingTier.STANDARD },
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
        val selectedBytes = when (tier) {
            OnboardingTier.LITE -> litePack?.totalSizeBytes
            OnboardingTier.STANDARD -> standardBytes
            null -> null
        }
        if (profile.freeStorageBytes > 0 && selectedBytes != null &&
            profile.freeStorageBytes < selectedBytes && !tierAlreadyInstalled
        ) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaBanner(
                message = "Only ${formatBytes(profile.freeStorageBytes)} free — " +
                    "${formatModelSize(selectedBytes)} needed for this tier.",
                tone = EssenciaBannerTone.Warning,
            )
        }
    }

    Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
    EssenciaButton(
        label = "Import your own model file",
        modifier = Modifier.fillMaxWidth(),
        variant = EssenciaButtonVariant.Secondary,
        enabled = !downloadBusy,
        onClick = { importLauncher.launch(arrayOf("*/*")) },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaButton(
        label = if (tierAlreadyInstalled) "Continue" else "Download & continue",
        modifier = Modifier.fillMaxWidth(),
        variant = EssenciaButtonVariant.Primary,
        enabled = !downloadBusy && tier != null,
        onClick = {
            when (tier) {
                // installLiteTier always queues the pack's missing
                // files — usePack would no-op on the fresh-install
                // default (ADR-0108 phase 4 fix).
                OnboardingTier.LITE -> controller.installLiteTier()
                OnboardingTier.STANDARD -> controller.installStandardTier()
                null -> Unit
            }
            onContinue()
        },
    )
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    EssenciaButton(
        label = "Set up AI later",
        modifier = Modifier.fillMaxWidth(),
        variant = EssenciaButtonVariant.Ghost,
        onClick = onContinue,
    )
}

/** Selectable tier card: body SemiBold name + RECOMMENDED mono chip on
 *  the title row, one bounded meta line under it. The selection shows as
 *  a `highlightFill` hairline border (tokens only) + selected semantics. */
@Composable
private fun TierCard(
    name: String,
    recommended: Boolean,
    selected: Boolean,
    meta: String,
    onClick: () -> Unit,
) {
    val colors = EssenciaTheme.colors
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = name,
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (recommended) {
                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                EssenciaStatusChip(label = "RECOMMENDED")
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            text = meta,
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
