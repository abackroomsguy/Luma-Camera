package luma.m43

import kotlin.math.roundToInt

/**
 * Luma M43 — a Panasonic Lumix DMC-G7-inspired photographic profile family.
 *
 * Calibration status: the built-in styles below are a documented visual
 * approximation derived from the G7 owner's manual, public Photo Style
 * descriptions. They are NOT measured
 * Panasonic color matrices and must not be presented as exact G7 reproduction.
 * Profiles fitted from paired RW2/JPEG data are exported separately by the
 * desktop calibration toolkit and carry an explicit provenance block.
 */
enum class M43Family { PHOTO, MONOCHROME, VIDEO }

/**
 * G7 Photo Style availability is taken from the DMC-G7 advanced owner's manual:
 * Standard, Vivid, Natural, Monochrome, Scenery, Portrait and Custom are still
 * styles; Cinelike D and Cinelike V are selectable only in Creative Video Mode.
 * Custom is represented by user adjustments rather than a separate enum entry.
 */
enum class M43Style(
    val key: String,
    val label: String,
    val family: M43Family,
    val stillAvailableOnG7: Boolean,
    val videoOnlyOnG7: Boolean,
    val summary: String,
) {
    STANDARD(
        "standard", "Standard", M43Family.PHOTO, true, false,
        "G7 default: balanced contrast, moderate saturation, restrained sharpening.",
    ),
    NATURAL(
        "natural", "Natural", M43Family.PHOTO, true, false,
        "Softer low-saturation rendering with gentler contrast.",
    ),
    VIVID(
        "vivid", "Vivid", M43Family.PHOTO, true, false,
        "Higher saturation and contrast with deeper greens and blues.",
    ),
    SCENERY(
        "scenery", "Scenery", M43Family.PHOTO, true, false,
        "Landscape-oriented blue sky and green foliage emphasis.",
    ),
    PORTRAIT(
        "portrait", "Portrait", M43Family.PHOTO, true, false,
        "Protected skin hue, smooth gradation and slightly warm neutrals.",
    ),
    MONOCHROME(
        "monochrome", "Monochrome", M43Family.MONOCHROME, true, false,
        "Neutral monochrome with a controlled contrast shoulder.",
    ),
    CINELIKE_D(
        "cinelike-d", "Cinelike D", M43Family.VIDEO, false, true,
        "Video-only flat gamma look: lifted shadows and compressed highlights.",
    ),
    CINELIKE_V(
        "cinelike-v", "Cinelike V", M43Family.VIDEO, false, true,
        "Video-only contrast-oriented film-like look with muted saturation.",
    );

    companion object {
        fun fromKey(key: String?): M43Style? =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) }
    }
}

/** Transfer function of the camera/ISP output being adapted. */
enum class M43Transfer { SRGB, BT709, LINEAR }

/**
 * The A55 does not expose RAW_SENSOR through its current Camera2 interface.
 * These inputs are therefore display-referred ISP outputs, never treated as RAW.
 */
enum class M43InputSpace(
    val label: String,
    val transfer: M43Transfer,
    /** Row-major 3x3 matrix from the input primaries to linear sRGB. */
    val toLinearSrgb: FloatArray,
) {
    SRGB_ISP(
        "sRGB ISP output", M43Transfer.SRGB,
        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
    ),
    DISPLAY_P3_ISP(
        "Display P3 ISP output", M43Transfer.SRGB,
        floatArrayOf(
            1.224745f, -0.224904f, 0.000000f,
            -0.042058f, 1.042081f, 0.000000f,
            -0.019642f, -0.078655f, 1.098297f,
        ),
    ),
    BT709_VIDEO(
        "BT.709 video", M43Transfer.BT709,
        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
    ),
    LINEAR_SRGB(
        "Linear sRGB", M43Transfer.LINEAR,
        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
    ),
}

/**
 * User adjustments. Values are normalized so the same recipe can drive the CPU
 * reference engine, the GLES preview and the gallery editor.
 */
