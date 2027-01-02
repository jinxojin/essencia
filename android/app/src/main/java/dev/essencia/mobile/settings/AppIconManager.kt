package dev.essencia.mobile.settings

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes
import dev.essencia.mobile.R

/** Launcher icon choice (Settings > Appearance, 2026-12-24 handout).
 *  Each entry maps to one exported `<activity-alias>` of
 *  `.EssenciaActivity`; the alias carries the adaptive icon. */
enum class AppIcon(
    val label: String,
    val aliasClassName: String,
    @DrawableRes val backgroundRes: Int,
    @DrawableRes val foregroundRes: Int,
) {
    Pica(
        label = "Pica",
        aliasClassName = "dev.essencia.mobile.MainActivity",
        backgroundRes = R.drawable.ic_launcher_background,
        foregroundRes = R.drawable.ic_launcher_foreground,
    ),
    Pixel(
        label = "Pixel",
        aliasClassName = "dev.essencia.mobile.MainActivityPixel",
        backgroundRes = R.drawable.ic_launcher_pixel_background,
        foregroundRes = R.drawable.ic_launcher_pixel_foreground,
    ),
    Bust(
        label = "Bust",
        aliasClassName = "dev.essencia.mobile.MainActivityBust",
        backgroundRes = R.drawable.ic_launcher_background,
        foregroundRes = R.drawable.ic_launcher_bust_foreground,
    ),
}

/** Toggles the launcher alias enabled state. Enabling the target
 *  before disabling the others guarantees the launcher always has at
 *  least one entry — a switch can never leave zero launcher icons. */
object AppIconManager {

    /** The alias currently enabled, or Pica when no alias is
     *  explicitly enabled (fresh install: `.MainActivity` reads
     *  DEFAULT, which the alias enables by default). */
    fun currentAppIcon(context: Context): AppIcon =
        resolveAppIcon { icon -> isAliasEnabled(context, icon) }

    /** Switch to [target]: no-op only when [target] is current and no
      *  other alias is enabled (2026-12-24 audit: enum-order resolution
      *  alone could leave a stale extra icon enabled next to the
      *  target, so the others are always disabled on a real switch). */
    fun applyAppIcon(context: Context, target: AppIcon) {
        val othersEnabled = AppIcon.entries.any {
            it != target && isAliasEnabled(context, it)
        }
        if (currentAppIcon(context) == target && !othersEnabled) return
        applyOrder(target).forEach { (icon, state) ->
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context.packageName, icon.aliasClassName),
                state,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    private fun isAliasEnabled(context: Context, icon: AppIcon): Boolean =
        context.packageManager
            .getComponentEnabledSetting(
                ComponentName(context.packageName, icon.aliasClassName),
            ) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    /** Testable seam: first enabled icon in enum order, Pica when
     *  nothing is explicitly enabled. */
    internal fun resolveAppIcon(isEnabled: (AppIcon) -> Boolean): AppIcon =
        AppIcon.entries.firstOrNull(isEnabled) ?: AppIcon.Pica

    /** Testable seam: enable the target first, then disable every
     *  other entry. The enable-before-disable order is the
     *  upgrade-safety invariant — never zero launcher entries. */
    internal fun applyOrder(target: AppIcon): List<Pair<AppIcon, Int>> =
        listOf(target to PackageManager.COMPONENT_ENABLED_STATE_ENABLED) +
            AppIcon.entries
                .filter { it != target }
                .map { it to PackageManager.COMPONENT_ENABLED_STATE_DISABLED }
}