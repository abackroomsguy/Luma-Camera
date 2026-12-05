package luma.m43

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** One G7-inspired style. Parameters are normalized approximations, not measurements. */
data class M43StyleProfile(
    val style: M43Style,
    val contrast: Float,
    val saturation: Float,
    val shadows: Float,
    val highlights: Float,
    /** Positive warms the white point. */
    val warmth: Float,
    val tint: Float,
    val skinProtection: Float,
    val foliage: Float,
    val sky: Float,
    val sharpness: Float,
    val noiseReduction: Float,
    val monochrome: Boolean,
    /** Hue rotations in degrees; continuous in the CbCr plane. */
    val hueRotation: Float = 0f,
    val greenHue: Float = 0f,
    val skyHue: Float = 0f,
    val skinHue: Float = 0f,
    /** Linear-light rendering matrix. Kept mild because no measured G7 matrix is claimed. */
    val matrix: FloatArray = IDENTITY,
    val description: String = "",
) {
    companion object {
        val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    }
}

object M43ProfileRegistry {
    /** Asset/schema version. Change when recipe semantics change. */
    const val VERSION = "1.0.1-g7inspired"

    const val APPROXIMATION_PROVENANCE =
        "G7-inspired visual approximation from public manual descriptions; not a measured Panasonic transform"

    val styles: List<M43StyleProfile> = listOf(
        M43StyleProfile(
            M43Style.STANDARD, contrast = .08f, saturation = .04f, shadows = .04f,
            highlights = .18f, warmth = .04f, tint = 0f, skinProtection = .38f,
            foliage = .02f, sky = .03f, sharpness = .12f, noiseReduction = .08f,
            monochrome = false, greenHue = -1.2f, skyHue = 1.0f, skinHue = .4f,
            matrix = floatArrayOf(1.005f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, .995f),
            description = "Balanced G7-style baseline.",
        ),
        M43StyleProfile(
            M43Style.NATURAL, contrast = -.03f, saturation = -.07f, shadows = .02f,
            highlights = .12f, warmth = .02f, tint = 0f, skinProtection = .45f,
            foliage = 0f, sky = 0f, sharpness = .04f, noiseReduction = .12f,
            monochrome = false, greenHue = -.4f, skyHue = .4f, skinHue = .2f,
            matrix = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            description = "Soft, low-saturation rendering.",
        ),
        M43StyleProfile(
            M43Style.VIVID, contrast = .19f, saturation = .27f, shadows = 0f,
            highlights = .23f, warmth = .03f, tint = 0f, skinProtection = .28f,
            foliage = .10f, sky = .13f, sharpness = .22f, noiseReduction = .04f,
            monochrome = false, greenHue = -2.0f, skyHue = 1.8f, skinHue = .3f,
            matrix = floatArrayOf(1.02f, -.004f, 0f, 0f, 1.01f, 0f, 0f, 0f, 1.015f),
            description = "High saturation and contrast.",
        ),
        M43StyleProfile(
            M43Style.SCENERY, contrast = .15f, saturation = .19f, shadows = .03f,
            highlights = .28f, warmth = -.02f, tint = 0f, skinProtection = .30f,
            foliage = .19f, sky = .21f, sharpness = .20f, noiseReduction = .05f,
            monochrome = false, greenHue = -2.5f, skyHue = 2.4f, skinHue = .2f,
            matrix = floatArrayOf(1f, 0f, 0f, 0f, 1.015f, 0f, 0f, 0f, 1.025f),
            description = "Landscape blue and green emphasis.",
        ),
        M43StyleProfile(
            M43Style.PORTRAIT, contrast = -.04f, saturation = -.02f, shadows = .08f,
            highlights = .15f, warmth = .10f, tint = .015f, skinProtection = .82f,
            foliage = -.02f, sky = -.02f, sharpness = .06f, noiseReduction = .18f,
            monochrome = false, greenHue = -.5f, skyHue = .3f, skinHue = 1.2f,
            matrix = floatArrayOf(1.008f, .004f, 0f, 0f, 1f, 0f, 0f, 0f, .988f),
            description = "Skin-protected portrait rendering.",
        ),
        M43StyleProfile(
            M43Style.MONOCHROME, contrast = .17f, saturation = -1f, shadows = .02f,
            highlights = .20f, warmth = 0f, tint = 0f, skinProtection = 0f,
            foliage = 0f, sky = 0f, sharpness = .18f, noiseReduction = .08f,
            monochrome = true,
            description = "Neutral monochrome.",
        ),
        M43StyleProfile(
            M43Style.CINELIKE_D, contrast = -.28f, saturation = -.16f, shadows = .22f,
            highlights = .38f, warmth = .02f, tint = -.005f, skinProtection = .55f,
            foliage = -.02f, sky = -.04f, sharpness = .04f, noiseReduction = .16f,
            monochrome = false, greenHue = -.8f, skyHue = .6f, skinHue = .4f,
            matrix = floatArrayOf(1.006f, .003f, 0f, 0f, 1f, 0f, 0f, 0f, .991f),
            description = "Flat video gamma look.",
        ),
        M43StyleProfile(
            M43Style.CINELIKE_V, contrast = .10f, saturation = -.04f, shadows = .12f,
            highlights = .30f, warmth = .06f, tint = .01f, skinProtection = .60f,
            foliage = .02f, sky = .02f, sharpness = .10f, noiseReduction = .10f,
            monochrome = false, greenHue = -1.0f, skyHue = 1.0f, skinHue = .7f,
            matrix = floatArrayOf(1.006f, .002f, 0f, 0f, 1f, 0f, 0f, 0f, .994f),
            description = "Contrast-oriented video look.",
        ),
    )

