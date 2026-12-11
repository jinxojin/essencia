package dev.essencia.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.essencia.mobile.capture.sharedTextBody
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaEmptyState
import dev.essencia.mobile.components.EssenciaSectionLabel
import dev.essencia.mobile.components.EssenciaStatusChip
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.models.ModelsScreen
import dev.essencia.mobile.capture.sharedTextTitle
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.identity.StoredIdentity
import dev.essencia.mobile.pairing.PairingScreen
import dev.essencia.mobile.sync.SyncService
import dev.essencia.mobile.sync.SyncStateHolder
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CaptureFfi
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_core.generateDeviceIdentity
import uniffi.essencia_core.generateVaultKey
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.generateEndpointSecret
import uniffi.essencia_mobile.newTransportHandle

/** Top-level destinations in the bottom bar. */
private enum class EssenciaDestination(val label: String, val iconRes: Int) {
    Capture("Capture", dev.essencia.mobile.R.drawable.ic_capture),
    Trash("Trash", dev.essencia.mobile.R.drawable.ic_trash),
    Settings("Settings", dev.essencia.mobile.R.drawable.ic_settings),
}

/** Flat bottom navigation: hairline top edge, token surfaces only. */
@Composable
private fun EssenciaBottomBar(
    destination: EssenciaDestination,
    trashCount: Int,
    onSelect: (EssenciaDestination) -> Unit,
) {
    val colors = EssenciaTheme.colors
    Column(modifier = Modifier.background(colors.surfaceRaised)) {
        dev.essencia.mobile.components.EssenciaDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = EssenciaSpacing.sm, vertical = EssenciaSpacing.xs),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceEvenly,
        ) {
            for (tab in EssenciaDestination.entries) {
                val selected = tab == destination
                Column(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(EssenciaRadius.medium))
                        .clickable { onSelect(tab) }
                        .semantics {
                            role = Role.Tab
                            this.selected = selected
                        }
                        .padding(horizontal = EssenciaSpacing.md, vertical = EssenciaSpacing.xs),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                ) {
                    Icon(
                        painter = androidx.compose.ui.res.painterResource(tab.iconRes),
                        contentDescription = tab.label,
                        tint = if (selected) colors.textPrimary else colors.textMuted,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = if (tab == EssenciaDestination.Trash && trashCount > 0) {
                            "Trash ($trashCount)"
                        } else {
                            tab.label
                        },
                        color = if (selected) colors.textPrimary else colors.textMuted,
                        fontSize = EssenciaTypeSizes.caption,
                    )
                }
            }
        }
    }
}

