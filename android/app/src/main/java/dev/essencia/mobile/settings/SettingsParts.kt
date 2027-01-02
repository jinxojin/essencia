package dev.essencia.mobile.settings

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityManager

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.components.AppToasts
import dev.essencia.mobile.components.EssenciaSwitch
import dev.essencia.mobile.essentialkey.CaptureAccessibles
import dev.essencia.mobile.essentialkey.EssentialKeyService
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import dev.essencia.mobile.theme.UiIcon


/** Selector labels omit "Screenshot" (ADR-0038 amendment). */
internal fun essentialActionLabel(action: String): String = when (action) {
    CaptureAccessibles.ACTION_SCREENSHOT_TEXT -> "Text"
    CaptureAccessibles.ACTION_SCREENSHOT_VOICE -> "Voice"
    CaptureAccessibles.ACTION_OPEN_APP -> "Open Essencia"
    CaptureAccessibles.ACTION_ASSISTANT -> "Assistant action"
    CaptureAccessibles.ACTION_MEETING -> "Start tape"
    CaptureAccessibles.ACTION_CAMERA -> "Camera"
    CaptureAccessibles.ACTION_FLASHLIGHT -> "Flashlight"
    CaptureAccessibles.ACTION_SOUND_MODE -> "Sound mode"
    CaptureAccessibles.ACTION_DND -> "Do not disturb"
    CaptureAccessibles.ACTION_OPEN_CUSTOM_APP -> "Open app"
    else -> "None"
}

/** Display label of the app chosen for a gesture's OPEN_CUSTOM_APP
 *  action, or null when none/uninstalled. */
internal fun openCustomAppLabel(context: Context, gesture: String): String? {
    val pkg = CaptureAccessibles.openAppPackage(context, gesture) ?: return null
    return try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        null
    }
}

/** Value label for one gesture row: the chosen app's name for
 *  OPEN_CUSTOM_APP, the static action label otherwise. */
internal fun essentialGestureValueLabel(
    context: Context,
    actions: Map<String, String>,
    gesture: String,
): String {
    val action = actions[gesture].orEmpty()
    return if (action == CaptureAccessibles.ACTION_OPEN_CUSTOM_APP) {
        openCustomAppLabel(context, gesture) ?: "Open app…"
    } else {
        essentialActionLabel(action)
    }
}

internal fun essentialGestureLabel(gesture: String): String = when (gesture) {
    CaptureAccessibles.GESTURE_SINGLE -> "Single press"
    CaptureAccessibles.GESTURE_HOLD -> "Press and hold"
    CaptureAccessibles.GESTURE_DOUBLE -> "Double press"
    CaptureAccessibles.GESTURE_TRIPLE -> "Triple press"
    else -> gesture
}

internal enum class SettingsPage(
    val label: String,
    val subtitle: String,
    val icon: UiIcon,
) {
    Appearance(
        "Appearance",
        "Theme & icons",
        UiIcon.Appearance,
    ),
    LocalModels(
        "Local Models",
        "Models & engine",
        UiIcon.Engine,
    ),
    Capture(
        "Capture",
        "Essential Key & shortcuts",
        UiIcon.Capture,
    ),
    Tape(
        "Tape",
        "Default type & saved voices",
        UiIcon.Microphone,
    ),
    Storage(
        "Storage",
        "Usage, backup & trash",
        UiIcon.Floppy,
    ),
    Sync(
        "Sync",
        "Pairing & devices",
        UiIcon.Sync,
    ),
    LocalApi(
        "Local API",
        "MCP & local HTTP",
        UiIcon.Api,
    ),
    About(
        "About",
        "Version info",
        UiIcon.About,
    ),
}

/** Detail-card section title: body SemiBold, the same tier as capture
 *  card titles on the other tabs (ADR-0030 — Settings type matched the
 *  app instead of shouting a tier louder). */
