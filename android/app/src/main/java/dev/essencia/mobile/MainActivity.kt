package dev.essencia.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.text.font.FontFamily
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
 * Scaffold screen proving the Rust core end-to-end from Kotlin:
 * generates an in-memory identity/vault, opens an in-memory workspace,
 * saves notes, and lists them back. **Data is lost on restart** — the
 * real shell persists identity in Keystore-wrapped storage and the DB
 * on disk (M1 proper; see android/README.md).
 *
 * The Capture button is the screen's single Execute action (Essential
 * Yellow, per the compose-design skill §3); all other colors/spacing
 * come from EssenciaTheme tokens.
 */
@Composable
private fun EssenciaScaffoldScreen() {
    val colors = EssenciaTheme.colors
    var handle by remember { mutableStateOf<CoreHandle?>(null) }
    var notes by remember { mutableStateOf<List<CaptureFfi>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        try {
            val opened = withContext(Dispatchers.IO) {
                val identity = generateDeviceIdentity()
                CoreHandle.openInMemory(identity.deviceId, generateVaultKey())
            }
            handle = opened
            notes = withContext(Dispatchers.IO) { opened.listCaptures(50u) }
        } catch (e: Exception) {
            error = e.message ?: "core failed to open"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(EssenciaSpacing.lg),
    ) {
        Text("Essencia", fontSize = EssenciaTypeSizes.xl, color = colors.textDisplay)
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            "Scaffold build — in-memory core. Notes vanish on restart.",
            fontSize = EssenciaTypeSizes.small,
            color = colors.textSecondary,
        )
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
