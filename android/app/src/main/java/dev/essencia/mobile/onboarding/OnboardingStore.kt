package dev.essencia.mobile.onboarding

import android.content.Context
import dev.essencia.mobile.models.LiteRtPreset
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelsDiskProbe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import uniffi.essencia_core.CoreHandle

/**
 * Pure first-launch gate (ADR-0108 phase 3): onboarding is offered only
 * to fresh installs. It is suppressed when the owner has explicitly
 * completed it, when existing user data marks the vault as already
 * adopted, or when the process cold-started with a capture payload
 * (ACTION_SEND / ACTION_ASSIST) — the user has an immediate task there
 * and must land on it, not on a tour. Pure: the caller computes the
 * three signals and passes them in.
 */
fun shouldShowOnboarding(
    markedCompleted: Boolean,
    hasExistingUserData: Boolean,
    hasLaunchCapturePayload: Boolean,
): Boolean = !markedCompleted && !hasExistingUserData && !hasLaunchCapturePayload

/**
 * Onboarding completion persistence (ADR-0108 phase 3): one boolean in
 * SharedPreferences — nothing else about the owner or their clients is
 * stored here (client-list retention stays a phase 4 decision). Every
 * entry point resolves [Context.getApplicationContext] first, so
 * callers can never leak an Activity.
 */
object OnboardingStore {

    private const val PREFS_NAME = "essencia_onboarding"
    private const val KEY_COMPLETED = "completed"

    /** Whether the owner explicitly completed onboarding (default false). */
    fun isCompleted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_COMPLETED, false)

    /** Marks onboarding completed — idempotent, no side effects beyond
      *  the single flag. */
    fun markCompleted(context: Context) {
        prefs(context).edit().putBoolean(KEY_COMPLETED, true).commit()
    }

    /**
     * One-shot existing-install detection: silently marks completion
     * when any user-data signal is present (a returning owner never
     * sees the tour). Runs the workspace-DB, prefs, and disk probes on
     * [ioDispatcher]. Failing probes degrade to "no signal" — the
     * detection never crashes the launch path and never fabricates
     * data. Returns whether existing data was detected.
     */
    suspend fun detectExistingInstall(
        context: Context,
        core: CoreHandle,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Boolean = withContext(ioDispatcher) {
        val appContext = context.applicationContext
        val modelsDir = File(appContext.filesDir, "models")
        val existing = runCatching { coreUserData(core) }.getOrDefault(false) ||
            runCatching { diskUserData(appContext, modelsDir) }.getOrDefault(false)
        if (existing) markCompleted(appContext)
        existing
    }

    /** Captures (active or trashed) or paired devices in the vault DB. */
    private fun coreUserData(core: CoreHandle): Boolean =
        core.listCaptures(1u).isNotEmpty() ||
            core.listTrashedCaptures(1u).isNotEmpty() ||
            core.pairedDevices().isNotEmpty()

    /** Custom imports, installed catalog models, or the built-in
      *  Gemma 4 E2B bundle — any of them means the vault is adopted. */
    private fun diskUserData(appContext: Context, modelsDir: File): Boolean {
        val registry = ModelRegistry(appContext)
        return registry.customs().isNotEmpty() ||
            ModelsDiskProbe.probeInstalledModels(modelsDir).isNotEmpty() ||
            builtinBundleInstalled(modelsDir)
    }

    /** Built-in Gemma 4 E2B bundle present at its exact pinned size —
      *  the same integrity check as the Models screen's
      *  `litertBuiltinInstalled` flag. */
    private fun builtinBundleInstalled(modelsDir: File): Boolean {
        val file = LiteRtPreset.modelFile(modelsDir)
        return file.isFile && file.length() == LiteRtPreset.SIZE_BYTES
    }

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}