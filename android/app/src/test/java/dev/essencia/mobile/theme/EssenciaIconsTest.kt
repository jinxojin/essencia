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