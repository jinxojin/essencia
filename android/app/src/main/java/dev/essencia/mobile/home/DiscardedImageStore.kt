package dev.essencia.mobile.home

import android.content.Context

/**
 * Local map of auto-discarded screenshots: capture id -> preserved
 * blob hash (SharedPreferences only — zero core schema changes, the
 * blob file itself stays in `filesDir/blobs/<hash>`). Written by
 * [CaptureProcessor] when processing reports a `discardedImageHash`,
 * cleared on restore or when a later run hides nothing. The inspector
 * offers a one-tap restore while an entry (with its file) exists.
 */
object DiscardedImageStore {

    private const val PREFS_NAME = "essencia_discarded_images"
    private const val KEY_PREFIX = "discarded_"

    /** Preserved blob hash for [captureId], or null when nothing hidden. */
    fun savedHash(context: Context, captureId: String): String? =
        prefs(context).getString(KEY_PREFIX + captureId, null)

    /** Remember that [captureId]'s image was hidden under [blobHash]. */
    fun save(context: Context, captureId: String, blobHash: String) {
        prefs(context).edit()
            .putString(KEY_PREFIX + captureId, blobHash)
            .commit()
    }

    /** Forget [captureId] (restored, or a later run hid nothing). */
    fun clear(context: Context, captureId: String) {
        prefs(context).edit()
            .remove(KEY_PREFIX + captureId)
            .commit()
    }

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}