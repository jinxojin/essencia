package dev.essencia.mobile.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.capture.SherpaOnnxSpeakerDiarizer
import dev.essencia.mobile.capture.VoiceRecorder
import dev.essencia.mobile.capture.encodeEmbeddingBytes
import dev.essencia.mobile.components.ADW_ROW_PAD_H
import dev.essencia.mobile.components.ADW_ROW_PAD_V
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwSwitchRow
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaPill
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.models.ModelCatalog
import dev.essencia.mobile.models.ModelsController
import dev.essencia.mobile.models.TapeKindPreference
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.io.File
import java.time.Instant
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.EnrollmentCandidateFfi
import uniffi.essencia_core.SpeakerProfileFfi

/**
 * Tape settings (ADR-0112 Slices 1–3): ships only real, wired controls.
 * 1. Speaker separation: `Identify speakers` switch + ~32 MB model pack
 *    download / progress / cancel / confirmation-gated delete.
 * 2. Processing: `Default tape type` override (non-Auto skips classification).
 * 3. Your voice: enroll from recent voice notes (medoid consensus) or a
 *    10-second live sample, with honest counts and confirmation-gated forget.
 * 4. Saved voices: live view of `speaker_profiles` with Rename and
 *    confirmation-gated Forget.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsTapePage(
    core: CoreHandle?,
    modelsController: ModelsController,
    tapeKindDefault: TapeKindPreference,
    onTapeKindDefaultChange: (TapeKindPreference) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelsState by modelsController.state.collectAsState()
    var profiles by remember { mutableStateOf<List<SpeakerProfileFfi>>(emptyList()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var renameTarget by remember { mutableStateOf<SpeakerProfileFfi?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var renameError by remember { mutableStateOf<String?>(null) }
    var forgetTarget by remember { mutableStateOf<SpeakerProfileFfi?>(null) }
    var confirmDeleteModels by remember { mutableStateOf(false) }
    // "Your voice" enrollment (ADR-0112 Slice 3): honest counts only — the
    // status line reports exactly what the consensus enrolled and skipped.
    val selfProfile = profiles.firstOrNull { it.isSelf }
    var enrollBusy by remember { mutableStateOf(false) }
    var enrollStatus by remember { mutableStateOf<String?>(null) }
    var recordSample by remember { mutableStateOf(false) }

    LaunchedEffect(core, refreshTick) {
        profiles = withContext(Dispatchers.IO) {
            runCatching { core?.listSpeakerProfiles().orEmpty() }.getOrDefault(emptyList())
        }
    }

    fun enrollFromVoiceNotes() {
        val currentCore = core ?: return
        val embModel = File(
            context.filesDir,
            "models/" + ModelCatalog.DIARIZATION_EMBEDDING_MODEL.fileName,
        )
        if (!embModel.isFile) return
        enrollBusy = true
        enrollStatus = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val notes = currentCore.listCaptures(500u).filter { cap ->
                        cap.kind == "voice" &&
                            !cap.audioPath.isNullOrBlank() &&
                            !cap.tags.any { tag ->
                                tag.equals("tape", true) || tag.equals("meeting", true)
                            } &&
                            (cap.audioDuration?.let(::parseDurationSeconds) ?: 0L) >= 5L &&
                            File(cap.audioPath!!).isFile
                    }.take(ENROLL_MAX_NOTES)
                    if (notes.isEmpty()) {
                        return@runCatching EnrollOutcome(EnrollOutcome.Kind.NO_NOTES)
                    }
                    val diarizer = SherpaOnnxSpeakerDiarizer()
                    val candidates = notes.mapNotNull { note ->
                        val vector = runCatching {
                            diarizer.extractVoiceEmbedding(
                                embModel.absolutePath,
                                note.audioPath!!,
                            )
                        }.getOrNull() ?: return@mapNotNull null
                        EnrollmentCandidateFfi(
                            embedding = vector.toList(),
                            captureId = note.id,
                        )
                    }
                    if (candidates.isEmpty()) {
                        return@runCatching EnrollOutcome.UNREADABLE
                    }
                    val consensus = currentCore.selectEnrollmentCentroid(candidates, null)
                        ?: return@runCatching EnrollOutcome(EnrollOutcome.Kind.DISAGREE)
                    val targetName = selfProfile?.displayName?.takeIf { it.isNotBlank() } ?: "You"
                    val profileId = selfProfile?.id ?: java.util.UUID.randomUUID().toString()
                    currentCore.upsertSpeakerProfile(
                        id = profileId,
                        displayName = targetName,
                        isSelf = true,
                        embeddingBytes = encodeEmbeddingBytes(consensus.centroid),
                        sampleCount = consensus.inlierCount,
                        now = Instant.now().toString(),
                    )
                    EnrollOutcome(
                        EnrollOutcome.Kind.OK,
                        inliers = consensus.inlierCount.toInt(),
                        total = notes.size,
                        skipped = (notes.size - consensus.inlierCount.toInt()).coerceAtLeast(0),
                    )
                }
            }
            enrollBusy = false
            enrollStatus = when (val result = outcome.getOrNull()) {
                null, EnrollOutcome.UNREADABLE -> "Could not read the voice notes. Try again."
                EnrollOutcome.NO_NOTES ->
                    "No voice notes of 5 seconds or more yet. Record a sample instead."
                EnrollOutcome.DISAGREE -> "The samples disagree. Record a new sample."
                else -> {
                    refreshTick++
                    if (result.skipped > 0) {
                        "Enrolled from ${result.inliers} of ${result.total} samples " +
                            "(${result.skipped} skipped)."
                    } else {
                        "Enrolled from ${result.inliers} of ${result.total} samples."
                    }
                }
            }
        }
    }

    fun enrollSample(file: File) {
        val currentCore = core ?: return
        val embModel = File(
            context.filesDir,
            "models/" + ModelCatalog.DIARIZATION_EMBEDDING_MODEL.fileName,
        )
        recordSample = false
        enrollBusy = true
        enrollStatus = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val vector = SherpaOnnxSpeakerDiarizer().extractVoiceEmbedding(
                        embModel.absolutePath,
                        file.absolutePath,
                    )
                    val targetName = selfProfile?.displayName?.takeIf { it.isNotBlank() } ?: "You"
                    currentCore.rememberSpeakerVoice(
                        existingProfileId = selfProfile?.id,
                        displayName = targetName,
                        isSelf = true,
                        embeddingBytes = encodeEmbeddingBytes(vector.toList()),
                        now = Instant.now().toString(),
                    )
                }
            }
            runCatching { file.delete() }
            enrollBusy = false
            enrollStatus = if (outcome.isSuccess) {
                refreshTick++
                "Voice sample enrolled."
            } else {
                "Could not save the sample. Try again."
            }
        }
    }

    val otherDownloadActive = modelsState.downloadingId != null ||
        modelsState.litertDownloading ||
        modelsState.embeddingDownloading

    Column {
        AdwPreferencesGroup(title = "Speaker separation") {
            AdwSwitchRow(
                title = "Identify speakers",
                subtitle = "Separates voices into speakers locally on-device (~32 MB models).",
                checked = modelsState.tapeDiarizationEnabled,
                onCheckedChange = { enabled ->
                    modelsController.setTapeDiarizationEnabled(enabled)
                },
            )
            EssenciaDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Speaker models",
                            color = colors.textPrimary,
                            fontSize = EssenciaTypeSizes.body,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Text(
                            text = "pyannote-segmentation-3.0 + WeSpeaker ResNet34-LM (~32 MB)",
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                        )
                    }
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    when {
                        modelsState.diarizationDownloading -> {
                            AdwButton(
                                label = "Cancel",
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { modelsController.cancelDownloads() },
                            )
                        }
                        modelsState.diarizationInstalled -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(colors.surfaceRaised)
                                        .border(1.dp, colors.dividerSubtle, CircleShape)
                                        .padding(
                                            horizontal = EssenciaSpacing.sm,
                                            vertical = EssenciaSpacing.xs,
                                        ),
                                ) {
                                    Text(
                                        text = "Installed",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.caption,
                                    )
                                }
                                Spacer(modifier = Modifier.width(EssenciaSpacing.xs))
                                AdwButton(
                                    label = "Delete",
                                    variant = EssenciaButtonVariant.Ghost,
                                    onClick = { confirmDeleteModels = true },
                                )
                            }
                        }
                        else -> {
                            AdwButton(
                                label = "Download",
                                variant = EssenciaButtonVariant.Secondary,
                                enabled = !otherDownloadActive,
                                onClick = {
                                    modelsController.downloadDiarizationModels(
                                        enableOnSuccess = false,
                                    )
                                },
                            )
                        }
                    }
                }
                if (modelsState.diarizationDownloading) {
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    val pct = (modelsState.diarizationProgress.coerceIn(0f, 1f) * 100f)
                        .roundToInt()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(EssenciaSpacing.sm)
                                .clip(CircleShape)
                                .background(colors.surfaceRaised)
                                .border(1.dp, colors.dividerSubtle, CircleShape),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(
                                        modelsState.diarizationProgress.coerceIn(0.02f, 1f),
                                    )
                                    .height(EssenciaSpacing.sm)
                                    .clip(CircleShape)
                                    .background(colors.essentialYellow),
                            )
                        }
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        Text(
                            text = "$pct%",
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.caption,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                modelsState.diarizationError?.let { errorText ->
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    EssenciaBanner(
                        message = errorText,
                        tone = EssenciaBannerTone.Error,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
        AdwPreferencesGroup(title = "Processing") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V),
            ) {
                Text(
                    text = "Default tape type",
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                Text(
                    text = "Auto detects meetings, lectures, and interviews. Choose a fixed type to skip classification.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
                CompositionLocalProvider(
                    LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm),
                    ) {
                        TapeKindPreference.entries.forEach { option ->
                            EssenciaPill(
                                label = option.label,
                                selected = option == tapeKindDefault,
                                onClick = { onTapeKindDefaultChange(option) },
                                compact = true,
                                tightHeight = true,
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
        AdwPreferencesGroup(title = "Your voice") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V),
            ) {
                Text(
                    text = "Teach Essencia your voice from recent voice notes, or capture a 10-second sample.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                when {
                    enrollBusy -> {
                        Text(
                            text = "Enrolling…",
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                        )
                    }
                    selfProfile != null -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(colors.surfaceRaised)
                                    .border(1.dp, colors.dividerSubtle, CircleShape)
                                    .padding(
                                        horizontal = EssenciaSpacing.sm,
                                        vertical = EssenciaSpacing.xs,
                                    ),
                            ) {
                                Text(
                                    text = "Enrolled",
                                    color = colors.textSecondary,
                                    fontSize = EssenciaTypeSizes.caption,
                                )
                            }
                            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                            Text(
                                text = "${selfProfile.sampleCount} " +
                                    if (selfProfile.sampleCount == 1u) "sample" else "samples",
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                            )
                            Spacer(modifier = Modifier.weight(1f))
                            AdwButton(
                                label = "Forget",
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { forgetTarget = selfProfile },
                            )
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        if (modelsState.diarizationInstalled) {
                            Row(horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.sm)) {
                                AdwButton(
                                    label = "Re-enroll",
                                    variant = EssenciaButtonVariant.Secondary,
                                    onClick = { enrollFromVoiceNotes() },
                                )
                                AdwButton(
                                    label = "Capture again",
                                    variant = EssenciaButtonVariant.Ghost,
                                    onClick = { recordSample = true },
                                )
                            }
                        } else {
                            Text(
                                text = "Install the speaker models above to re-enroll.",
                                color = colors.textSecondary,
                                fontSize = EssenciaTypeSizes.small,
                            )
                        }
                    }
                    !modelsState.diarizationInstalled -> {
                        Text(
                            text = "Install the speaker models above, then enroll your voice.",
                            color = colors.textSecondary,
                            fontSize = EssenciaTypeSizes.small,
                        )
                    }
                    else -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AdwButton(
                                label = "Enroll from voice notes",
                                variant = EssenciaButtonVariant.Secondary,
                                onClick = { enrollFromVoiceNotes() },
                            )
                            Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                            AdwButton(
                                label = "Capture 10 seconds",
                                variant = EssenciaButtonVariant.Ghost,
                                onClick = { recordSample = true },
                            )
                        }
                    }
                }
                enrollStatus?.let { statusText ->
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Text(
                        text = statusText,
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.mlg))
        AdwPreferencesGroup(title = "Saved voices") {
            if (profiles.isEmpty()) {
                Text(
                    text = "No saved voices yet. Named speakers from your tapes appear here.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V),
                )
            } else {
                profiles.forEachIndexed { index, profile ->
                    if (index > 0) {
                        EssenciaDivider()
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ADW_ROW_PAD_H, vertical = ADW_ROW_PAD_V),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = profile.displayName,
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (profile.isSelf) {
                                Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(colors.surfaceRaised)
                                        .border(1.dp, colors.dividerSubtle, CircleShape)
                                        .padding(
                                            horizontal = EssenciaSpacing.sm,
                                            vertical = EssenciaSpacing.xs,
                                        ),
                                ) {
                                    Text(
                                        text = "You",
                                        color = colors.textSecondary,
                                        fontSize = EssenciaTypeSizes.caption,
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                        AdwButton(
                            label = "Rename",
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = {
                                renameTarget = profile
                                renameDraft = profile.displayName
                                renameError = null
                            },
                        )
                        Spacer(modifier = Modifier.width(EssenciaSpacing.xs))
                        AdwButton(
                            label = "Forget",
                            variant = EssenciaButtonVariant.Ghost,
                            onClick = { forgetTarget = profile },
                        )
                    }
                }
            }
        }
    }

    if (confirmDeleteModels) {
        EssenciaModalSheet(onDismiss = { confirmDeleteModels = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.md),
            ) {
                Text(
                    text = "Delete speaker models?",
                    color = colors.textDisplay,
                    fontSize = EssenciaTypeSizes.md,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    text = "Essencia deletes the downloaded speaker models (~32 MB) and turns off Identify speakers. You can download them again later.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.body,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md, Alignment.End),
                ) {
                    AdwButton(
                        label = "Close",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = { confirmDeleteModels = false },
                    )
                    AdwButton(
                        label = "Delete",
                        variant = EssenciaButtonVariant.Destructive,
                        onClick = {
                            confirmDeleteModels = false
                            modelsController.deleteDiarizationModels()
                        },
                    )
                }
            }
        }
    }

    renameTarget?.let { target ->
        EssenciaModalSheet(onDismiss = { renameTarget = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.md),
            ) {
                Text(
                    text = "Rename speaker",
                    color = colors.textDisplay,
                    fontSize = EssenciaTypeSizes.md,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                EssenciaTextField(
                    value = renameDraft,
                    onValueChange = {
                        renameDraft = it
                        renameError = null
                    },
                    placeholder = "Speaker name",
                    label = "Name",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                renameError?.let { errorText ->
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                    Text(
                        text = errorText,
                        color = colors.accentText,
                        fontSize = EssenciaTypeSizes.small,
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md, Alignment.End),
                ) {
                    AdwButton(
                        label = "Close",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = { renameTarget = null },
                    )
                    AdwButton(
                        label = "Save",
                        variant = EssenciaButtonVariant.Primary,
                        onClick = {
                            val trimmed = renameDraft.trim()
                            if (trimmed.isEmpty()) {
                                renameError = "Enter a name, then tap Save."
                                return@AdwButton
                            }
                            val currentCore = core ?: run {
                                renameTarget = null
                                return@AdwButton
                            }
                            scope.launch {
                                val error = withContext(Dispatchers.IO) {
                                    runCatching {
                                        currentCore.renameSpeakerProfile(
                                            id = target.id,
                                            newDisplayName = trimmed,
                                            now = Instant.now().toString(),
                                        )
                                    }.exceptionOrNull()
                                }
                                if (error != null) {
                                    renameError = "Rename failed. Try again."
                                } else {
                                    renameTarget = null
                                    refreshTick++
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    forgetTarget?.let { target ->
        EssenciaModalSheet(onDismiss = { forgetTarget = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.md),
            ) {
                Text(
                    text = "Forget saved voice?",
                    color = colors.textDisplay,
                    fontSize = EssenciaTypeSizes.md,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    text = "Essencia deletes the saved voiceprint for ${target.displayName}. Existing transcripts stay unchanged.",
                    color = colors.textSecondary,
                    fontSize = EssenciaTypeSizes.body,
                )
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md, Alignment.End),
                ) {
                    AdwButton(
                        label = "Close",
                        variant = EssenciaButtonVariant.Ghost,
                        onClick = { forgetTarget = null },
                    )
                    AdwButton(
                        label = "Forget",
                        variant = EssenciaButtonVariant.Destructive,
                        onClick = {
                            val currentCore = core ?: run {
                                forgetTarget = null
                                return@AdwButton
                            }
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        currentCore.deleteSpeakerProfile(
                                            id = target.id,
                                            now = Instant.now().toString(),
                                        )
                                    }
                                }
                                forgetTarget = null
                                refreshTick++
                            }
                        },
                    )
                }
            }
        }
    }

    if (recordSample) {
        RecordVoiceSampleSheet(
            onDismiss = { recordSample = false },
            onRecorded = { file, _ -> enrollSample(file) },
        )
    }
}

/** 10-second enrollment sample sheet (ADR-0112 Slice 3): live RMS meter,
 *  auto-stop at 10 s, honest minimum-length check before the parent saves.
 *  Dismiss always stops the mic and never leaves a live recording. */
