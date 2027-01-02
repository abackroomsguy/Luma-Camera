package dev.a55.lens

import luma.m43.M43Adjustments
import luma.m43.M43ColorEngine
import luma.m43.M43ColorMath
import luma.m43.M43InputSpace
import luma.m43.M43Lut
import luma.m43.M43Metadata
import luma.m43.M43ProfileRegistry
import luma.m43.M43Recipe
import luma.m43.M43Style

private var checks = 0

private fun must(value: Boolean, message: String) {
    checks++
    check(value) { message }
}

private fun luma(argb: Int): Float =
    .2126f * ((argb ushr 16) and 255) / 255f +
        .7152f * ((argb ushr 8) and 255) / 255f +
        .0722f * (argb and 255) / 255f

private fun recipeRoundTrip() {
    val recipe = M43Recipe(
        style = M43Style.PORTRAIT,
        adjustments = M43Adjustments(contrast = .2f, saturation = -.1f, sharpness = .3f,
            noiseReduction = .1f, highlights = -.2f, shadows = .15f, temperature = .25f, tint = -.05f),
        strength = .73f,
    )
    val text = recipe.encode()
    must(M43Metadata.isM43(text), "marker not detected")
    must(M43Metadata.find(text) == text, "marker extraction failed")
    must(M43Metadata.isM43("prefix\n$text\nsuffix"), "embedded marker not detected")
    val decoded = M43Recipe.decode(text)
    must(decoded != null, "recipe did not decode")
    must(decoded!!.style == recipe.style, "style round-trip")
    must(decoded.strength == recipe.strength, "strength round-trip")
    must(decoded.adjustments.contrast == recipe.adjustments.contrast, "contrast round-trip")
    must(decoded.adjustments.temperature == recipe.adjustments.temperature, "temperature round-trip")
    must(M43Recipe.decode("not a marker") == null, "false marker accepted")
    must(M43ProfileRegistry.stillStyles().size == 6, "still style count")
    must(M43ProfileRegistry.videoStyles().map { it.style } ==
        listOf(M43Style.CINELIKE_D, M43Style.CINELIKE_V), "video-only styles")
}

private fun identityAtZeroStrength() {
    val pixels = IntArray(4096) { i ->
        val x = i and 63
        val y = i shr 6
        (0xff shl 24) or ((x * 4) shl 16) or ((y * 4) shl 8) or ((x + y) * 2 and 255)
    }
    val before = pixels.copyOf()
    for (style in M43Style.entries) {
        val out = M43ColorEngine.processArgb(pixels, 64, 64, M43Recipe(style = style, strength = 0f))
        must(out.contentEquals(before), "strength 0 changed pixels for ${style.key}")
    }
    val inPlace = pixels.copyOf()
    M43ColorEngine.processArgbInPlace(inPlace, 64, 64, M43Recipe(strength = 0f))
    must(inPlace.contentEquals(before), "in-place strength 0 changed pixels")
}

private fun outputIsFiniteAndBounded() {
    val colors = intArrayOf(
        0xff000000.toInt(), 0xffffffff.toInt(), 0xffff0000.toInt(), 0xff00ff00.toInt(),
        0xff0000ff.toInt(), 0xff808080.toInt(), 0xff7f3f1f.toInt(), 0xff1f7fbf.toInt(),
    )
    for (style in M43Style.entries) {
        val pipeline = M43ColorEngine.compile(M43Recipe(style = style, strength = 1f))
        for (color in colors) {
            val out = pipeline.pixel(color)
            must((out ushr 24) == 0xff, "alpha changed for ${style.key}")
            for (shift in intArrayOf(16, 8, 0)) {
                val channel = (out ushr shift) and 255
                must(channel in 0..255, "channel out of range")
            }
        }
    }
}

private fun neutralRampIsMonotonic() {
    for (style in M43Style.entries) {
        val pipeline = M43ColorEngine.compile(M43Recipe(style = style, strength = 1f))
        var previous = -1f
        for (i in 0..255) {
            val argb = (0xff shl 24) or (i shl 16) or (i shl 8) or i
            val value = luma(pipeline.pixel(argb))
            must(value >= previous - 1.01f / 255f, "neutral ramp reversed for ${style.key} at $i")
            previous = value
        }
    }
}

