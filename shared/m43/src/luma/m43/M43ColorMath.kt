package luma.m43

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Color-science primitives shared by the CPU engine, tests and calibration docs. */
object M43ColorMath {
    val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    private val BRADFORD = floatArrayOf(
        0.8951f, 0.2664f, -0.1614f,
        -0.7502f, 1.7135f, 0.0367f,
        0.0389f, -0.0685f, 1.0296f,
    )
    private val BRADFORD_INV = floatArrayOf(
        0.9869929f, -0.1470543f, 0.1599627f,
        0.4323053f, 0.5183603f, 0.0492912f,
        -0.0085287f, 0.0400428f, 0.9684867f,
    )

    fun srgbToLinear(v: Float): Float {
        val x = v.coerceIn(0f, 1f)
        return if (x <= .04045f) x / 12.92f else ((x + .055f) / 1.055f).pow(2.4f)
    }

    fun linearToSrgb(v: Float): Float {
        val x = v.coerceIn(0f, 1f)
        return if (x <= .0031308f) x * 12.92f else 1.055f * x.pow(1f / 2.4f) - .055f
    }

    fun multiply3(a: FloatArray, b: FloatArray): FloatArray {
        require(a.size == 9 && b.size == 9)
        return FloatArray(9) { i ->
            val row = i / 3
            val col = i % 3
            a[row * 3] * b[col] +
                a[row * 3 + 1] * b[3 + col] +
                a[row * 3 + 2] * b[6 + col]
        }
    }

    /** Kim et al. cubic approximation of the Planckian locus. */
    fun cctToXy(kelvin: Float): FloatArray {
        val t = kelvin.coerceIn(2000f, 12000f)
        val x = if (t <= 4000f) {
            -0.2661239e9f / (t * t * t) - 0.2343589e6f / (t * t) +
                0.8776956e3f / t + 0.179910f
        } else {
            -3.0258469e9f / (t * t * t) + 2.1070379e6f / (t * t) +
                0.2226347e3f / t + 0.240390f
        }
        val y = when {
            t <= 2222f -> -1.1063814f * x * x * x - 1.34811020f * x * x +
                2.18555832f * x - 0.20219683f
            t <= 4000f -> -0.9549476f * x * x * x - 1.37418593f * x * x +
                2.09137015f * x - 0.16748867f
            else -> 3.0817580f * x * x * x - 5.87338670f * x * x +
                3.75112997f * x - 0.37001483f
        }
        return floatArrayOf(x, y)
    }

    fun xyToXyz(x: Float, y: Float): FloatArray {
        val yy = max(y, 1e-5f)
        return floatArrayOf(x / yy, 1f, (1f - x - y) / yy)
    }

    /** Bradford chromatic adaptation from one white point to another. */
    fun bradford(sourceXyz: FloatArray, destinationXyz: FloatArray): FloatArray {
        val srcCone = FloatArray(3) { i ->
            BRADFORD[i * 3] * sourceXyz[0] +
                BRADFORD[i * 3 + 1] * sourceXyz[1] +
                BRADFORD[i * 3 + 2] * sourceXyz[2]
        }
        val dstCone = FloatArray(3) { i ->
            BRADFORD[i * 3] * destinationXyz[0] +
                BRADFORD[i * 3 + 1] * destinationXyz[1] +
                BRADFORD[i * 3 + 2] * destinationXyz[2]
        }
        val diag = floatArrayOf(
            dstCone[0] / max(srcCone[0], 1e-6f), 0f, 0f,
            0f, dstCone[1] / max(srcCone[1], 1e-6f), 0f,
            0f, 0f, dstCone[2] / max(srcCone[2], 1e-6f),
        )
        return multiply3(BRADFORD_INV, multiply3(diag, BRADFORD))
    }

    /**
     * White-balance matrix in linear sRGB. Kelvin is the target illuminant:
     * lower values are warmer. Tint is positive magenta.
     */
    fun whiteBalanceMatrix(kelvin: Float, tint: Float): FloatArray {
        val k = kelvin.coerceIn(2000f, 12000f)
        val t = tint.coerceIn(-1f, 1f)
        if (abs(k - 6500f) < 1f && abs(t) < .001f) return IDENTITY.copyOf()
        val d65 = cctToXy(6500f)
        val target = cctToXy(k)
        val adapt = bradford(xyToXyz(d65[0], d65[1]), xyToXyz(target[0], target[1]))
        val tintMatrix = floatArrayOf(
            1f + .06f * t, 0f, 0f,
            0f, 1f - .12f * t, 0f,
            0f, 0f, 1f + .06f * t,
        )
        // Bradford operates in XYZ, while this function is consumed by the
        // linear-sRGB pipeline. Convert bases before applying the RGB tint.
        val rgbToXyz = floatArrayOf(
            .4124564f, .3575761f, .1804375f,
            .2126729f, .7151522f, .0721750f,
            .0193339f, .1191920f, .9503041f,
        )
        val xyzToRgb = floatArrayOf(
            3.2404542f, -1.5371385f, -.4985314f,
            -.9692660f, 1.8760108f, .0415560f,
            .0556434f, -.2040259f, 1.0572252f,
        )
        val rgbAdapt = multiply3(xyzToRgb, multiply3(adapt, rgbToXyz))
        return multiply3(tintMatrix, rgbAdapt)
    }

    fun hueDegrees(r: Float, g: Float, b: Float): Float {
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        if (delta < 1e-6f) return 0f
        val h = when (maxC) {
            r -> ((g - b) / delta) % 6f
            g -> (b - r) / delta + 2f
            else -> (r - g) / delta + 4f
        } * 60f
        return if (h < 0f) h + 360f else h
    }

    /** Smooth, continuous hue membership. Width is the half-width in degrees. */
    fun hueWeight(hueDegrees: Float, centerDegrees: Float, widthDegrees: Float): Float {
        if (widthDegrees <= 0f) return 0f
        val d = abs(((hueDegrees - centerDegrees + 540f) % 360f) - 180f)
        if (d >= widthDegrees) return 0f
        return .5f + .5f * cos(Math.PI * d / widthDegrees).toFloat()
    }

    /**
     * Monotonic film-style shoulder. x is normalized above the knee; output is
     * 0 at x=0 and 1 at x=1. The blend with linear keeps the slope positive.
     */
    fun softShoulder(x: Float, strength: Float): Float {
        val t = x.coerceIn(0f, 1f)
        val s = strength.coerceIn(0f, 1f)
        val shaped = kotlin.math.tanh(t) / kotlin.math.tanh(1f)
        return t + (shaped - t) * s
    }

    /** CIEDE2000 is implemented in the desktop calibration toolkit; this is the reference hook. */
    const val CIEDE2000_REFERENCE = "Sharma, Wu and Dalal (2005) implementation required in calibration toolkit"
}
