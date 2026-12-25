package dev.essencia.mobile

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns

/**
 * The one shared DISPLAY_NAME lookup for picked URIs (share-sheet image
 * titles, model-import display names): the first row's
 * [OpenableColumns.DISPLAY_NAME], or null when absent/unreadable —
 * failures degrade to the caller's own fallback title, never throw into
 * the UI thread.
 */
internal fun openableDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null,
    )?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
    }
}.getOrNull()

/**
 * The one shared SIZE lookup for picked URIs (model-import free-space
 * precheck, 2026-12-24 audit): the first row's [OpenableColumns.SIZE],
 * or null when absent/unreadable — failures degrade to "size unknown",
 * never throw into the caller.
 */
internal fun openableSizeBytes(context: Context, uri: Uri): Long? = runCatching {
    context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.SIZE),
        null,
        null,
        null,
    )?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
            cursor.getLong(index)
        } else {
            null
        }
    }
}.getOrNull()