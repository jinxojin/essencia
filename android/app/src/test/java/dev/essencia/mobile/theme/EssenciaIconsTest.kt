package dev.essencia.mobile.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Icon-pack routing (2026-12-24 icon handout): every glyph resolves in
 *  both packs, the packs never collide for a glyph, and pref parsing is
 *  honest about unknown values. */
class EssenciaIconsTest {

    @Test
    fun everyIconRoutesToADifferentResourceInBothPacks() {
        assertEquals(29, UiIcon.entries.size)
        for (icon in UiIcon.entries) {
            val classic = EssenciaIcons.resource(EssenciaIconPack.Classic, icon)
            val dot = EssenciaIcons.resource(EssenciaIconPack.DotMatrix, icon)
            assertNotEquals("packs must differ for $icon", classic, dot)
        }
    }

    @Test
    fun dockIconsHaveDistinctActiveAndInactiveDrawablesInBothPacks() {
        // 2026-12-24 dock-pair handout: the 4 dock destinations carry an
        // active (filled/bold) and an inactive (outlined/hollow) twin in
        // both packs; every other glyph ignores the selected flag.
        val dockIcons = listOf(UiIcon.ForYou, UiIcon.Library, UiIcon.Search, UiIcon.Settings)
        for (icon in dockIcons) {
            for (pack in EssenciaIconPack.entries) {
                assertNotEquals(
                    "$icon needs distinct active/inactive drawables in $pack",
                    EssenciaIcons.resource(pack, icon, selected = true),
                    EssenciaIcons.resource(pack, icon, selected = false),
                )
            }
            assertNotEquals(
                "packs must differ for inactive $icon",
                EssenciaIcons.resource(EssenciaIconPack.Classic, icon, selected = false),
                EssenciaIcons.resource(EssenciaIconPack.DotMatrix, icon, selected = false),
            )
        }
        for (icon in listOf(UiIcon.Copy, UiIcon.Sync)) {
            for (pack in EssenciaIconPack.entries) {
                assertEquals(
                    "non-dock $icon must ignore the selected flag in $pack",
                    EssenciaIcons.resource(pack, icon, selected = true),
                    EssenciaIcons.resource(pack, icon, selected = false),
                )
            }
        }
    }

    @Test
    fun prefParsingFallsBackToClassic() {
        assertEquals(EssenciaIconPack.Classic, EssenciaIconPack.fromPref(null))
        assertEquals(EssenciaIconPack.Classic, EssenciaIconPack.fromPref(""))
        assertEquals(EssenciaIconPack.Classic, EssenciaIconPack.fromPref("bogus"))
        assertEquals(EssenciaIconPack.Classic, EssenciaIconPack.fromPref("classic"))
        assertEquals(EssenciaIconPack.DotMatrix, EssenciaIconPack.fromPref("dot_matrix"))
    }

    @Test
    fun packLabelsAreTheHandoutNames() {
        assertEquals("Classic", EssenciaIconPack.Classic.label)
        assertEquals("Dot Matrix", EssenciaIconPack.DotMatrix.label)
    }
}