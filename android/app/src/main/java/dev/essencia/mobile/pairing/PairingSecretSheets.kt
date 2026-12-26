package dev.essencia.mobile.pairing

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.essencia.mobile.capture.ClipboardWriter
import dev.essencia.mobile.components.AdwButton
import dev.essencia.mobile.components.AdwPreferencesGroup
import dev.essencia.mobile.components.AdwRowContainer
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes

/**
 * Pairing reveal sheets split out of [PairingScreen] (Wave 2,
 * 2026-12-23). The modal visibility states stay owned by the screen
 * (its `SecureScreenEffect(showQrModal || showFingerprintModal)`
 * still gates the window); these composables only render the sheets.
 */

/**
 * Reveal modals (2026-12-14 rework): the QR and the
 * fingerprint/pairing code are hidden behind their Show
 * buttons; nothing sensitive sits inline on the screen.
 * While a reveal modal is up the window carries FLAG_SECURE
 * (2026-12-22 security): the ESSA2 code holds the vault key, so a
 * screenshot or the recents thumbnail must never capture it —
 * `secure = true` on [EssenciaModalSheet] applies FLAG_SECURE to
 * this sheet's Dialog window.
 */
@Composable
internal fun PairingQrRevealSheet(
    qrModalState: MutableState<Boolean>,
    qrBitmap: Bitmap?,
) {
    var showQrModal by qrModalState
    val colors = EssenciaTheme.colors
    if (showQrModal) {
        EssenciaModalSheet(onDismiss = { showQrModal = false }, secure = true) {
            Text(
                "Your pairing QR code",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = qrBitmap
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Essencia pairing QR code",
                        modifier = Modifier.size(240.dp),
                    )
                } else {
                    Text("Building pairing code…", fontSize = EssenciaTypeSizes.small, color = colors.textSecondary)
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            Text(
                "This code contains your vault key. Only show it to devices you intend to pair.",
                fontSize = EssenciaTypeSizes.small,
                color = colors.textSecondary,
            )
        }
    }
}

/**
 * Fingerprint/ESSA2 reveal sheet (2026-12-14 rework): plain mono
 * text + explicit copy buttons, FLAG_SECURE via `secure = true`
 * (2026-12-22 security — the ESSA2 code holds the vault key).
 */
@Composable
internal fun PairingFingerprintRevealSheet(
    fingerprintModalState: MutableState<Boolean>,
    fingerprint: String?,
    pairingCode: String?,
    clipboard: ClipboardManager,
    context: Context,
    messageState: MutableState<String?>,
    messageIsErrorState: MutableState<Boolean>,
) {
    var showFingerprintModal by fingerprintModalState
    var message by messageState
    var messageIsError by messageIsErrorState
    val colors = EssenciaTheme.colors
    if (showFingerprintModal) {
        EssenciaModalSheet(onDismiss = { showFingerprintModal = false }, secure = true) {
            Text(
                "Fingerprint and pairing code",
                color = colors.textPrimary,
                fontSize = EssenciaTypeSizes.body,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
            // Plain mono text + explicit copy buttons: the badge's
            // tap-to-copy would duplicate the Copy fingerprint
            // button below.
            AdwPreferencesGroup(title = "Fingerprint") {
                AdwRowContainer {
                    val fp = fingerprint
                    if (fp != null) {
                        SelectionContainer {
                            Text(
                                text = fp,
                                color = colors.textPrimary,
                                fontSize = EssenciaTypeSizes.body,
                                fontFamily = FontFamily.Monospace,
                                style = TextStyle(
                                    fontFeatureSettings = "tnum",
                                ),
                            )
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Text(
                            "Compare this fingerprint with the other device before accepting.",
                            fontSize = EssenciaTypeSizes.small,
                            color = colors.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        AdwButton(
                            label = "Copy fingerprint",
                            modifier = Modifier.fillMaxWidth(),
                            variant = EssenciaButtonVariant.Secondary,
                            onClick = {
                                clipboard.setText(AnnotatedString(fp))
                                message = "Fingerprint copied."
                                messageIsError = false
                            },
                        )
                    } else {
                        Text("Building pairing code…", fontSize = EssenciaTypeSizes.small, color = colors.textSecondary)
                    }
                }
            }
            Spacer(modifier = Modifier.height(EssenciaSpacing.md))
            AdwPreferencesGroup(title = "Pairing code") {
                AdwRowContainer {
                    val code = pairingCode
                    if (code != null) {
                        SelectionContainer {
                            Text(
                                text = code,
                                fontSize = EssenciaTypeSizes.caption,
                                color = colors.textSecondary,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Spacer(modifier = Modifier.height(EssenciaSpacing.xs))
                        Text(
                            "This code contains your vault key. Only share it with devices you intend to pair.",
                            fontSize = EssenciaTypeSizes.caption,
                            color = colors.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(EssenciaSpacing.sm))
                        AdwButton(
                            label = "Copy pairing code",
                            modifier = Modifier.fillMaxWidth(),
                            variant = EssenciaButtonVariant.Secondary,
                            onClick = {
                                // Sensitive clip (2026-12-22 security): the ESSA2
                                // code carries the vault key, so the copy is
                                // flagged IS_SENSITIVE and never lands in a preview.
                                val copied = ClipboardWriter.writeSensitiveText(context, code)
                                message = if (copied) {
                                    "Pairing code copied. Compare fingerprints on both devices before trusting the pair."
                                } else {
                                    "Pairing code not copied. Compare fingerprints on both devices before trusting the pair."
                                }
                                messageIsError = !copied
                            },
                        )
                    } else {
                        Text("Building pairing code…", fontSize = EssenciaTypeSizes.small, color = colors.textSecondary)
                    }
                }
            }
        }
    }
}