    fun profile(style: M43Style): M43StyleProfile =
        styles.first { it.style == style }

    fun defaultRecipe(style: M43Style = M43Style.STANDARD): M43Recipe =
        M43Recipe(style = style)

    fun stillStyles(): List<M43StyleProfile> = styles.filter { it.style.stillAvailableOnG7 }
    fun videoStyles(): List<M43StyleProfile> = styles.filter { it.style.videoOnlyOnG7 }
}

/**
 * CPU reference implementation of the Luma M43 pipeline. The same recipe
 * drives the GPU preview, the full-resolution export and the gallery editor.
 */
object M43ColorEngine {
    const val VERSION = M43ProfileRegistry.VERSION

    private const val N = 4096
    private val srgbDecode = FloatArray(N + 1) { i ->
        val v = i.toFloat() / N
        if (v <= .04045f) v / 12.92f else ((v + .055f) / 1.055f).pow(2.4f)
    }
    private val srgbEncode = IntArray(N + 1) { i ->
        val v = i.toFloat() / N
        val e = if (v <= .0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - .055f
        (e * 255f + .5f).toInt().coerceIn(0, 255)
    }
    internal val bt709Decode = FloatArray(N + 1) { i ->
        val v = i.toFloat() / N
        if (v < .081f) v / 4.5f else ((v + .099f) / 1.099f).pow(1f / .45f)
    }
    private val srgbEncodeFloat = FloatArray(N + 1) { srgbEncode[it] / 255f }

    internal fun encodeFloat(index: Int): Float =
        srgbEncodeFloat[index.coerceIn(0, N)]

    internal fun decodeSrgb(v: Float): Float =
        srgbDecode[(v.coerceIn(0f, 1f) * N + .5f).toInt().coerceIn(0, N)]

    private fun encodeSrgb(v: Float): Int =
        srgbEncode[(v.coerceIn(0f, 1f) * N + .5f).toInt().coerceIn(0, N)]

    /** Compiles a recipe once. Reuse this for full images and LUT generation. */
    fun compile(recipe: M43Recipe): M43Pipeline {
        require(recipe.strength in 0f..1f)
        return M43Pipeline(recipe)
    }

    fun processArgb(
        source: IntArray,
        width: Int,
        height: Int,
        recipe: M43Recipe,
        cancelled: () -> Boolean = { false },
    ): IntArray {
        require(width > 0 && height > 0 && source.size >= width * height) {
            "Invalid M43 image dimensions"
        }
        val out = source.copyOf(width * height)
        processArgbInPlace(out, width, height, recipe, cancelled)
        return out
    }

    /**
     * In-place variant used by full-resolution development to avoid a second
     * multi-megapixel IntArray allocation. Spatial filtering still uses rolling
     * row buffers, so peak memory remains bounded.
     */
    fun processArgbInPlace(
        pixels: IntArray,
        width: Int,
        height: Int,
        recipe: M43Recipe,
        cancelled: () -> Boolean = { false },
    ) {
        require(width > 0 && height > 0 && pixels.size >= width * height) {
            "Invalid M43 image dimensions"
        }
        if (recipe.strength <= 0f) return
        val pipeline = compile(recipe)
        for (i in 0 until width * height) {
            if ((i and 0x3fff) == 0 && cancelled()) throw java.util.concurrent.CancellationException()
            pixels[i] = pipeline.pixel(pixels[i])
        }
        if (pipeline.spatial) {
            applySpatial(pixels, width, height,
                pipeline.sharpness * recipe.strength,
                pipeline.noiseReduction * recipe.strength,
                pipeline.monochrome && recipe.strength >= 1f && recipe.lut == null,
                cancelled)
        }
    }

    fun processPixel(argb: Int, recipe: M43Recipe): Int = compile(recipe).pixel(argb)

    /** A 33^3 LUT sampled from the analytic engine. Used for export and GPU upload. */
    fun generateLut(recipe: M43Recipe, size: Int = 33): M43Lut {
        require(size in 2..65)
        if (recipe.lut != null) return recipe.lut
        val pipeline = compile(recipe.copy(lut = null))
        val data = FloatArray(size * size * size * 3)
        val n = size - 1
        var p = 0
        for (k in 0 until size) for (j in 0 until size) for (i in 0 until size) {
            val r = i.toFloat() / n
            val g = j.toFloat() / n
            val b = k.toFloat() / n
            val argb = (0xff shl 24) or
                ((r * 255f + .5f).toInt().coerceIn(0, 255) shl 16) or
                ((g * 255f + .5f).toInt().coerceIn(0, 255) shl 8) or
                (b * 255f + .5f).toInt().coerceIn(0, 255)
            val out = pipeline.pixel(argb, spatial = false)
            data[p++] = ((out ushr 16) and 255) / 255f
            data[p++] = ((out ushr 8) and 255) / 255f
            data[p++] = (out and 255) / 255f
        }
        return M43Lut(size, data, "Luma M43 ${recipe.style.label} ${recipe.profileVersion}")
    }

    fun gpuProfile(recipe: M43Recipe): M43GpuProfile = M43GpuProfile.from(recipe)

    /**
     * Applies luminance unsharp masking and chroma-biased noise reduction.
     * The rolling row buffers keep peak memory near three scanlines.
     */
    private fun applySpatial(
        pixels: IntArray,
        width: Int,
        height: Int,
        sharpness: Float,
        noiseReduction: Float,
        monochrome: Boolean,
        cancelled: () -> Boolean,
    ) {
        if (width < 3 || height < 3) return
        val sh = sharpness.coerceIn(0f, 1.5f)
        val nr = noiseReduction.coerceIn(0f, 1.5f)
        if (sh < .001f && nr < .001f) return
        var prev = IntArray(width)
        var curr = IntArray(width)
        var next = IntArray(width)
        val out = IntArray(width)
        pixels.copyInto(curr, 0, 0, width)
        pixels.copyInto(next, 0, width, 2 * width)
        for (y in 0 until height) {
            if ((y and 31) == 0 && cancelled()) throw java.util.concurrent.CancellationException()
            if (y == 0) curr.copyInto(prev) else {
                val t = prev; prev = curr; curr = next; next = t
                if (y + 1 < height) pixels.copyInto(next, 0, (y + 1) * width, (y + 2) * width)
                else curr.copyInto(next)
            }
            for (x in 0 until width) {
                val p = curr[x]
                val r = ((p ushr 16) and 255) / 255f
                val g = ((p ushr 8) and 255) / 255f
                val b = (p and 255) / 255f
                val l = .2126f * r + .7152f * g + .0722f * b
                val cb = (b - l) / 1.8556f
                val cr = (r - l) / 1.5748f
                val xl = if (x > 0) x - 1 else x
                val xr = if (x + 1 < width) x + 1 else x
                val n0 = prev[x]; val n1 = next[x]; val n2 = curr[xl]; val n3 = curr[xr]
                fun luma(q: Int) = (
                    .2126f * ((q ushr 16) and 255) +
                        .7152f * ((q ushr 8) and 255) +
                        .0722f * (q and 255)
                    ) / 255f
                fun cbOf(q: Int): Float {
                    val rr = ((q ushr 16) and 255) / 255f
                    val gg = ((q ushr 8) and 255) / 255f
                    val bb = (q and 255) / 255f
                    val ll = .2126f * rr + .7152f * gg + .0722f * bb
                    return (bb - ll) / 1.8556f
                }
                fun crOf(q: Int): Float {
                    val rr = ((q ushr 16) and 255) / 255f
                    val gg = ((q ushr 8) and 255) / 255f
                    val bb = (q and 255) / 255f
                    val ll = .2126f * rr + .7152f * gg + .0722f * bb
                    return (rr - ll) / 1.5748f
                }
                val avgY = (luma(n0) + luma(n1) + luma(n2) + luma(n3)) * .25f
                var nl = l + (avgY - l) * nr * .16f
                var ncb = cb + ((cbOf(n0) + cbOf(n1) + cbOf(n2) + cbOf(n3)) * .25f - cb) * nr * .55f
                var ncr = cr + ((crOf(n0) + crOf(n1) + crOf(n2) + crOf(n3)) * .25f - cr) * nr * .55f
                if (sh > 0f) {
                    val detail = (l - avgY).coerceIn(-.18f, .18f)
                    nl = (nl + detail * sh * .62f).coerceIn(0f, 1f)
                }
                if (monochrome) {
                    val v = (nl * 255f + .5f).toInt().coerceIn(0, 255)
                    out[x] = (p and -0x1000000) or (v shl 16) or (v shl 8) or v
                } else {
                    val rr = nl + 1.5748f * ncr
                    val bb = nl + 1.8556f * ncb
                    val gg = (nl - .2126f * rr - .0722f * bb) / .7152f
                    val mapped = gamutMap(rr, gg, bb, nl)
                    // These channels are already display-referred sRGB from
                    // pipeline.pixel(). Quantize them; do not encode sRGB twice.
                    out[x] = (p and -0x1000000) or
                        (packRgb(mapped[0], mapped[1], mapped[2]) and 0x00ffffff)
                }
            }
            out.copyInto(pixels, y * width, 0, width)
        }
    }

    /** Hue-preserving gamut compression toward the pixel's luminance. */
    internal fun gamutMap(r: Float, g: Float, b: Float, luma: Float): FloatArray {
        val inside = r in 0f..1f && g in 0f..1f && b in 0f..1f
        if (inside) return floatArrayOf(r, g, b)
        var lo = 0f
        var hi = 1f
        repeat(12) {
            val t = (lo + hi) * .5f
            val rr = luma + (r - luma) * t
            val gg = luma + (g - luma) * t
            val bb = luma + (b - luma) * t
            if (rr in 0f..1f && gg in 0f..1f && bb in 0f..1f) lo = t else hi = t
        }
        val t = lo
        return floatArrayOf(
            clamp01(luma + (r - luma) * t),
            clamp01(luma + (g - luma) * t),
            clamp01(luma + (b - luma) * t),
        )
    }
}

class M43Pipeline internal constructor(recipe: M43Recipe) {
    val recipe: M43Recipe = recipe
    val style: M43StyleProfile = M43ProfileRegistry.profile(recipe.style)
    private val adj = recipe.adjustments
    val contrast = (style.contrast + adj.contrast).coerceIn(-1f, 1f)
    val saturation = (style.saturation + adj.saturation).coerceIn(-1f, 1f)
    val shadows = (style.shadows + adj.shadows).coerceIn(-1f, 1f)
    val highlights = (style.highlights + adj.highlights).coerceIn(-1f, 1f)
    val sharpness = (style.sharpness + adj.sharpness * .6f).coerceIn(0f, 1.5f)
    val noiseReduction = (style.noiseReduction + adj.noiseReduction * .6f).coerceIn(0f, 1.5f)
    val monochrome = style.monochrome || saturation <= -.999f
    val spatial = sharpness > .001f || noiseReduction > .001f
    val lut: M43Lut? = recipe.lut