/** Recording timer label, e.g. "1:05" (minutes not wrapped). */
private fun formatElapsed(ms: Long): String {
    val totalSeconds = ms / 1000
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

/** Engine inputs resolved for one Process tap (ADR-0008 slices 3–5). */
private data class ProcessSelection(
    val textModelPath: String,
    val textThreads: Int,
    val speechModelPath: String,
    val visionProjectorPath: String,
    val gateBlocked: Boolean,
)

/** Everything the first-launch open produced, kept as UI state. */
private data class OpenWorkspace(
    val core: CoreHandle,
    val deviceId: String,
    val transport: TransportHandle,
    val secretKeyBase64: String,
    val vaultKeyBase64: String,
    val endpointSecretBase64: String,
)

class MainActivity : ComponentActivity() {

    /** Pending share-sheet text (ACTION_SEND), consumed by the scaffold
     *  screen once the workspace is open. Survives onNewIntent because
     *  launchMode is singleTop. */
    private val sharedTextState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sharedTextState.value = extractSharedText(intent)
        setContent {
            EssenciaTheme(EssenciaPalette.Dark) {
                val colors = EssenciaTheme.colors
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background),
                ) {
                    EssenciaScaffoldScreen(sharedTextState)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sharedTextState.value = extractSharedText(intent)
    }

    private fun extractSharedText(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        return intent.getStringExtra(Intent.EXTRA_TEXT)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }
}

/**
 * First-run workspace screen: loads the Keystore-wrapped device
 * identity + vault key + endpoint secret (creating them on first
 * launch), opens the on-disk workspace DB in `essencia-core`, lists/
 * saves notes, and can start a foreground sync session with the first
 * paired device. QR pairing UI is a later M3 step (see TASKS.md).
 *
 * The Capture button is the screen's single Execute action (Essential
 * Yellow, per the compose-design skill §3); all other colors/spacing
 * come from EssenciaTheme tokens.
 */
@Composable
private fun EssenciaScaffoldScreen(sharedTextState: MutableState<String?>) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    var handle by remember { mutableStateOf<CoreHandle?>(null) }
    var transport by remember { mutableStateOf<TransportHandle?>(null) }
    var deviceId by remember { mutableStateOf<String?>(null) }
    var secretKeyBase64 by remember { mutableStateOf<String?>(null) }
    var vaultKeyBase64 by remember { mutableStateOf<String?>(null) }
    var endpointSecretBase64 by remember { mutableStateOf<String?>(null) }
    var showPairing by remember { mutableStateOf(false) }
    var destination by remember { mutableStateOf(EssenciaDestination.Capture) }
    var trashCount by remember { mutableStateOf(0) }
    var showModels by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf<List<CaptureFfi>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    // Voice recorder (M1): foreground-only while recording.
    val voiceRecorder = remember {
        dev.essencia.mobile.capture.VoiceRecorder(context.applicationContext)
    }
    var recording by remember { mutableStateOf(false) }
    var recordingFile by remember { mutableStateOf<java.io.File?>(null) }
    var recordingElapsedMs by remember { mutableStateOf(0L) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        try {
            val result = withContext(Dispatchers.IO) {
                val store = DeviceIdentityStore(context)
                val loaded = store.load() ?: run {
                    val generated = generateDeviceIdentity()
                    val fresh = StoredIdentity(
                        deviceId = generated.deviceId,
                        secretKeyBase64 = generated.secretKeyBase64,
                        vaultKeyBase64 = generateVaultKey(),
                    )
                    store.save(fresh)
                    fresh
                }
                // Pre-slice-6 installs have no endpoint secret yet:
                // mint and persist one without touching the vault.
                val identity = if (loaded.endpointSecretBase64.isEmpty()) {
                    loaded.copy(endpointSecretBase64 = generateEndpointSecret())
                        .also { store.save(it) }
                } else {
                    loaded
                }
                val dbPath = java.io.File(context.filesDir, "essencia.db").absolutePath
                val opened = CoreHandle.open(dbPath, identity.deviceId, identity.vaultKeyBase64)
                val transportHandle = newTransportHandle(opened, identity.endpointSecretBase64)
                SyncStateHolder.core = opened
                SyncStateHolder.transport = transportHandle
                OpenWorkspace(
                    core = opened,
                    deviceId = identity.deviceId,
                    transport = transportHandle,
                    secretKeyBase64 = identity.secretKeyBase64,
                    vaultKeyBase64 = identity.vaultKeyBase64,
                    endpointSecretBase64 = identity.endpointSecretBase64,
                )
            }
            handle = result.core
            deviceId = result.deviceId
            transport = result.transport
            secretKeyBase64 = result.secretKeyBase64
            vaultKeyBase64 = result.vaultKeyBase64
            endpointSecretBase64 = result.endpointSecretBase64
            notes = withContext(Dispatchers.IO) { result.core.listCaptures(50u) }
            trashCount = withContext(Dispatchers.IO) {
                result.core.listTrashedCaptures(50u).size
            }
        } catch (e: Exception) {
            error = e.message ?: "core failed to open"
        }
    }

    // Share-sheet capture (M1): once the workspace is open, turn any
    // pending ACTION_SEND text into a note, exactly like in-app
    // compose (capture never waits on anything else).
    LaunchedEffect(handle, sharedTextState.value) {
        val text = sharedTextState.value ?: return@LaunchedEffect
        val current = handle ?: return@LaunchedEffect
        try {
            withContext(Dispatchers.IO) {
                current.saveNote(
                    title = sharedTextTitle(text),
                    body = sharedTextBody(text),
                    createdAt = null,
                )
            }
            sharedTextState.value = null
            notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
            notice = "Shared text saved as a note."
        } catch (e: Exception) {
            sharedTextState.value = null
            error = e.message ?: "failed to save shared text"
        }
    }

    // Sync start (ADR-0006 slice 6): resolves the first paired device
    // with a node id and starts the foreground SyncService. On
    // Android 13+ the notification permission is requested at this
    // user-initiated moment, then sync starts either way.
    val startSyncWithFirstPaired: () -> Unit = {
        val current = handle
        if (current != null) {
            scope.launch {
                try {
                    val peer = withContext(Dispatchers.IO) {
                        current.pairedDevices().firstOrNull { it.nodeId != null }
                    }
                    val nodeId = peer?.nodeId
                    if (nodeId == null) {
                        error = "No paired device yet — QR pairing arrives in a later step."
                    } else {
                        val intent = Intent(context, SyncService::class.java)
                            .putExtra(SyncService.EXTRA_PEER_NODE_ID, nodeId)
                        ContextCompat.startForegroundService(context, intent)
                    }
                } catch (e: Exception) {
                    error = e.message ?: "sync failed to start"
                }
            }
        }
    }
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        startSyncWithFirstPaired()
    }
    val needsNotifPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) != PackageManager.PERMISSION_GRANTED

    // Voice recorder (M1): explicit start/stop only, foreground file
    // output; the saved memo is a Voice capture whose Process action
    // transcribes through the speech engine (ADR-0008 slice 4).
    fun startRecording() {
        if (handle == null) return
        scope.launch {
            try {
                val dir = java.io.File(context.filesDir, "audio")
                val file = java.io.File(dir, "voice-${System.currentTimeMillis()}.wav")
                val started = withContext(Dispatchers.IO) { voiceRecorder.start(file) }
                if (!started) {
                    error = "Microphone could not start recording."
                } else {
                    recordingFile = file
                    recordingElapsedMs = 0L
                    recording = true
                }
            } catch (e: Exception) {
                error = e.message ?: "recording failed to start"
            }
        }
    }

    fun stopRecording() {
        val current = handle ?: return
        val file = recordingFile ?: return
        scope.launch {
            try {
                val durationMs = withContext(Dispatchers.IO) { voiceRecorder.stop() }
                recording = false
                recordingFile = null
                recordingElapsedMs = 0L
                val saved = withContext(Dispatchers.IO) {
                    current.saveVoiceNote(
                        title = "Voice note",
                        audioPath = file.absolutePath,
                        durationMs = durationMs.toULong(),
                    )
                }
                notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
                notice = "Voice note saved (${saved.audioDuration ?: ""}). " +
                    "Tap Process to transcribe it on-device."
            } catch (e: Exception) {
                recording = false
                error = e.message ?: "could not save voice note"
            }
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startRecording()
        } else {
            error = "Microphone permission denied — voice notes are unavailable."
        }
    }
    val hasMicPermission = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    LaunchedEffect(recording) {
        while (recording) {
            recordingElapsedMs = voiceRecorder.elapsedMs()
            kotlinx.coroutines.delay(200)
        }
    }

    // Pairing flow (M3): full-screen swap while active.
    if (showPairing) {
        val currentHandle = handle
        val currentSecret = secretKeyBase64
        val currentVault = vaultKeyBase64
        val currentEndpointSecret = endpointSecretBase64
        val currentDeviceId = deviceId
        if (
            currentHandle != null && currentSecret != null && currentVault != null &&
            currentEndpointSecret != null && currentDeviceId != null
        ) {
            PairingScreen(
                core = currentHandle,
                deviceId = currentDeviceId,
                secretKeyBase64 = currentSecret,
                vaultKeyBase64 = currentVault,
                endpointSecretBase64 = currentEndpointSecret,
                onVaultAdopted = { newVault ->
                    scope.launch {
                        try {
                            val reopened = withContext(Dispatchers.IO) {
                                val store = DeviceIdentityStore(context)
                                val current = store.load()
                                    ?: error("identity missing")
                                store.save(current.copy(vaultKeyBase64 = newVault))
                                SyncStateHolder.transport?.shutdown()
                                val dbPath = java.io.File(
                                    context.filesDir,
                                    "essencia.db",
                                ).absolutePath
                                val newCore = CoreHandle.open(
                                    dbPath,
                                    current.deviceId,
                                    newVault,
                                )
                                val newTransport = newTransportHandle(
                                    newCore,
                                    current.endpointSecretBase64,
                                )
                                SyncStateHolder.core = newCore
                                SyncStateHolder.transport = newTransport
                                currentHandle.close()
                                newCore to newTransport
                            }
                            handle = reopened.first
                            transport = reopened.second
                            vaultKeyBase64 = newVault
                            notes = withContext(Dispatchers.IO) {
                                reopened.first.listCaptures(50u)
                            }
                        } catch (e: Exception) {
                            error = e.message ?: "vault adoption failed"
                        }
                    }
                },
                onBack = { showPairing = false },
            )
            return
        }
    }

    if (showModels) {
        ModelsScreen(onBack = { showModels = false }, transport = transport)
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(EssenciaSpacing.lg),
    ) {
        Text("Essencia", fontSize = EssenciaTypeSizes.xl, color = colors.textDisplay)
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "On-device workspace",
            fontSize = EssenciaTypeSizes.small,
            color = colors.textSecondary,
        )
        deviceId?.let { id ->
            Text(
                "DEVICE $id",
                fontSize = EssenciaTypeSizes.caption,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))

        Box(modifier = Modifier.weight(1f)) {
        when (destination) {
            EssenciaDestination.Capture -> {
        EssenciaSectionLabel("CAPTURE")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        EssenciaTextField(
            value = draft,
            onValueChange = { draft = it },
            label = "Note",
            placeholder = "Write a note…",
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Row {
            // The screen's single Execute (Essential Yellow) action.
            EssenciaButton(
                label = "Capture",
                variant = EssenciaButtonVariant.Execute,
                enabled = handle != null && draft.isNotBlank(),
                onClick = {
                    val current = handle ?: return@EssenciaButton
                    val text = draft
                    draft = ""
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                current.saveNote(title = text.take(60), body = text, createdAt = null)
                            }
                            notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
                        } catch (e: Exception) {
                            error = e.message ?: "save failed"
                        }
                    }
                },
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaSectionLabel("VOICE")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (recording) {
                // Signal Red dot: reserved for live recording (design §0.2).
                Box(
                    modifier = Modifier
                        .padding(horizontal = EssenciaSpacing.sm)
                        .size(EssenciaSpacing.sm)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(colors.error),
                )
                Text(
                    text = formatElapsed(recordingElapsedMs),
                    color = colors.textPrimary,
                    fontSize = EssenciaTypeSizes.body,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
                EssenciaButton(
                    label = "Stop",
                    variant = EssenciaButtonVariant.Primary,
                    onClick = { stopRecording() },
                )
            } else {
                EssenciaButton(
                    label = "Record voice",
                    variant = EssenciaButtonVariant.Secondary,
                    enabled = handle != null,
                    onClick = {
                        if (hasMicPermission) {
                            startRecording()
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                )
                Text(
                    "Saved on this phone; nothing uploads.",
                    color = colors.textMuted,
                    fontSize = EssenciaTypeSizes.small,
                    modifier = Modifier.padding(start = EssenciaSpacing.md),
                )
            }
        }

        if (error != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaBanner(
                message = error ?: "",
                tone = EssenciaBannerTone.Error,
            )
        }
        notice?.let { msg ->
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            EssenciaBanner(message = msg)
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        EssenciaSectionLabel("NOTES")
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        if (notes.isEmpty()) {
            EssenciaEmptyState(
                title = "No notes yet",
                body = "Capture a note above. It is saved on this phone first.",
            )
        } else {
            LazyColumn {
                items(notes) { note ->
                    EssenciaCard {
                        Text(note.title, color = colors.textPrimary, fontSize = EssenciaTypeSizes.body)
                        if (note.body.isNotBlank()) {
                            Text(note.body, color = colors.textSecondary, fontSize = EssenciaTypeSizes.small)
                        }
                        if (note.summary.isNotBlank() && note.summary != note.title) {
                            Text(note.summary, color = colors.textSecondary, fontSize = EssenciaTypeSizes.small)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                note.hlc,
                                color = colors.textMuted,
                                fontSize = EssenciaTypeSizes.caption,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(fontFeatureSettings = "tnum"),
                            )
                            if (note.kind == "voice") {
                                EssenciaStatusChip(
                                    label = "VOICE ${note.audioDuration ?: ""}".trim(),
                                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                                )
                            }
                            if (note.aiStatus != "idle") {
                                EssenciaStatusChip(
                                    label = "AI ${note.aiStatus.uppercase()}",
                                    modifier = Modifier.padding(start = EssenciaSpacing.sm),
                                )
                            }
                            Spacer(modifier = Modifier.weight(1f))
                            EssenciaButton(
                                label = "Process",
                                variant = EssenciaButtonVariant.Ghost,
                                enabled = transport != null,
                                onClick = {
                                    val currentTransport = transport ?: return@EssenciaButton
                                    val currentHandle = handle ?: return@EssenciaButton
                                    scope.launch {
                                        try {
                                            val blobDir = java.io.File(
                                                context.filesDir,
                                                "blobs",
                                            ).absolutePath
                                            // Native engines (ADR-0008
                                            // slices 3-4): pass the registry's
                                            // installed text/speech models only
                                            // when this CPU passes the feature
                                            // gate; otherwise empty paths ->
                                            // honest deterministic fallback.
                                            val selection = withContext(Dispatchers.IO) {
                                                val registry = dev.essencia.mobile.models
                                                    .ModelRegistry(context)
                                                val resolvedText = registry.resolvedModelPath(
                                                    dev.essencia.mobile.models.ModelTask.TEXT,
                                                )
                                                val resolvedSpeech = registry.resolvedModelPath(
                                                    dev.essencia.mobile.models.ModelTask.SPEECH,
                                                )
                                                val resolvedVision = registry.resolvedModelPath(
                                                    dev.essencia.mobile.models.ModelTask.VISION,
                                                )
                                                val supported = dev.essencia.mobile.models
                                                    .NativeCpuGate.deviceSupported()
                                                val gateBlocked = !supported &&
                                                    (
                                                        resolvedText != null ||
                                                            resolvedSpeech != null ||
                                                            resolvedVision != null
                                                        )
                                                ProcessSelection(
                                                    textModelPath = if (
                                                        resolvedText != null && supported
                                                    ) {
                                                        resolvedText
                                                    } else {
                                                        ""
                                                    },
                                                    textThreads = if (
                                                        resolvedText != null && supported
                                                    ) {
                                                        registry.benchThreads
                                                    } else {
                                                        0
                                                    },
                                                    speechModelPath = if (
                                                        resolvedSpeech != null && supported
                                                    ) {
                                                        resolvedSpeech
                                                    } else {
                                                        ""
                                                    },
                                                    visionProjectorPath = if (
                                                        resolvedVision != null && supported
                                                    ) {
                                                        resolvedVision
                                                    } else {
                                                        ""
                                                    },
                                                    gateBlocked = gateBlocked,
                                                )
                                            }
                                            val outcome = withContext(Dispatchers.IO) {
                                                currentTransport.processAndApplyCapture(
                                                    note.id,
                                                    blobDir,
                                                    selection.textModelPath,
                                                    selection.textThreads.toUInt(),
                                                    selection.speechModelPath,
                                                    selection.visionProjectorPath,
                                                )
                                            }
                                            notes = withContext(Dispatchers.IO) {
                                                currentHandle.listCaptures(50u)
                                            }
                                            notice = "Processed (${outcome.mode}, " +
                                                "${outcome.aiStatus}, " +
                                                "${outcome.tasksCreated} task(s) created)." +
                                                if (selection.gateBlocked) {
                                                    " Fallback used: this device lacks the " +
                                                        "ARM features the engine needs."
                                                } else {
                                                    ""
                                                }
                                        } catch (e: Exception) {
                                            error = e.message ?: "processing failed"
                                        }
                                    }
                                },
                            )
                            EssenciaButton(
                                label = "Trash",
                                variant = EssenciaButtonVariant.Ghost,
                                enabled = handle != null,
                                onClick = {
                                    val current = handle ?: return@EssenciaButton
                                    scope.launch {
                                        try {
                                            withContext(Dispatchers.IO) {
                                                current.trashCapture(note.id)
                                            }
                                            notes = withContext(Dispatchers.IO) {
                                                current.listCaptures(50u)
                                            }
                                            trashCount += 1
                                            notice = "Moved to Trash."
                                        } catch (e: Exception) {
                                            error = e.message ?: "could not trash note"
                                        }
                                    }
                                },
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                }
            }
            }
            }
            EssenciaDestination.Trash -> {
                val current = handle
                if (current != null) {
                    dev.essencia.mobile.trash.TrashScreen(
                        core = current,
                        onChanged = {
                            scope.launch {
                                val refreshed = withContext(Dispatchers.IO) {
                                    current.listCaptures(50u) to
                                        current.listTrashedCaptures(50u).size
                                }
                                notes = refreshed.first
                                trashCount = refreshed.second
                            }
                        },
                    )
                } else {
                    Text(
                        "Opening workspace…",
                        color = colors.textSecondary,
                        fontSize = EssenciaTypeSizes.small,
                    )
                }
            }
            EssenciaDestination.Settings -> {
                dev.essencia.mobile.settings.SettingsScreen(
                    core = handle,
                    deviceId = deviceId,
                    transportReady = transport != null,
                    trashCount = trashCount,
                    onSyncNow = {
                        if (needsNotifPermission) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            startSyncWithFirstPaired()
                        }
                    },
                    onOpenPairing = { showPairing = true },
                    onOpenModels = { showModels = true },
                    onOpenTrash = { destination = EssenciaDestination.Trash },
                )
            }
        }
        }
        EssenciaBottomBar(
            destination = destination,
            trashCount = trashCount,
            onSelect = { destination = it },
        )
    }
}
