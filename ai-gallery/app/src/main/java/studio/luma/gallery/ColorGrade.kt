package studio.luma.gallery

import kotlin.math.*

/** Values are normalized to -1..1. Curves use fixed x-coordinates and adjustable y-values. */
internal class ColorGrade(values: Map<String, Float>, private val cube: ColorCube?) {
    private fun Map<String, Float>.v(key: String) = get(key) ?: 0f

    private val vibrance = values.v("Vibrance")
    private val saturation = values.v("Saturation")
    private val vignette = values.v("Vignette")
    private val sharp = values.v("Sharpness") * 1.8f
    private val clarity = values.v("Clarity")
    private val haze = values.v("Dehaze")
    private val smooth = values.v("Noise reduction")
    val needsNeighbors = sharp != 0f || smooth != 0f
    private val sectors =
        listOf("Red", "Orange", "Yellow", "Green", "Cyan", "Blue", "Purple", "Magenta")
    private val centers = floatArrayOf(0f, 30f, 60f, 120f, 180f, 240f, 275f, 315f)
    private val hue = sectors.map { values.v("$it hue") }.toFloatArray()
    private val sat = sectors.map { values.v("$it saturation") }.toFloatArray()
    private val lum = sectors.map { values.v("$it lightness") }.toFloatArray()
    private val selective = (hue + sat + lum).any { it != 0f }
    private val channels =
        Array(3) { channel ->
            val channelName = listOf("Red", "Green", "Blue")[channel]
            val contrast = 2.0.pow(values.v("Contrast").toDouble()).toFloat()
            val gain = 2.0.pow(values.v("Exposure") * 3.0).toFloat()
            val temp = values.v("Temperature") * .12f
            val tint = values.v("Tint") * .08f
            val balance =
                when (channel) {
                    0 -> 1f + temp + tint
                    1 -> 1f - tint
                    else -> 1f - temp + tint
                }
            fun curve(x: Float, name: String): Float {
                val p = x.coerceIn(0f, 1f) * 4f
                val i = min(3, p.toInt())
                fun point(n: Int): Float =
                    when (n) {
                        1 -> .25f + values.v("$name low") * .24f
                        2 -> .50f + values.v("$name mid") * .24f
                        3 -> .75f + values.v("$name high") * .24f
                        else -> n * .25f
                    }
                return point(i) + (point(i + 1) - point(i)) * (p - i)
            }
            FloatArray(256) { index ->
                val x = index / 255f
                val linear = if (x <= .04045f) x / 12.92f else ((x + .055f) / 1.055f).pow(2.4f)
                val e = linear * gain * balance
                var y = if (e <= .0031308f) e * 12.92f else 1.055f * e.pow(1f / 2.4f) - .055f
                val low = 1f - x
                y += values.v("Shadows") * (4 * x * low * low * low) * .5f
                y += values.v("Highlights") * (4 * low * x * x * x) * .5f
                y +=
                    values.v("Whites") * x * x * x * x * .32f +
                        values.v("Blacks") * low * low * low * low * .32f
                curve(curve(((y - .5f) * contrast) + .5f, "Master"), channelName)
            }
        }