    private val strength = recipe.strength
    private val inputMatrix = recipe.input.toLinearSrgb
    private val wbMatrix = M43ColorMath.whiteBalanceMatrix(
        6500f - (style.warmth + adj.temperature) * 2600f,
        style.tint + adj.tint,
    )
    internal fun wbMatrixCopy(): FloatArray = wbMatrix.copyOf()
    private val styleMatrix = style.matrix
    private val combined = M43ColorMath.multiply3(styleMatrix, M43ColorMath.multiply3(wbMatrix, inputMatrix))
    private val transfer = recipe.input.transfer
    private val decode: (Float) -> Float = when (transfer) {
        M43Transfer.SRGB -> { v -> M43ColorEngine.decodeSrgb(v) }
        M43Transfer.BT709 -> { v ->
            M43ColorEngine.bt709Decode[(v.coerceIn(0f, 1f) * 4096 + .5f).toInt().coerceIn(0, 4096)]
        }
        M43Transfer.LINEAR -> { v -> v.coerceIn(0f, 1f) }
    }

    /** Per-pixel color transform. Spatial detail is applied separately. */
    fun pixel(argb: Int, spatial: Boolean = true): Int {
        val or = ((argb ushr 16) and 255) / 255f
        val og = ((argb ushr 8) and 255) / 255f
        val ob = (argb and 255) / 255f
        if (strength <= 0f) return argb
        if (lut != null) {
            val mapped = lut.sample(or, og, ob)
            val r = or + (mapped[0] - or) * strength
            val g = og + (mapped[1] - og) * strength
            val b = ob + (mapped[2] - ob) * strength
            return (argb and -0x1000000) or (packRgb(r, g, b) and 0x00ffffff)
        }
        // 1. ISP output -> linear light -> linear sRGB.
        var r = decode(or)
        var g = decode(og)
        var b = decode(ob)
        // 2. Illuminant adaptation and the style's mild rendering matrix.
        val lr = combined[0] * r + combined[1] * g + combined[2] * b
        val lg = combined[3] * r + combined[4] * g + combined[5] * b
        val lb = combined[6] * r + combined[7] * g + combined[8] * b
        r = lr; g = lg; b = lb
        // 3. Monotonic highlight shoulder in linear light.
        val luma = .2126f * r + .7152f * g + .0722f * b
        if (luma > .00001f) {
            val shoulder = style.highlights.coerceIn(0f, .65f)
            if (shoulder > .001f) {
                val knee = .72f - .10f * shoulder
                if (luma > knee) {
                    val x = (luma - knee) / (1f - knee)
                    val shaped = tanh(x) / tanh(1f)
                    val y = knee + (1f - knee) * (x + (shaped - x) * shoulder)
                    val scale = y / luma
                    r *= scale; g *= scale; b *= scale
                }
            }
        }
        // 4. Hue-dependent chroma in Rec.709 YCbCr.
        var y = .2126f * r + .7152f * g + .0722f * b
        var cb = (b - y) / 1.8556f
        var cr = (r - y) / 1.5748f
        val hue = M43ColorMath.hueDegrees(r, g, b)
        val skin = M43ColorMath.hueWeight(hue, 30f, 30f)
        val foliage = M43ColorMath.hueWeight(hue, 120f, 58f)
        val sky = M43ColorMath.hueWeight(hue, 215f, 48f)
        if (monochrome) {
            cb = 0f; cr = 0f
        } else {
            var scale = 1f + saturation + style.foliage * foliage + style.sky * sky
            scale = 1f + (scale - 1f) * (1f - .75f * style.skinProtection * skin)
            scale = scale.coerceIn(0f, 2.4f)
            var angle = style.hueRotation + style.greenHue * foliage +
                style.skyHue * sky + style.skinHue * skin
            val rad = Math.toRadians(angle.toDouble()).toFloat()
            val c = cos(rad)
            val s = sin(rad)
            val ncb = (cb * c - cr * s) * scale
            val ncr = (cb * s + cr * c) * scale
            cb = ncb; cr = ncr
            r = y + 1.5748f * cr
            b = y + 1.8556f * cb
            g = (y - .2126f * r - .0722f * b) / .7152f
        }
        if (monochrome) {
            r = y; g = y; b = y
        }
        // 5. Gamut map before encoding.
        val mapped = M43ColorEngine.gamutMap(r, g, b, y)
        // 6. Encode once. No double gamma encoding.
        var rr = encode(mapped[0])
        var gg = encode(mapped[1])
        var bb = encode(mapped[2])
        // 7. Perceptual contrast, shadow and highlight response on encoded luma.
        val ey = .2126f * rr + .7152f * gg + .0722f * bb
        var ny = ey
        if (contrast > 0f) {
            val smooth = ey * ey * (3f - 2f * ey)
            ny = ey + contrast * .28f * (smooth - ey)
        } else if (contrast < 0f) {
            ny = .5f + (ey - .5f) * (1f + contrast * .55f)
        }
        ny += shadows * .14f * ey * (1f - ey) * (1f - ey)
        ny += highlights * .14f * ey * ey * (1f - ey)
        ny = clamp01(ny)
        if (monochrome) {
            rr = ny; gg = ny; bb = ny
        } else if (ey > .0001f) {
            val ratio = ny / ey
            rr = (rr * ratio).coerceIn(0f, 1f)
            gg = (gg * ratio).coerceIn(0f, 1f)
            bb = (bb * ratio).coerceIn(0f, 1f)
        } else {
            rr = ny; gg = ny; bb = ny
        }
        // 8. Strength blend is display-referred so zero is an exact identity.
        val outR = or + (rr - or) * strength
        val outG = og + (gg - og) * strength
        val outB = ob + (bb - ob) * strength
        return (argb and -0x1000000) or (packRgb(outR, outG, outB) and 0x00ffffff)
    }