private fun lutRoundTrip() {
    val identity = M43Lut.identity(3)
    val sample = identity.sample(.2f, .6f, .9f)
    must(kotlin.math.abs(sample[0] - .2f) < 1e-6f, "LUT red")
    must(kotlin.math.abs(sample[1] - .6f) < 1e-6f, "LUT green")
    must(kotlin.math.abs(sample[2] - .9f) < 1e-6f, "LUT blue")
    val parsed = M43Lut.readCube(identity.toCube("round trip"))
    must(parsed.size == 3, "LUT size round-trip")
    val again = parsed.sample(.75f, .25f, .5f)
    must(kotlin.math.abs(again[0] - .75f) < 1e-5f, "parsed LUT red")
    must(kotlin.math.abs(again[1] - .25f) < 1e-5f, "parsed LUT green")
    must(kotlin.math.abs(again[2] - .5f) < 1e-5f, "parsed LUT blue")

    val generated = M43ColorEngine.generateLut(M43Recipe(style = M43Style.STANDARD), 3)
    must(generated.size == 3, "generated LUT size")
    val mapped = generated.sample(.5f, .5f, .5f)
    val direct = M43ColorEngine.compile(M43Recipe(style = M43Style.STANDARD)).pixel(0xff808080.toInt())
    must(kotlin.math.abs(mapped[0] - ((direct ushr 16) and 255) / 255f) < .02f, "LUT/direct red mismatch")
    must(kotlin.math.abs(mapped[1] - ((direct ushr 8) and 255) / 255f) < .02f, "LUT/direct green mismatch")
    must(kotlin.math.abs(mapped[2] - (direct and 255) / 255f) < .02f, "LUT/direct blue mismatch")
}

private fun flashSafety() {
    var now = 0L
    val interlock = FlashSafetyInterlock(clockMs = { now })
    must(interlock.request(true, userInitiated = true, flashAvailable = true) ==
        TorchDecision.DENIED_AUTOMATED_TEST, "default state must deny torch")
    interlock.setAutomatedTest(false)
    must(interlock.request(true, userInitiated = true, flashAvailable = true) == TorchDecision.ALLOWED,
        "manual torch should be allowed after explicit normal launch")
    must(interlock.isOn, "torch state not on")
    now = 1_000_000
    must(interlock.isOn, "manual torch must stay on until turned off")
    must(interlock.request(true, true, true) == TorchDecision.ALLOWED, "torch should stay enabled")

    interlock.setAutomatedTest(true)
    must(!interlock.isOn, "automated test did not force torch off")
    must(interlock.request(true, true, true) == TorchDecision.DENIED_AUTOMATED_TEST,
        "automated test did not deny torch")
    interlock.setAutomatedTest(false)
    must(interlock.request(true, true, true) == TorchDecision.ALLOWED,
        "torch must re-enable immediately after clearing a restriction")

    now = 2_500
    must(interlock.request(true, userInitiated = false, flashAvailable = true) ==
        TorchDecision.DENIED_NOT_USER_INITIATED, "implicit torch not denied")
    must(interlock.request(true, true, true) == TorchDecision.ALLOWED,
        "denied request must not impose a cooldown")
    must(interlock.request(true, true, flashAvailable = false) == TorchDecision.DENIED_NO_FLASH,
        "missing flash not denied")
    interlock.setThermalStatus(FlashSafetyInterlock.THERMAL_SEVERE)
    must(interlock.request(true, true, true) == TorchDecision.DENIED_THERMAL, "thermal denial")
    interlock.setThermalStatus(0)
    must(interlock.request(true, true, true) == TorchDecision.ALLOWED,
        "torch must recover immediately after thermal clears")
    now = 3_000
    interlock.setEnabled(false)
    must(interlock.request(true, true, true) == TorchDecision.DENIED_DISABLED, "disabled denial")
    interlock.setEnabled(true)
    now = 3_600
    must(interlock.request(false, true, true) == TorchDecision.ALLOWED, "off request denied")
    must(!interlock.isOn, "off request left torch on")
    must(interlock.recentEvents().isNotEmpty(), "safety events not recorded")
    must(!interlock.allowCaptureFlash, "capture flash must always be off")
}


/** A flat patch must not brighten when the spatial stage runs after color encoding. */
private fun spatialRowsAndEncoding() {
    val source = IntArray(8 * 8) { 0x7f806040 }
    val before = source.copyOf()
    for (style in M43Style.entries) for (strength in listOf(.25f, 1f)) {
        val recipe = M43Recipe(style = style, strength = strength)
        val expected = M43ColorEngine.processPixel(source[0], recipe)
        val result = M43ColorEngine.processArgb(source, 8, 8, recipe)
        must(source.contentEquals(before), "spatial processing modified source")
        must(result.size == source.size, "spatial result size")
        for (value in result) {
            must((value ushr 24) == 0x7f, "spatial alpha changed")
            for (shift in intArrayOf(16, 8, 0)) {
                val actual = (value ushr shift) and 255
                val target = (expected ushr shift) and 255
                must(kotlin.math.abs(actual - target) <= 1,
                    "spatial stage changed flat patch for ${style.key}/$strength: $actual vs $target")
            }
        }
        if (style == M43Style.MONOCHROME && strength < 1f) {
            val center = result[4 * 8 + 4]
            must(((center ushr 16) and 255) != (center and 255),
                "partial monochrome was forced to full monochrome")
        }
    }
    // Any multi-row nonzero-strength image used to throw while copying row 1.
    val gradient = IntArray(9 * 7) { i ->
        val value = 32 + (i / 9) * 24
        (0xff shl 24) or (value shl 16) or (value shl 8) or value
    }
    val output = M43ColorEngine.processArgb(gradient, 9, 7, M43Recipe())
    for (row in 1 until 7) {
        must(luma(output[row * 9 + 4]) >= luma(output[(row - 1) * 9 + 4]),
            "spatial rows misplaced at $row")
    }
    val checker = IntArray(8 * 8) { i -> if (((i / 8) + (i % 8)) % 2 == 0) 0xff2080c0.toInt() else 0xffd06020.toInt() }
    val weak = M43ColorEngine.processArgb(checker, 8, 8, M43Recipe(strength = .00001f))
    must(weak.contentEquals(checker), "near-zero strength applies full spatial filtering")
}

