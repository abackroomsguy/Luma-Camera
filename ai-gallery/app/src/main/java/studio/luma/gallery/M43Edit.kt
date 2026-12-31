package studio.luma.gallery

import luma.m43.M43InputSpace
import luma.m43.M43Recipe

internal const val M43_REAPPLY_MESSAGE =
    "This image already carries M43 metadata; re-applying M43 is disabled to avoid double development"

/**
 * Resolve the M43 recipe for an edit rendered from [sourceIsM43]. Gallery saves
 * never force re-application: a derivative that already contains an M43 marker
 * must be treated as a finished render (only ordinary edits may refine it).
 */
internal fun resolveM43Recipe(
    recipe: M43Recipe?,
    sourceIsM43: Boolean,
): M43Recipe? {
    if (recipe == null) return null
    require(!sourceIsM43) { M43_REAPPLY_MESSAGE }
    // Android's Bitmap/ImageDecoder path yields packed sRGB ISP pixels; never
    // reinterpret them as Panasonic RAW or apply a display P3 matrix twice.
    return recipe.copy(input = M43InputSpace.SRGB_ISP)
}

internal fun m43ExifFields(recipe: M43Recipe): Map<String, String> {
    val marker = recipe.encode()
    return mapOf(
        "Software" to "Luma M43 ${recipe.profileVersion}",
        "ImageDescription" to
            "AI Gallery M43 derivative; display-referred ISP adaptation, not Panasonic RAW\n$marker",
        "UserComment" to marker,
    )
}
