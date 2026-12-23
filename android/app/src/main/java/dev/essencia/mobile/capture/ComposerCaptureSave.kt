package dev.essencia.mobile.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.essencia.mobile.identity.loadIdentityOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle
import java.io.File
import java.io.FileOutputStream

/**
 * Composer send-path pipeline split out of [ComposerContent] (Wave 2,
 * 2026-12-23): the save/crop/image-resolution/auto-process helpers the
 * composer dock calls on Send, kept free of any ADR-0051 motion or
 * exit-choreography state. The composer itself (springs, parallel
 * exit layers, [DockInsetColumn]) stays in ComposerContent.kt; the
 * send handlers there call these helpers unchanged.
 */

/**
 * Process-scoped send scope (ADR-0051 amendment, 2026-12-21):
 * rememberCoroutineScope cancels on composition dispose — the exit
 * window closes at [exitWindowMs] possibly mid-JPEG/SQLite, stranding
 * the save. This scope outlives the activity that started the send.
 * Internal (was private while it lived in ComposerContent.kt) so the
 * composer's send handlers can launch into it across files.
 */
internal val composerSendScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Text-send save path (ADR-0051 amendment, 2026-12-21): the save and
 * its temp-file cleanup run under [NonCancellable], so a Back/cancel
 * landing mid-save cannot strand the busy guard or leak the cropped
 * temp JPEG. Returns the saved capture id, or null on any failure.
 */
internal suspend fun submitTextCapture(
    context: Context,
    imageFile: File?,
    inMemoryBitmap: Bitmap?,
    crop: NormRect,
    hasImage: Boolean,
    text: String,
    sourceTitle: String,
): String? = withContext(NonCancellable) {
    val resolvedImage = resolveSendImageFile(
        context, imageFile, inMemoryBitmap, crop,
    )
    var newCaptureId: String? = null
    val ok = runCatching {
        withCore(context) { core ->
            if (!hasImage) {
                // No-screenshot text entry (widget, ADR-0097): the
                // typed text IS the capture — a standalone http(s) URL
                // saves as kind='web' with links[], other text saves
                // as a note (shared intake).
                newCaptureId = saveSharedTextCapture(core, text).id
            } else {
                val saved = core.saveImageCapture(
                    resolvedImage?.first?.absolutePath
                        ?: error(
                            "screenshot text entry without an image file",
                        ),
                    sourceTitle,
                    File(
                        context.filesDir,
                        "blobs",
                    ).absolutePath,
                )
                newCaptureId = saved.id
                if (text.isNotBlank()) {
                    core.setCaptureText(
                        saved.id,
                        sharedTextTitle(text),
                        sharedTextBody(text),
                    )
                }
            }
        }
    }.getOrDefault(false)
    if (resolvedImage?.second == true) {
        resolvedImage.first.delete()
    }
    if (ok) newCaptureId else null
}

/**
 * Voice-send save path (ADR-0051 amendment, 2026-12-21): the
 * frame-1 exit calls the dock's done(true) before this save runs —
 * the finalized WAV is protected by the dock's saveSucceeded flag —
 * and the save plus its temp-file cleanup run under
 * [NonCancellable] on the process-scoped send scope, so Back/cancel
 * or the exit window landing mid-save cannot strand it or leak the
 * cropped temp JPEG. Returns the saved capture id, or null on any
 * failure.
 */
internal suspend fun submitVoiceCapture(
    context: Context,
    file: File,
    durationMs: Long,
    imageFile: File?,
    inMemoryBitmap: Bitmap?,
    crop: NormRect,
    hasImage: Boolean,
    sourceTitle: String,
): String? = withContext(NonCancellable) {
    val resolvedImage = resolveSendImageFile(
        context, imageFile, inMemoryBitmap, crop,
    )
    var newCaptureId: String? = null
    val ok = runCatching {
        withCore(context) { core ->
            if (!hasImage) {
                // No-screenshot voice entry (widget, ADR-0097):
                // the voice note IS the capture.
                val saved = core.saveVoiceNote(
                    title = sourceTitle.ifBlank { "Voice note" },
                    audioPath = file.absolutePath,
                    durationMs = durationMs.toULong(),
                    blobDir = File(
                        context.filesDir,
                        "blobs",
                    ).absolutePath,
                )
                newCaptureId = saved.id
            } else {
                // Deferred save (ADR-0052): the capture is created
                // from the (possibly cropped) temp, then the
                // finalized WAV attaches.
                val saved = core.saveImageCapture(
                    resolvedImage?.first?.absolutePath
                        ?: error(
                            "screenshot voice entry without an image file",
                        ),
                    sourceTitle,
                    File(
                        context.filesDir,
                        "blobs",
                    ).absolutePath,
                )
                newCaptureId = saved.id
                core.attachAudioToCapture(
                    saved.id,
                    file.absolutePath,
                    durationMs.toULong(),
                    File(
                        context.filesDir,
                        "blobs",
                    ).absolutePath,
                )
            }
        }
    }.getOrDefault(false)
    if (resolvedImage?.second == true) {
        resolvedImage.first.delete()
    }
    if (ok) newCaptureId else null
}


