package dev.essencia.mobile.theme

import android.content.Context
import android.content.res.Configuration

/** User-selectable theme style persisted in `essencia_theme`. */
enum class ThemeMode(
    val storageValue: String,
    val label: String,
) {
    System("system", "System"),
    Light("light", "Light"),
    Dark("dark", "Dark"),
    ;

    companion object {
        fun fromStorage(raw: String?): ThemeMode =
            entries.firstOrNull { it.storageValue == raw } ?: System
    }
}

/** Single owner for `essencia_theme` SharedPreferences and palette resolution. */
object ThemePrefs {
    const val PREFS_NAME = "essencia_theme"
    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_EXTRA_DARK = "extra_dark"
    const val KEY_ICON_PACK = "icon_pack"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadThemeMode(context: Context): ThemeMode =
        ThemeMode.fromStorage(prefs(context).getString(KEY_THEME_MODE, ThemeMode.System.storageValue))

    /** apply(), not commit(): theme taps must not block the main thread on disk I/O. */
    fun saveThemeMode(context: Context, mode: ThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.storageValue).apply()
    }

    fun loadExtraDark(context: Context): Boolean =
        prefs(context).getBoolean(KEY_EXTRA_DARK, false)

    fun saveExtraDark(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_EXTRA_DARK, enabled).apply()
    }

    fun loadIconPack(context: Context): EssenciaIconPack =
        EssenciaIconPack.fromPref(prefs(context).getString(KEY_ICON_PACK, null))

    /**
     * commit(), not apply(): widget and notification refreshers read the pack
     * back through [EssenciaIcons.savedIconPack] right after this call, so the
     * write must land before they re-render.
     */
    fun saveIconPack(context: Context, pack: EssenciaIconPack) {
        prefs(context).edit().putString(KEY_ICON_PACK, pack.prefValue).commit()
    }

    fun resolvePalette(
        mode: ThemeMode,
        extraDark: Boolean,
        systemDark: Boolean,
    ): EssenciaPalette = when (mode) {
        ThemeMode.Light -> EssenciaPalette.Light
        ThemeMode.Dark -> if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
        ThemeMode.System -> if (systemDark) {
            if (extraDark) EssenciaPalette.ExtraDark else EssenciaPalette.Dark
        } else {
            EssenciaPalette.Light
        }
    }

    fun resolvePalette(context: Context, systemDark: Boolean): EssenciaPalette =
        resolvePalette(
            mode = loadThemeMode(context),
            extraDark = loadExtraDark(context),
            systemDark = systemDark,
        )

    fun isSystemDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