private fun lutDomainAndAlpha() {
    for (invalid in listOf(-.01f, 1.01f, Float.NaN, Float.POSITIVE_INFINITY)) {
        val data = M43Lut.identity(2).data.copyOf()
        data[4] = invalid
        must(runCatching { M43Lut(2, data) }.isFailure,
            "unsupported LUT output accepted: $invalid")
    }
    val endpoints = M43Lut.identity(2)
    must(endpoints.sample(0f, 0f, 0f).contentEquals(floatArrayOf(0f, 0f, 0f)),
        "SDR LUT rejected or changed zero endpoint")
    must(endpoints.sample(1f, 1f, 1f).contentEquals(floatArrayOf(1f, 1f, 1f)),
        "SDR LUT rejected or changed one endpoint")
    val doubleDomain = M43Lut.readCube(M43Lut.identity(3).toCube()
        .replace("DOMAIN_MAX 1.0 1.0 1.0", "DOMAIN_MAX 2.0 2.0 2.0"))
    val half = doubleDomain.sample(.25f, .5f, 1f)
    must(kotlin.math.abs(half[0] - .125f) < 1e-6f, "LUT domain red normalization")
    must(kotlin.math.abs(half[1] - .25f) < 1e-6f, "LUT domain green normalization")
    must(kotlin.math.abs(half[2] - .5f) < 1e-6f, "LUT domain blue normalization")
    val shifted = M43Lut.readCube(M43Lut.identity(3).toCube()
        .replace("DOMAIN_MIN 0.0 0.0 0.0", "DOMAIN_MIN -1.0 -1.0 -1.0"))
    val shiftedSample = shifted.sample(.5f, .25f, .75f)
    must(kotlin.math.abs(shiftedSample[0] - .75f) < 1e-6f, "shifted LUT domain red")
    must(kotlin.math.abs(shiftedSample[1] - .625f) < 1e-6f, "shifted LUT domain green")
    must(kotlin.math.abs(shiftedSample[2] - .875f) < 1e-6f, "shifted LUT domain blue")
    for (alpha in listOf(0, 64, 127, 255)) {
        val pixel = (alpha shl 24) or 0x804020
        must((M43Lut.identity(3).mapArgb(pixel) ushr 24) == alpha, "LUT lost alpha")
        must((M43ColorEngine.processPixel(pixel, M43Recipe()) ushr 24) == alpha, "analytic profile lost alpha")
        must((M43ColorEngine.processPixel(pixel, M43Recipe(lut = doubleDomain)) ushr 24) == alpha,
            "LUT profile lost alpha")
    }
}

private fun whiteBalanceBasisAndGpuTransfer() {
    val rgbToXyz = floatArrayOf(
        .4124564f, .3575761f, .1804375f,
        .2126729f, .7151522f, .0721750f,
        .0193339f, .1191920f, .9503041f,
    )
    fun apply(m: FloatArray, v: FloatArray) = FloatArray(3) { row ->
        m[row * 3] * v[0] + m[row * 3 + 1] * v[1] + m[row * 3 + 2] * v[2]
    }
    val rgb = floatArrayOf(.25f, .4f, .7f)
    val d65 = M43ColorMath.cctToXy(6500f)
    for (kelvin in listOf(3000f, 6500f, 9000f)) {
        val target = M43ColorMath.cctToXy(kelvin)
        val xyzAdapt = M43ColorMath.bradford(
            M43ColorMath.xyToXyz(d65[0], d65[1]),
            M43ColorMath.xyToXyz(target[0], target[1]),
        )
        val expectedXyz = apply(xyzAdapt, apply(rgbToXyz, rgb))
        val actualXyz = apply(rgbToXyz, apply(M43ColorMath.whiteBalanceMatrix(kelvin, 0f), rgb))
        for (channel in 0..2) {
            must(kotlin.math.abs(actualXyz[channel] - expectedXyz[channel]) < 2e-6f,
                "white balance matrix used wrong color basis at $kelvin/$channel")
        }
    }
    for (space in M43InputSpace.entries) {
        val gpu = M43ColorEngine.gpuProfile(M43Recipe(input = space))
        must(gpu.inputTransfer == space.transfer, "GPU transfer omitted for $space")
        must(gpu.inputMatrix.contentEquals(space.toLinearSrgb), "GPU input matrix differs for $space")
    }
}

fun main() {
    recipeRoundTrip()
    identityAtZeroStrength()
    outputIsFiniteAndBounded()
    neutralRampIsMonotonic()
    lutRoundTrip()
    spatialRowsAndEncoding()
    lutDomainAndAlpha()
    whiteBalanceBasisAndGpuTransfer()
    flashSafety()
    println("PASS M43 host tests ($checks assertions)")
}