    private fun encode(v: Float): Float {
        val index = (v.coerceIn(0f, 1f) * 4096f + .5f).toInt().coerceIn(0, 4096)
        return M43ColorEngine.encodeFloat(index)
    }
}

/** Flat uniform block for the GLES preview. Arrays are row-major. */
data class M43GpuProfile(
    val styleKey: String,
    val strength: Float,
    val contrast: Float,
    val saturation: Float,
    val shadows: Float,
    val highlights: Float,
    val kelvin: Float,
    val tint: Float,
    val skinProtection: Float,
    val foliage: Float,
    val sky: Float,
    val monochrome: Boolean,
    val sharpness: Float,
    val noiseReduction: Float,
    val matrix: FloatArray,
    val wbMatrix: FloatArray,
    val inputMatrix: FloatArray,
    val greenHue: Float,
    val skyHue: Float,
    val skinHue: Float,
    val hueRotation: Float,
    val lutSize: Int,
    val lutData: FloatArray?,
    val version: String,
    val inputTransfer: M43Transfer = M43Transfer.SRGB,
) {
    companion object {
        fun from(recipe: M43Recipe): M43GpuProfile {
            val p = M43ColorEngine.compile(recipe)
            return M43GpuProfile(
                styleKey = recipe.style.key,
                strength = recipe.strength,
                contrast = p.contrast,
                saturation = p.saturation,
                shadows = p.shadows,
                highlights = p.highlights,
                kelvin = 6500f - (p.style.warmth + recipe.adjustments.temperature) * 2600f,
                tint = p.style.tint + recipe.adjustments.tint,
                skinProtection = p.style.skinProtection,
                foliage = p.style.foliage,
                sky = p.style.sky,
                monochrome = p.monochrome,
                sharpness = p.sharpness,
                noiseReduction = p.noiseReduction,
                matrix = p.style.matrix.copyOf(),
                wbMatrix = p.wbMatrixCopy(),
                inputMatrix = recipe.input.toLinearSrgb.copyOf(),
                greenHue = p.style.greenHue,
                skyHue = p.style.skyHue,
                skinHue = p.style.skinHue,
                hueRotation = p.style.hueRotation,
                lutSize = recipe.lut?.size ?: 0,
                lutData = recipe.lut?.data?.copyOf(),
                version = recipe.profileVersion,
                inputTransfer = recipe.input.transfer,
            )
        }
    }
}