data class M43Adjustments(
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val sharpness: Float = 0f,
    val noiseReduction: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    /** Positive is warmer. */
    val temperature: Float = 0f,
    /** Positive is magenta, negative is green. */
    val tint: Float = 0f,
) {
    init {
        for (v in listOf(
            contrast, saturation, sharpness, noiseReduction,
            highlights, shadows, temperature, tint,
        )) require(v.isFinite() && v in -1f..1f) { "M43 adjustment outside -1..1" }
    }

    fun encode(): String = listOf(
        "c" to contrast, "s" to saturation, "sh" to sharpness, "nr" to noiseReduction,
        "hi" to highlights, "lo" to shadows, "t" to temperature, "g" to tint,
    ).joinToString(",") { (k, v) -> "$k=${fmt(v)}" }

    companion object {
        fun decode(text: String?): M43Adjustments {
            if (text.isNullOrBlank()) return M43Adjustments()
            val map = text.split(',').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).toFloatOrNull()
            }.toMap()
            fun v(key: String) = (map[key] ?: 0f).coerceIn(-1f, 1f)
            return M43Adjustments(
                contrast = v("c"), saturation = v("s"), sharpness = v("sh"),
                noiseReduction = v("nr"), highlights = v("hi"), shadows = v("lo"),
                temperature = v("t"), tint = v("g"),
            )
        }
    }
}

/**
 * Complete, non-destructive M43 recipe. A recipe is metadata; the original
 * pixels are never overwritten by the engine.
 */
data class M43Recipe(
    val style: M43Style = M43Style.STANDARD,
    val adjustments: M43Adjustments = M43Adjustments(),
    /** 0 = untouched, 1 = full profile. */
    val strength: Float = 1f,
    val input: M43InputSpace = M43InputSpace.SRGB_ISP,
    val profileVersion: String = M43ProfileRegistry.VERSION,
    /** Optional fitted LUT; when present it replaces the analytic style stage. */
    val lut: M43Lut? = null,
    /** Explicit provenance for fitted profiles. */
    val provenance: String = M43ProfileRegistry.APPROXIMATION_PROVENANCE,
) {
    init {
        require(strength.isFinite() && strength in 0f..1f) { "M43 strength outside 0..1" }
        require(profileVersion.isNotBlank())
    }

    fun withStrength(value: Float) = copy(strength = value.coerceIn(0f, 1f))
    fun withStyle(value: M43Style) = copy(style = value)
    fun withAdjustments(value: M43Adjustments) = copy(adjustments = value)

    /** Stable EXIF-safe marker. Deliberately short and parseable. */
    fun encode(): String = buildString {
        append(M43Metadata.PREFIX)
        append("v=").append(profileVersion.replace('|', '_').replace('\n', ' '))
        append("|style=").append(style.key)
        append("|strength=").append(fmt(strength))
        append("|input=").append(input.name)
        append("|adj=").append(adjustments.encode())
        if (lut != null) append("|lut=").append(lut.size)
        append("|provenance=").append(provenance.replace('|', '_').replace('\n', ' '))
    }

    companion object {
        fun decode(text: String?): M43Recipe? {
            val marker = M43Metadata.find(text) ?: return null
            val fields = marker.split('|').drop(1).mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i) to part.substring(i + 1)
            }.toMap()
            val style = M43Style.fromKey(fields["style"]) ?: return null
            val strength = fields["strength"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
            val input = fields["input"]?.let { name ->
                M43InputSpace.entries.firstOrNull { it.name == name }
            } ?: M43InputSpace.SRGB_ISP
            return M43Recipe(
                style = style,
                adjustments = M43Adjustments.decode(fields["adj"]),
                strength = strength,
                input = input,
                profileVersion = fields["v"] ?: M43ProfileRegistry.VERSION,
                provenance = fields["provenance"] ?: M43ProfileRegistry.APPROXIMATION_PROVENANCE,
            )
        }
    }
}

object M43Metadata {
    const val PREFIX = "M43|"

    fun find(text: String?): String? {
        if (text == null) return null
        val at = text.indexOf(PREFIX)
        if (at < 0) return null
        val end = text.indexOf('\n', at).let { if (it < 0) text.length else it }
        return text.substring(at, end).trim()
    }

    fun isM43(text: String?): Boolean = find(text) != null
}

internal fun fmt(value: Float): String =
    String.format(java.util.Locale.US, "%.4f", value)

internal fun clamp01(value: Float): Float = when {
    value.isNaN() -> 0f
    value < 0f -> 0f
    value > 1f -> 1f
    else -> value
}

internal fun clamp(value: Float, lo: Float, hi: Float): Float =
    if (value.isNaN()) lo else value.coerceIn(lo, hi)

internal fun packRgb(r: Float, g: Float, b: Float): Int =
    (0xff shl 24) or
        ((clamp01(r) * 255f).roundToInt() shl 16) or
        ((clamp01(g) * 255f).roundToInt() shl 8) or
        (clamp01(b) * 255f).roundToInt()