@Composable
private fun RecordVoiceSampleSheet(
    onDismiss: () -> Unit,
    onRecorded: (File, Long) -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val recorder = remember { VoiceRecorder(context) }
    var recording by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableStateOf(0L) }
    var level by remember { mutableStateOf(0f) }
    var sampleFile by remember { mutableStateOf<File?>(null) }
    var submitted by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { recorder.stop() }
            if (!submitted) {
                sampleFile?.let { file -> runCatching { file.delete() } }
            }
        }
    }

    fun startRecording() {
        val file = File(
            context.filesDir,
            "audio/voice-sample-${System.currentTimeMillis()}.wav",
        )
        if (!recorder.start(file)) {
            error = "Microphone unavailable. Check the mic permission."
            return
        }
        sampleFile = file
        recording = true
        started = true
        elapsedMs = 0L
        level = 0f
        error = null
    }

    fun submitRecording() {
        recording = false
        val durationMs = recorder.stop()
        val file = sampleFile
        if (durationMs < 6_000L) {
            if (file != null) runCatching { file.delete() }
            sampleFile = null
            started = false
            error = "Too short. Capture at least 6 seconds."
            return
        }
        if (file != null) {
            submitted = true
            onRecorded(file, durationMs)
        }
    }

    LaunchedEffect(recording) {
        while (recording) {
            elapsedMs = recorder.elapsedMs()
            level = recorder.inputLevel
            if (elapsedMs >= 10_000L) {
                submitRecording()
                break
            }
            delay(50)
        }
    }

    EssenciaModalSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.md),
        ) {
            Text(
                text = "Capture 10 seconds",
                color = colors.textDisplay,
                fontSize = EssenciaTypeSizes.md,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                text = "Read any sentence for 10 seconds. Essencia needs at least 6 seconds of speech.",
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.body,
            )
            if (started || recording) {
                Spacer(modifier = Modifier.height(EssenciaSpacing.md))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(EssenciaSpacing.sm)
                            .clip(CircleShape)
                            .background(colors.surfaceRaised)
                            .border(1.dp, colors.dividerSubtle, CircleShape),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(level.coerceIn(0.02f, 1f))
                                .height(EssenciaSpacing.sm)
                                .clip(CircleShape)
                                .background(colors.essentialYellow),
                        )
                    }
                    Spacer(modifier = Modifier.width(EssenciaSpacing.sm))
                    Text(
                        text = "${elapsedMs / 1_000}s",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            error?.let { errorText ->
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                Text(
                    text = errorText,
                    color = colors.accentText,
                    fontSize = EssenciaTypeSizes.small,
                )
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md, Alignment.End),
            ) {
                AdwButton(
                    label = "Close",
                    variant = EssenciaButtonVariant.Ghost,
                    onClick = onDismiss,
                )
                if (recording) {
                    AdwButton(
                        label = "Stop",
                        variant = EssenciaButtonVariant.Primary,
                        onClick = { submitRecording() },
                    )
                } else {
                    AdwButton(
                        label = if (started) "Record again" else "Start",
                        variant = EssenciaButtonVariant.Secondary,
                        onClick = { startRecording() },
                    )
                }
            }
        }
    }
}

/** Honest outcome of one voice-note enrollment pass (ADR-0112 Slice 3). */
private data class EnrollOutcome(
    val kind: Kind,
    val inliers: Int = 0,
    val total: Int = 0,
    val skipped: Int = 0,
) {
    enum class Kind { NO_NOTES, DISAGREE, UNREADABLE, OK }

    companion object {
        val NO_NOTES = EnrollOutcome(Kind.NO_NOTES)
        val DISAGREE = EnrollOutcome(Kind.DISAGREE)
        val UNREADABLE = EnrollOutcome(Kind.UNREADABLE)
    }
}

/** Most recent voice notes one enrollment pass may read. */
private const val ENROLL_MAX_NOTES = 8

/** Parses the core "MM:SS" / "H:MM:SS" duration label into seconds. */
private fun parseDurationSeconds(label: String): Long {
    val parts = label.split(":").mapNotNull { it.toLongOrNull() }
    return when (parts.size) {
        2 -> parts[0] * 60 + parts[1]
        3 -> parts[0] * 3_600 + parts[1] * 60 + parts[2]
        1 -> parts[0]
        else -> 0
    }
}
