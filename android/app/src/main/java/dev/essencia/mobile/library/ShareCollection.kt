package dev.essencia.mobile.library

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.essencia.mobile.components.EssenciaButton
import dev.essencia.mobile.components.EssenciaButtonVariant
import dev.essencia.mobile.components.EssenciaModalSheet
import dev.essencia.mobile.theme.EssenciaRadius
import dev.essencia.mobile.theme.EssenciaSpacing
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.EssenciaTypeSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CollectionFfi
import java.io.File
import java.util.Locale

/**
 * Collection Markdown share sheet (2026-12-21): a live preview of the
 * core-rendered Markdown ([renderCollectionMarkdown]) plus Share and
 * Save. Small payloads (<= [COLLECTION_INLINE_SHARE_MAX_BYTES]) go
 * through `ACTION_SEND` inline as text; larger ones stage a `.md`
 * file under `cache/share/` and leave via `FileProvider` — the same
 * plumbing as the capture share sheet. Save always writes through
 * SAF (`CreateDocument`). Text only: media blobs are never bundled.
 */

/** Inline `ACTION_SEND` budget; beyond it the payload stages as a file. */
internal const val COLLECTION_INLINE_SHARE_MAX_BYTES = 64 * 1024

/** True when a payload of [byteCount] bytes must stage as a file. */
internal fun shouldStageCollectionAsFile(byteCount: Int): Boolean =
    byteCount > COLLECTION_INLINE_SHARE_MAX_BYTES

/**
 * Share filename for a collection: an ASCII slug of the name (lower
 * case alphanumerics, runs of separators collapsed, capped at 48
 * chars) plus `.md`; anything that sanitizes to nothing falls back to
 * `collection-<id8>.md`. The slug can never contain path separators
 * or dots, so the staged name is always safe inside `cache/share/`.
 */
internal fun collectionShareFileName(name: String, id: String): String {
    val slug = name.lowercase(Locale.ROOT)
        .map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }
        .joinToString("")
        .replace(Regex("-+"), "-")
        .trim('-')
        .take(48)
        .trim('-')
    val base = slug.ifBlank { "collection-${id.take(8)}" }
    return "$base.md"
}

@Composable
fun CollectionShareSheet(
    collection: CollectionFfi,
    markdown: () -> String?,
    onDismiss: () -> Unit,
) {
    val colors = EssenciaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val markdownText by produceState("", collection.id) {
        value = withContext(Dispatchers.IO) { markdown() }.orEmpty()
    }
    val text = markdownText
    val byteCount = text.toByteArray(Charsets.UTF_8).size

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        if (uri != null && text.isNotBlank()) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(text.toByteArray(Charsets.UTF_8))
                        }
                    }
                }
            }
        }
    }

    fun shareCurrent() {
        if (text.isBlank()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, collection.name)
        }
        if (shouldStageCollectionAsFile(byteCount)) {
            val file = stageCollectionMarkdown(context, text, collection)
            intent.putExtra(
                Intent.EXTRA_STREAM,
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file,
                ),
            )
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            intent.putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, "Share collection"))
        onDismiss()
    }

    EssenciaModalSheet(onDismiss = onDismiss) {
        // Markdown preview — same visual language as the capture
        // share sheet's Markdown tab (220.dp scrollable monospace
        // box on surfaceRaised with a 1.dp hairline).
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .clip(RoundedCornerShape(EssenciaRadius.medium))
                .background(colors.surfaceRaised)
                .border(
                    1.dp,
                    colors.dividerSubtle,
                    RoundedCornerShape(EssenciaRadius.medium),
                )
                .padding(EssenciaSpacing.md)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text = text.ifBlank { "Preparing Markdown…" },
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = EssenciaTypeSizes.caption,
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(EssenciaSpacing.md),
        ) {
            EssenciaButton(
                label = "Share",
                modifier = Modifier.weight(1f),
                variant = EssenciaButtonVariant.Primary,
                enabled = text.isNotBlank(),
                onClick = { shareCurrent() },
            )
            EssenciaButton(
                label = "Save",
                modifier = Modifier.weight(1f),
                variant = EssenciaButtonVariant.Secondary,
                enabled = text.isNotBlank(),
                onClick = {
                    saveLauncher.launch(collectionShareFileName(collection.name, collection.id))
                },
            )
        }
        Spacer(modifier = Modifier.height(EssenciaSpacing.md))
    }
}

/** Stages the Markdown under `cache/share/` for FileProvider hand-off. */
private fun stageCollectionMarkdown(
    context: Context,
    text: String,
    collection: CollectionFfi,
): File {
    val dir = File(context.cacheDir, "share").apply { mkdirs() }
    val file = File(dir, collectionShareFileName(collection.name, collection.id))
    file.writeText(text, Charsets.UTF_8)
    return file
}