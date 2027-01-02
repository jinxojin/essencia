package dev.essencia.mobile.settings

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Test

/** App icon alias selection (2026-12-24 handout): the enabled-target
 *  seam picks the current icon and the apply order enables the target
 *  before disabling the others, so the launcher never has zero
 *  entries mid-switch. */
class AppIconManagerTest {

    @Test
    fun resolveAppIconPicksTheEnabledAlias() {
        assertEquals(
            AppIcon.Pixel,
            AppIconManager.resolveAppIcon { it == AppIcon.Pixel },
        )
        assertEquals(
            AppIcon.Bust,
            AppIconManager.resolveAppIcon { it == AppIcon.Bust },
        )
    }

    @Test
    fun resolveAppIconFallsBackToPicaWhenNothingIsEnabled() {
        // Fresh install: every alias reads DEFAULT, none ENABLED.
        assertEquals(
            AppIcon.Pica,
            AppIconManager.resolveAppIcon { false },
        )
    }

    @Test
    fun resolveAppIconPrefersEnumOrderWhenSeveralAreEnabled() {
        // Pica precedes Pixel in the enum, so Pica wins.
        assertEquals(
            AppIcon.Pica,
            AppIconManager.resolveAppIcon { it == AppIcon.Pica || it == AppIcon.Pixel },
        )
    }

    @Test
    fun applyOrderEnablesTargetFirstThenDisablesOthers() {
        AppIcon.entries.forEach { target ->
            val order = AppIconManager.applyOrder(target)
            // Every entry appears exactly once.
            assertEquals(AppIcon.entries.toSet(), order.map { it.first }.toSet())
            // First entry: the target, enabled.
            assertEquals(target, order.first().first)
            assertEquals(
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                order.first().second,
            )
            // Every later entry: disabled, and exactly the other icons.
            assertEquals(
                AppIcon.entries.filter { it != target }.toSet(),
                order.drop(1).map { it.first }.toSet(),
            )
            order.drop(1).forEach { (_, state) ->
                assertEquals(
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    state,
                )
            }
        }
    }
}