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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.identity.StoredIdentity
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

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EssenciaTheme(EssenciaPalette.Dark) {
                val colors = EssenciaTheme.colors
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background),
                ) {
                    EssenciaScaffoldScreen()
                }
            }
        }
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
private fun EssenciaScaffoldScreen() {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    var handle by remember { mutableStateOf<CoreHandle?>(null) }
    var transport by remember { mutableStateOf<TransportHandle?>(null) }
    var deviceId by remember { mutableStateOf<String?>(null) }
    var notes by remember { mutableStateOf<List<CaptureFfi>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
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
                Triple(opened, identity.deviceId, transportHandle)
            }
            handle = result.first
            deviceId = result.second
            transport = result.third
            notes = withContext(Dispatchers.IO) { result.first.listCaptures(50u) }
        } catch (e: Exception) {
            error = e.message ?: "core failed to open"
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
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))

        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text("Note") },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(EssenciaRadius.small),
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Row {
            Button(
                enabled = handle != null && draft.isNotBlank(),
                shape = RoundedCornerShape(EssenciaRadius.small),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.essentialYellow,
                    contentColor = colors.essentialYellowInk,
                ),
                onClick = {
                    val current = handle ?: return@Button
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
            ) { Text("Capture") }
            TextButton(
                enabled = handle != null && notes.isNotEmpty(),
                colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                onClick = {
                    val current = handle ?: return@TextButton
                    scope.launch {
                        try {
                            val newest = notes.first()
                            withContext(Dispatchers.IO) { current.deleteCapture(newest.id) }
                            notes = withContext(Dispatchers.IO) { current.listCaptures(50u) }
                        } catch (e: Exception) {
                            error = e.message ?: "delete failed"
                        }
                    }
                },
            ) { Text("Delete newest") }
            TextButton(
                enabled = handle != null && transport != null,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.textPrimary),
                onClick = {
                    if (needsNotifPermission) {
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        startSyncWithFirstPaired()
                    }
                },
            ) { Text("Sync now") }
        }

        if (error != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.smd))
            Text(
                error ?: "",
                color = colors.error,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
            )
        }

        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        LazyColumn {
            items(notes) { note ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surface, RoundedCornerShape(EssenciaRadius.medium))
                        .padding(EssenciaSpacing.smd),
                ) {
                    Text(note.title, color = colors.textPrimary, fontSize = EssenciaTypeSizes.body)
                    if (note.body.isNotBlank()) {
                        Text(note.body, color = colors.textSecondary, fontSize = EssenciaTypeSizes.small)
                    }
                    Text(
                        note.hlc,
                        color = colors.textMuted,
                        fontSize = EssenciaTypeSizes.caption,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            }
        }
    }
}
