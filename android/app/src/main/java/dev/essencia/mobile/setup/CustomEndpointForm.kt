package dev.essencia.mobile.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwSwitchRow
import dev.essencia.mobile.components.EssenciaBanner
import dev.essencia.mobile.components.EssenciaBannerTone
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.components.EssenciaTextField
import dev.essencia.mobile.home.CustomEndpointDriver
import dev.essencia.mobile.home.LiteRtProbeResult
import dev.essencia.mobile.models.CustomEndpointConfig
import dev.essencia.mobile.models.CustomEndpointStore
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reusable OpenAI-compatible custom endpoint configuration form shared
 * between Settings > Local Models ([CustomEndpointSheet]) and Onboarding
 * Step 1 (`OnboardingModelStep`).
 */
@Composable
internal fun CustomEndpointFormFields(
    config: CustomEndpointConfig,
    onConfigChange: (CustomEndpointConfig) -> Unit,
    apiKeyDraft: String,
    onApiKeyDraftChange: (String) -> Unit,
    hasSavedApiKey: Boolean,
    onClearSavedApiKey: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var testRunning by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<LiteRtProbeResult?>(null) }

    val urlError = if (config.baseUrl.isNotBlank()) config.validateUrl() else null
    // Privacy notice (private LAN/Tailscale HTTP slice, 2026-12-27): none
    // for loopback, one for private LAN/Tailscale hosts (plus an
    // unencrypted-traffic note for http), and the existing notice for
    // public remote hosts.
    val privacyNotice = when {
        config.baseUrl.isBlank() || urlError != null -> null
        config.isLocalhost() -> null
        config.isPrivateNetworkHost() -> {
            val cleartext = config.baseUrl.trim()
                .lowercase(Locale.ROOT)
                .startsWith("http://")
            if (cleartext) {
                "Captures and screenshots are sent to this private endpoint over unencrypted http."
            } else {
                "Captures and screenshots are sent to this private endpoint."
            }
        }
        else -> "Captures and screenshots will be sent to this endpoint."
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Base URL",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        EssenciaTextField(
            value = config.baseUrl,
            onValueChange = {
                testResult = null
                onConfigChange(config.copy(baseUrl = it))
            },
            placeholder = "https://api.openai.com/v1",
            singleLine = true,
            enabled = enabled && !testRunning,
            modifier = Modifier.fillMaxWidth(),
        )
        if (urlError != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            Text(
                text = urlError,
                color = colors.error,
                fontSize = EssenciaTypeSizes.caption,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            text = "Model",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        EssenciaTextField(
            value = config.modelId,
            onValueChange = {
                testResult = null
                onConfigChange(config.copy(modelId = it))
            },
            placeholder = "gpt-4o-mini or qwen3:8b",
            singleLine = true,
            enabled = enabled && !testRunning,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        Text(
            text = "API key (optional)",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.caption,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        EssenciaTextField(
            value = apiKeyDraft,
            onValueChange = {
                testResult = null
                onApiKeyDraftChange(it)
            },
            placeholder = if (hasSavedApiKey) {
                "Saved (enter new key to replace)"
            } else {
                "Optional for local servers"
            },
            singleLine = true,
            enabled = enabled && !testRunning,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        if (hasSavedApiKey && apiKeyDraft.isEmpty() && onClearSavedApiKey != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
            AdwButton(
                label = "Clear saved key",
                variant = EssenciaButtonVariant.Ghost,
                enabled = enabled && !testRunning,
                onClick = onClearSavedApiKey,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        AdwSwitchRow(
            title = "Vision (send screenshots)",
            subtitle = "Turn off for text-only models.",
            checked = config.supportsVision,
            enabled = enabled && !testRunning,
            onCheckedChange = { onConfigChange(config.copy(supportsVision = it)) },
        )
        if (privacyNotice != null) {
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            EssenciaBanner(
                message = privacyNotice,
                tone = EssenciaBannerTone.Neutral,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
        AdwButton(
            label = if (testRunning) "Testing…" else "Test connection",
            modifier = Modifier.fillMaxWidth(),
            variant = EssenciaButtonVariant.Secondary,
            enabled = enabled && config.isConfigured && !testRunning,
            onClick = {
                testRunning = true
                testResult = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        val effectiveKey = apiKeyDraft.trim().ifEmpty {
                            if (hasSavedApiKey) CustomEndpointStore.loadApiKey(context) else ""
                        }
                        CustomEndpointDriver(config, effectiveKey).probe()
                    }
                    testRunning = false
                    testResult = result
                }
            },
        )
        when (val result = testResult) {
            is LiteRtProbeResult.Success -> {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                SettingsMonoPanel(
                    "${result.backendLabel} · Connected (${result.elapsedMs} ms)",
                )
            }
            is LiteRtProbeResult.Failure -> {
                Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                EssenciaBanner(
                    message = result.message,
                    tone = EssenciaBannerTone.Error,
                )
            }
            null -> Unit
        }
    }
}

/** Single-sheet editor opened from Settings > Local Models after the
 *  text model picker sheet has dismissed (never stacked). */
@Composable
internal fun CustomEndpointSheet(
    initialConfig: CustomEndpointConfig,
    hasSavedApiKey: Boolean,
    onSave: (config: CustomEndpointConfig, apiKey: String?, clearApiKey: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    var draft by remember(initialConfig) { mutableStateOf(initialConfig) }
    var apiKeyDraft by remember { mutableStateOf("") }
    var clearSavedKey by remember { mutableStateOf(false) }
    val showSavedKey = hasSavedApiKey && !clearSavedKey

    EssenciaModalSheet(onDismiss = onDismiss) {
        Text(
            text = "Custom AI endpoint",
            color = colors.textPrimary,
            fontSize = EssenciaTypeSizes.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
        Text(
            text = "OpenAI-compatible /v1/chat/completions server. API keys stay encrypted in Android Keystore.",
            color = colors.textSecondary,
            fontSize = EssenciaTypeSizes.small,
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        CustomEndpointFormFields(
            config = draft,
            onConfigChange = { draft = it },
            apiKeyDraft = apiKeyDraft,
            onApiKeyDraftChange = {
                apiKeyDraft = it
                if (it.isNotEmpty()) clearSavedKey = false
            },
            hasSavedApiKey = showSavedKey,
            onClearSavedApiKey = { clearSavedKey = true },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
        ) {
            AdwButton(
                modifier = Modifier.weight(1f),
                label = "Cancel",
                variant = EssenciaButtonVariant.Ghost,
                onClick = onDismiss,
            )
            AdwButton(
                modifier = Modifier.weight(1f),
                label = "Save & use",
                variant = EssenciaButtonVariant.Primary,
                enabled = draft.isConfigured,
                onClick = {
                    onSave(
                        draft,
                        apiKeyDraft.trim().ifEmpty { null },
                        clearSavedKey && apiKeyDraft.trim().isEmpty(),
                    )
                    onDismiss()
                },
            )
        }
    }
}
