package dev.essencia.mobile.setup


import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.essencia.mobile.components.EssenciaCard
import dev.essencia.mobile.components.EssenciaDivider
import dev.essencia.mobile.capture.EngineAlwaysOn
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme

@Composable
internal fun SettingsLocalAiPage(
    autoProcess: Boolean,
    onAutoProcessChange: (Boolean) -> Unit,
    gesturePrewarm: Boolean,
    onGesturePrewarmChange: (Boolean) -> Unit,
    engineAlwaysOn: Boolean,
    onEngineAlwaysOnChange: (Boolean) -> Unit,
    onWarmEngine: () -> Unit,
    transport: uniffi.essencia_mobile.TransportHandle?,
) {
    val colors = EssenciaTheme.colors
val context = LocalContext.current

    EssenciaCard(padding = EssenciaSpacing.lg) {
        SettingsSwitchSection(
            title = "Process captures automatically",
            description = "Process on-device right after capture. " +
                "Off = manual only.",
            checked = autoProcess,
            onCheckedChange = { enabled ->
                onAutoProcessChange(enabled)
                dev.essencia.mobile.capture.AutoProcessQueue
                    .setEnabled(context, enabled)
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        SettingsSwitchSection(
            title = "Warm engine on capture",
            description = "Load the AI models when a capture starts, " +
                "so processing is instant. Off = load on app open.",
            checked = gesturePrewarm,
            onCheckedChange = { enabled ->
                onGesturePrewarmChange(enabled)
                dev.essencia.mobile.capture.GesturePrewarm
                    .setEnabled(context, enabled)
            },
        )
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        EssenciaDivider()
        Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
        SettingsSwitchSection(
            title = "Keep AI engine always on",
            description = "Never unload the models while Essencia " +
                "is open. Off = unload after 120s idle.",
            checked = engineAlwaysOn,
            onCheckedChange = { enabled ->
                onEngineAlwaysOnChange(enabled)
                EngineAlwaysOn.setEnabled(context, enabled)
                if (enabled) onWarmEngine()
            },
        )
    }
    // Model packs, engine check, and custom imports live
    // inline here (ADR-0029) — the former standalone
    // Models screen's content, cleaned into cards.
    Spacer(modifier = Modifier.height(EssenciaSpacing.lg))
    dev.essencia.mobile.models.ModelsContent(transport = transport)
}