    fun pixel(
        p: Int,
        left: Int,
        right: Int,
        up: Int,
        down: Int,
        radial: Float,
        localLuma: Float = 0f,
    ): Int {
        fun channel(s: Int, c: Int): Float {
            val mid = (p ushr s) and 255
            if (!needsNeighbors) return channels[c][mid]
            fun get(n: Int) = (n ushr s) and 255
            val mean = (get(left) + get(right) + get(up) + get(down)) * .25f
            val delta = mid - mean
            val index =
                mid + sharp * delta - delta * smooth * (1f - abs(delta) / 32f).coerceIn(0f, 1f)
            return channels[c][index.roundToInt().coerceIn(0, 255)]
        }
        var r = channel(16, 0)
        var g = channel(8, 1)
        var b = channel(0, 2)
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val chroma = maxC - minC
        if (selective && chroma > .001f) {
            var h =
                when (maxC) {
                    r -> (g - b) / chroma
                    g -> (b - r) / chroma + 2
                    else -> (r - g) / chroma + 4
                } * 60f
            if (h < 0f) h += 360f
            var i = centers.indexOfLast { it <= h }.coerceAtLeast(0)
            val j = (i + 1) % centers.size
            val w = (h - centers[i]) / ((if (j == 0) 360f else centers[j]) - centers[i])
            fun mix(a: FloatArray) = a[i] + (a[j] - a[i]) * w
            h = ((h + mix(hue) * 50f + 360f) % 360f) / 60f
            val l = ((maxC + minC) * .5f + mix(lum) * .25f).coerceIn(0f, 1f)
            val s =
                (chroma / max(.001f, 1f - abs(maxC + minC - 1f)) * (1f + mix(sat))).coerceIn(0f, 1f)
            val c = (1f - abs(2 * l - 1)) * s
            val x = c * (1f - abs(h % 2 - 1))
            val m = l - c * .5f
            r =
                m +
                    when (h.toInt()) {
                        0,
                        5 -> c
                        1,
                        4 -> x
                        else -> 0f
                    }
            g =
                m +
                    when (h.toInt()) {
                        1,
                        2 -> c
                        0,
                        3 -> x
                        else -> 0f
                    }
            b =
                m +
                    when (h.toInt()) {
                        3,
                        4 -> c
                        2,
                        5 -> x
                        else -> 0f
                    }
        }
        if (haze != 0f) {
            val air = minOf(r, g, b).coerceIn(0f, 1f)
            val transmission = (1f - .6f * haze * air).coerceAtLeast(.4f)
            r = (r - (1f - transmission) * .96f) / transmission
            g = (g - (1f - transmission) * .96f) / transmission
            b = (b - (1f - transmission) * .96f) / transmission
        }
        if (clarity != 0f) {
            val origLuma =
                (((p ushr 16) and 255) * .2126f +
                    ((p ushr 8) and 255) * .7152f +
                    (p and 255) * .0722f) / 255f
            val change = (origLuma - localLuma).coerceIn(-.22f, .22f) * clarity
            r += change
            g += change
            b += change
        }
        val l = .2126f * r + .7152f * g + .0722f * b
        val mult = 1f + saturation + vibrance * (1f - chroma)
        val edge = 1f - vignette * radial * .8f
        fun byte(x: Float) = ((l + (x - l) * mult) * edge * 255f).roundToInt().coerceIn(0, 255)
        val rgb = (byte(r) shl 16) or (byte(g) shl 8) or byte(b)
        return (p and -0x1000000) or (cube?.map(rgb) ?: rgb)
    }
}

/** Adobe .cube ordering: red varies fastest, then green, then blue. */
internal class ColorCube(
    private val n: Int,
    private val table: FloatArray,
    private val lo: FloatArray,
    private val hi: FloatArray,
) {
    fun map(rgb: Int): Int {
        fun axis(c: Int, channel: Int) =
            (((c / 255f - lo[channel]) / (hi[channel] - lo[channel])).coerceIn(0f, 1f)) * (n - 1)
        val r = axis(rgb ushr 16, 0)
        val g = axis((rgb ushr 8) and 255, 1)
        val b = axis(rgb and 255, 2)
        val i = min(r.toInt(), n - 2)
        val j = min(g.toInt(), n - 2)
        val k = min(b.toInt(), n - 2)
        val base = (i + n * (j + n * k)) * 3
        fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
        fun lookup(c: Int): Int {
            fun row(off: Int) = mix(table[off + c], table[off + c + 3], r - i)
            fun plane(off: Int) = mix(row(off), row(off + 3 * n), g - j)
            return (255f * mix(plane(base), plane(base + 3 * n * n), b - k))
                .roundToInt()
                .coerceIn(0, 255)
        }
        return (lookup(0) shl 16) or (lookup(1) shl 8) or lookup(2)
    }

    companion object {
        fun read(lines: Sequence<String>): ColorCube {
            var size = 0
            var data = FloatArray(0)
            var cursor = 0
            var lo = floatArrayOf(0f, 0f, 0f)
            var hi = floatArrayOf(1f, 1f, 1f)
            for (raw in lines) {
                require(raw.length <= 2048) { "Invalid LUT line" }
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty() || line.startsWith("TITLE ")) continue
                val parts = line.split(Regex("\\s+"))
                fun triplet(offset: Int): FloatArray {
                    require(parts.size == offset + 3)
                    return FloatArray(3) {
                        parts[it + offset].toFloat().also { v -> require(v.isFinite()) }
                    }
                }
                when (parts[0]) {
                    "LUT_3D_SIZE" -> {
                        require(size == 0)
                        size = parts[1].toInt()
                        require(size in 2..65) { "Supported LUT sizes are 2–65" }
                        data = FloatArray(size * size * size * 3)
                    }
                    "DOMAIN_MIN" -> lo = triplet(1)
                    "DOMAIN_MAX" -> hi = triplet(1)
                    else -> {
                        require(cursor + 3 <= data.size)
                        triplet(0).copyInto(data, cursor)
                        cursor += 3
                    }
                }
            }
            require(size > 0 && cursor == data.size && (0..2).all { hi[it] > lo[it] }) {
                "Incomplete 3D LUT"
            }
            return ColorCube(size, data, lo, hi)
        }
    }
}