@Composable
internal fun SettingsCardTitle(text: String) {
    Text(
        text = text,
        color = EssenciaTheme.colors.textPrimary,
        fontSize = EssenciaTypeSizes.body,
        fontWeight = FontWeight.SemiBold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Detail-card supporting copy, full width under its title. */
@Composable
internal fun SettingsCardDescription(text: String) {
    // Blank guard (2026-12-22): an empty description renders nothing
    // instead of an empty line that inflates the card.
    if (text.isBlank()) return
    Text(
        text = text,
        color = EssenciaTheme.colors.textSecondary,
        fontSize = EssenciaTypeSizes.small,
    )
}

/** Copyable mono readout on a raised sub-panel (engine check, device id,
 *  ADB commands): tabular mono, never plain body text. [onCopy] (2026-12-22)
 *  renders a compact copy-glyph icon button at the box's top-right corner
 *  (24dp, sized to the text line so the panel height never grows).
 *  The readout centers vertically in the box (2026-12-22 field request:
 *  horizontal stays left-aligned; only the vertical axis centers). */
@Composable
internal fun SettingsMonoPanel(
    text: String,
    onCopy: (() -> Unit)? = null,
    copyDescription: String = "Copy",
) {
    val colors = EssenciaTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(EssenciaRadius.small))
            .background(colors.surfaceRaised)
            .padding(EssenciaSpacing.md),
        contentAlignment = Alignment.Center,
    ) {
        SelectionContainer {
            Text(
                text = text,
                color = colors.textSecondary,
                fontSize = EssenciaTypeSizes.small,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                // Fill the panel width: the Box centers the filled Text
                // vertically (horizontal alignment stays left via the
                // default TextAlign.Start); the corner glyph keeps the
                // readout clear of itself.
                modifier = if (onCopy != null) {
                    Modifier
                        .fillMaxWidth()
                        .padding(end = EssenciaSpacing.xl)
                } else {
                    Modifier.fillMaxWidth()
                },
            )
        }
        if (onCopy != null) {
            // Compact corner glyph (2026-12-22 field feedback, second
            // pass): 24dp so the panel keeps its original height.
            Icon(
                painter = EssenciaIcons.painter(UiIcon.Copy),
                contentDescription = copyDescription,
                tint = colors.textSecondary,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(EssenciaSpacing.lg)
                    .clip(RoundedCornerShape(EssenciaRadius.small))
                    .clickable(onClick = onCopy)
                    .semantics { contentDescription = copyDescription },
            )
        }
    }
}

internal fun copyTextToClipboard(
    context: Context,
    label: String,
    text: String,
    toastMessage: String,
) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(label, text))
    AppToasts.notify(
        context = context,
        text = toastMessage,
        showCopy = false,
    )
}

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes.toDouble() / (1024 * 1024))
    else -> "%.2f GB".format(bytes.toDouble() / (1024 * 1024 * 1024))
}

/** True when our accessibility service is enabled in system settings. */
internal fun isEssentialKeyServiceEnabled(context: Context): Boolean {
    val manager = context.getSystemService(AccessibilityManager::class.java)
        ?: return false
    return manager.getEnabledAccessibilityServiceList(
        AccessibilityServiceInfo.FEEDBACK_ALL_MASK,
    ).any { info ->
        info.resolveInfo.serviceInfo.packageName == context.packageName &&
            info.resolveInfo.serviceInfo.name == EssentialKeyService::class.java.name
    }
}

/** Live enabled-state of Nothing's Essential Key handler packages. */
internal data class NothingPackageState(
    val pkg: String,
    val label: String,
    val enabled: Boolean,
)

internal fun nothingPackageStates(context: Context): List<NothingPackageState> =
    listOf(
        "com.nothing.ntessentialspace" to "Essential Space",
        "com.nothing.ntessentialrecorder" to "Essential Recorder",
    ).mapNotNull { (pkg, label) ->
        try {
            val state = context.packageManager.getApplicationEnabledSetting(pkg)
            val enabled = state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            NothingPackageState(pkg, label, enabled)
        } catch (e: Exception) {
            // NameNotFoundException, or IllegalArgumentException when
            // package visibility hides it — treat as not present.
            null
        }
    }