/**
 * Crops the saved screenshot to the user's selection (ADR-0049)
 * into a temp JPEG, or `null` when the crop is the full frame
 * (keep the original blob untouched). Caller owns cleanup;
 * the core copies the bytes into the blob store on replace.
 */
internal suspend fun cropScreenshotFile(
    context: Context,
    source: File?,
    crop: NormRect,
): File? {
    if (source == null || crop.isFull()) return null
    return withContext(Dispatchers.IO) {
        runCatching {
            val bmp = BitmapFactory.decodeFile(source.absolutePath)
                ?: return@runCatching null
            try {
                val px = cropToPixels(crop, bmp.width, bmp.height)
                val croppedBmp = Bitmap.createBitmap(
                    bmp, px.left, px.top, px.width, px.height,
                )
                val out = File(
                    context.cacheDir,
                    "crop-${System.currentTimeMillis()}.jpg",
                )
                FileOutputStream(out).use { stream ->
                    croppedBmp.compress(
                        Bitmap.CompressFormat.JPEG, 90, stream,
                    )
                }
                if (croppedBmp !== bmp) croppedBmp.recycle()
                out
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
    }
}

/** Opens the workspace core for one save, then closes it. */
internal suspend fun withCore(context: Context, block: (CoreHandle) -> Unit): Boolean =
    withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val stored = loadIdentityOrNull(appContext)
            ?: return@withContext false
        val core = CoreHandle.open(
            File(appContext.filesDir, "essencia.db").absolutePath,
            stored.deviceId,
            stored.vaultKeyBase64,
        )
        try {
            block(core)
            true
        } finally {
            core.close()
        }
    }

/**
 * Composer send-path auto-process enqueue (ADR-0010): enqueues only when
 * the user has automatic processing enabled — the same gate as
 * [AutoProcessQueue.isEnabled] used by CaptureProcessor.maybeAutoProcess
 * and EssentialKeyService. Pure helper so JVM tests can pin the disabled
 * path (the composable itself needs Android).
 */
internal fun enqueueAutoProcessIfEnabled(
    isEnabled: () -> Boolean,
    enqueue: () -> Unit,
) {
    if (isEnabled()) enqueue()
}


/**
 * Materialises the image file to hand to `core.saveImageCapture(...)` on Send:
 * - For the in-memory overlay path ([inMemoryBitmap] != null), compresses the
 *   (optionally cropped) bitmap to a temp JPEG in `cacheDir` **only on Send**,
 *   so Cancel/Back writes zero bytes to disk.
 * - For the Activity fallback path ([imageFile] != null), crops to a temp JPEG
 *   only when [crop] is smaller than the full frame.
 */
internal suspend fun resolveSendImageFile(
    context: Context,
    imageFile: File?,
    inMemoryBitmap: Bitmap?,
    crop: NormRect,
): Pair<File, Boolean>? = withContext(Dispatchers.IO) {
    if (inMemoryBitmap != null && !inMemoryBitmap.isRecycled) {
        return@withContext runCatching {
            val target = if (crop.isFull()) {
                inMemoryBitmap
            } else {
                val px = cropToPixels(crop, inMemoryBitmap.width, inMemoryBitmap.height)
                Bitmap.createBitmap(
                    inMemoryBitmap,
                    px.left,
                    px.top,
                    px.width,
                    px.height,
                )
            }
            val out = File(
                context.cacheDir,
                "overlay-send-${System.currentTimeMillis()}.jpg",
            )
            try {
                FileOutputStream(out).use { stream ->
                    target.compress(Bitmap.CompressFormat.JPEG, 90, stream)
                }
            } finally {
                if (target !== inMemoryBitmap) target.recycle()
            }
            out to true
        }.getOrNull()
    }
    if (imageFile == null) return@withContext null
    val cropped = cropScreenshotFile(context, imageFile, crop)
    if (cropped != null) cropped to true else imageFile to false
}

/**
 * Pure helper distinguishing text/voice-only composer entries from screenshot
 * entries across both file-path ([CaptureComposerActivity]) and in-memory
 * ([OverlayComposeHost] / `VoiceInteractionSession`) hosts.
 */
internal fun hasComposerImage(
    imagePath: String,
    hasInMemoryBitmap: Boolean,
): Boolean = imagePath.isNotBlank() || hasInMemoryBitmap

internal fun composerTextPlaceholder(hasImage: Boolean): String =
    if (hasImage) "Add text about this screenshot…" else "Write a note…"