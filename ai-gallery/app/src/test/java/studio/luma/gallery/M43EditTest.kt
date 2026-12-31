package studio.luma.gallery

import luma.m43.M43Adjustments
import luma.m43.M43Metadata
import luma.m43.M43Recipe
import luma.m43.M43Style
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M43EditTest {
    private val recipe =
        M43Recipe(
            style = M43Style.PORTRAIT,
            adjustments = M43Adjustments(contrast = .2f, temperature = -.1f),
            strength = .8f,
        )

    @Test
    fun recipeIsAcceptedForOrdinarySourcesOnly() {
        val resolved = resolveM43Recipe(recipe, sourceIsM43 = false)
        assertNotNull(resolved)
        assertEquals(M43Style.PORTRAIT, resolved!!.style)
        assertEquals(.8f, resolved.strength)
        assertNull(resolveM43Recipe(null, sourceIsM43 = true))
    }

    @Test(expected = IllegalArgumentException::class)
    fun alreadyDevelopedImageRejectsSecondM43Application() {
        resolveM43Recipe(recipe, sourceIsM43 = true)
    }

    @Test
    fun exportedMarkerRoundTripsAndStatesLimitations() {
        val fields = m43ExifFields(recipe)
        assertTrue(M43Metadata.isM43(fields["UserComment"]))
        assertTrue(M43Metadata.isM43(fields["ImageDescription"]))
        assertTrue(fields["ImageDescription"]!!.contains("not Panasonic RAW"))
        val decoded = M43Recipe.decode(fields["UserComment"])
        assertNotNull(decoded)
        assertEquals(M43Style.PORTRAIT, decoded!!.style)
        assertEquals(recipe.adjustments, decoded.adjustments)
    }
}
