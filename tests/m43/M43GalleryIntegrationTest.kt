package studio.luma.gallery

import luma.m43.M43Adjustments
import luma.m43.M43Metadata
import luma.m43.M43ProfileRegistry
import luma.m43.M43Recipe
import luma.m43.M43Style

private var checks = 0

private fun must(value: Boolean, message: String) {
    checks++
    check(value) { message }
}

fun main() {
    val recipe = M43Recipe(
        style = M43Style.PORTRAIT,
        adjustments = M43Adjustments(contrast = .2f, temperature = -.1f),
        strength = .8f,
    )
    val resolved = resolveM43Recipe(recipe, sourceIsM43 = false)
    must(resolved != null && resolved.style == M43Style.PORTRAIT, "gallery accepts ordinary source")
    must(resolved!!.strength == .8f, "gallery preserves strength")
    must(resolved.input == luma.m43.M43InputSpace.SRGB_ISP, "gallery input is display-referred sRGB")
    must(resolveM43Recipe(null, sourceIsM43 = true) == null, "no M43 recipe remains a no-op")
    val rejected = runCatching { resolveM43Recipe(recipe, sourceIsM43 = true) }
    must(rejected.isFailure, "gallery refuses double M43 development")
    must(rejected.exceptionOrNull()?.message == M43_REAPPLY_MESSAGE, "guard message is explicit")

    val fields = m43ExifFields(recipe)
    must(fields["Software"] == "Luma M43 ${M43ProfileRegistry.VERSION}", "software marker")
    must(M43Metadata.isM43(fields["UserComment"]), "user comment carries M43 marker")
    must(M43Metadata.isM43(fields["ImageDescription"]), "image description carries M43 marker")
    must(fields["ImageDescription"]!!.contains("not Panasonic RAW"), "provenance disclaimer")
    val decoded = M43Recipe.decode(fields["UserComment"])
    must(decoded != null && decoded.style == M43Style.PORTRAIT, "gallery marker round-trip")
    must(decoded!!.adjustments == recipe.adjustments, "gallery adjustments round-trip")
    println("PASS gallery M43 host tests ($checks assertions)")
}
