package luma.m43

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Immutable 3D LUT in Adobe .cube ordering: red varies fastest, then green,
 * then blue. Values are display-referred sRGB in 0..1. Interpolation is
 * tetrahedral, which avoids the diagonal creases of trilinear interpolation
 * and is deterministic between the CPU and GPU implementations.
 */
class M43Lut(
    val size: Int,
    val data: FloatArray,
    val title: String = "Luma M43 LUT",
) {
    init {
        require(size in 2..65) { "M43 LUT size must be 2..65" }
        require(data.size == size * size * size * 3) {
            "M43 LUT has ${data.size} values, expected ${size * size * size * 3}"
        }
        require(data.all { it.isFinite() }) { "M43 LUT contains a non-finite value" }
        require(data.all { it in 0f..1f }) {
            "Extended-range LUT outputs are unsupported; SDR M43 LUT components must be in 0..1"
        }
    }

    private fun at(i: Int, j: Int, k: Int, c: Int): Float =
        data[((k * size + j) * size + i) * 3 + c]

    /** Samples the LUT. Inputs and output are display-referred 0..1 sRGB. */
    fun sample(r: Float, g: Float, b: Float): FloatArray {
        val out = FloatArray(3)
        sampleInto(clamp01(r), clamp01(g), clamp01(b), out)
        return out
    }

    fun sampleInto(r: Float, g: Float, b: Float, out: FloatArray) {
        val n = size - 1
        val rf = clamp01(r) * n
        val gf = clamp01(g) * n
        val bf = clamp01(b) * n
        val i = floor(rf).toInt().coerceIn(0, n - 1)
        val j = floor(gf).toInt().coerceIn(0, n - 1)
        val k = floor(bf).toInt().coerceIn(0, n - 1)
        val fr = rf - i
        val fg = gf - j
        val fb = bf - k
        for (c in 0..2) {
            val c000 = at(i, j, k, c)
            val c100 = at(i + 1, j, k, c)
            val c010 = at(i, j + 1, k, c)
            val c001 = at(i, j, k + 1, c)
            val c110 = at(i + 1, j + 1, k, c)
            val c101 = at(i + 1, j, k + 1, c)
            val c011 = at(i, j + 1, k + 1, c)
            val c111 = at(i + 1, j + 1, k + 1, c)
            val value = when {
                fr >= fg && fg >= fb ->
                    c000 + fr * (c100 - c000) + fg * (c110 - c100) + fb * (c111 - c110)
                fr >= fb && fb >= fg ->
                    c000 + fr * (c100 - c000) + fb * (c101 - c100) + fg * (c111 - c101)
                fb >= fr && fr >= fg ->
                    c000 + fb * (c001 - c000) + fr * (c101 - c001) + fg * (c111 - c101)
                fb >= fg && fg >= fr ->
                    c000 + fb * (c001 - c000) + fg * (c011 - c001) + fr * (c111 - c011)
                fg >= fb && fb >= fr ->
                    c000 + fg * (c010 - c000) + fb * (c011 - c010) + fr * (c111 - c011)
                else ->
                    c000 + fg * (c010 - c000) + fr * (c110 - c010) + fb * (c111 - c110)
            }
            out[c] = clamp01(value)
        }
    }

    fun mapArgb(argb: Int): Int {
        val r = ((argb ushr 16) and 255) / 255f
        val g = ((argb ushr 8) and 255) / 255f
        val b = (argb and 255) / 255f
        val out = sample(r, g, b)
        return (argb and -0x1000000) or (packRgb(out[0], out[1], out[2]) and 0x00ffffff)
    }

    /** Exports an Adobe .cube file. This is the Android-compatible asset format. */
    fun toCube(title: String = this.title): String = buildString {
        appendLine("TITLE \"${title.replace('"', '\'')}\"")
        appendLine("LUT_3D_SIZE $size")
        appendLine("DOMAIN_MIN 0.0 0.0 0.0")
        appendLine("DOMAIN_MAX 1.0 1.0 1.0")
        for (k in 0 until size) for (j in 0 until size) for (i in 0 until size) {
            append(fmt6(at(i, j, k, 0))).append(' ')
            append(fmt6(at(i, j, k, 1))).append(' ')
            appendLine(fmt6(at(i, j, k, 2)))
        }
    }

    fun blend(other: M43Lut, amount: Float): M43Lut {
        require(other.size == size) { "LUT sizes differ" }
        val t = clamp01(amount)
        return M43Lut(size, FloatArray(data.size) { data[it] + (other.data[it] - data[it]) * t }, title)
    }

    companion object {
        fun identity(size: Int = 33): M43Lut {
            require(size in 2..65)
            val data = FloatArray(size * size * size * 3)
            val n = size - 1
            var p = 0
            for (k in 0 until size) for (j in 0 until size) for (i in 0 until size) {
                data[p++] = i.toFloat() / n
                data[p++] = j.toFloat() / n
                data[p++] = k.toFloat() / n
            }
            return M43Lut(size, data, "Identity $size")
        }

        fun readCube(lines: Sequence<String>): M43Lut {
            var size = 0
            var title = "Luma M43 LUT"
            var data = FloatArray(0)
            var cursor = 0
            var domainMin = floatArrayOf(0f, 0f, 0f)
            var domainMax = floatArrayOf(1f, 1f, 1f)
            for (raw in lines) {
                require(raw.length <= 4096) { "Invalid LUT line" }
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("TITLE", ignoreCase = true)) {
                    title = line.substringAfter('"', "").substringBefore('"').ifBlank { title }
                    continue
                }
                val parts = line.split(Regex("\\s+"))
                when (parts[0].uppercase()) {
                    "LUT_3D_SIZE" -> {
                        require(size == 0) { "Duplicate LUT_3D_SIZE" }
                        size = parts.getOrNull(1)?.toIntOrNull() ?: error("Invalid LUT size")
                        require(size in 2..65) { "Supported LUT sizes are 2..65" }
                        data = FloatArray(size * size * size * 3)
                    }
                    "DOMAIN_MIN" -> domainMin = triplet(parts, 1)
                    "DOMAIN_MAX" -> domainMax = triplet(parts, 1)
                    "LUT_1D_SIZE" -> error("1D LUTs are not supported by M43Lut")
                    else -> {
                        require(size > 0) { "LUT data before LUT_3D_SIZE" }
                        require(cursor + 3 <= data.size) { "Too many LUT entries" }
                        val v = triplet(parts, 0)
                        for (c in 0..2) data[cursor + c] = v[c]
                        cursor += 3
                    }
                }
            }
            require(size > 0 && cursor == data.size) { "Incomplete 3D LUT" }
            require((0..2).all { domainMax[it] > domainMin[it] }) { "Invalid LUT domain" }
            if (domainMin.contentEquals(floatArrayOf(0f, 0f, 0f)) &&
                domainMax.contentEquals(floatArrayOf(1f, 1f, 1f))
            ) return M43Lut(size, data, title)
            // Resample a non-unit domain into the engine's fixed 0..1 domain.
            val out = FloatArray(data.size)
            val src = M43Lut(size, data, title)
            var p = 0
            for (k in 0 until size) for (j in 0 until size) for (i in 0 until size) {
                // LUT samples span DOMAIN_MIN..DOMAIN_MAX. Map each engine
                // coordinate in 0..1 into that normalized source lattice.
                val r = (i.toFloat() / (size - 1) - domainMin[0]) / (domainMax[0] - domainMin[0])
                val g = (j.toFloat() / (size - 1) - domainMin[1]) / (domainMax[1] - domainMin[1])
                val b = (k.toFloat() / (size - 1) - domainMin[2]) / (domainMax[2] - domainMin[2])
                val v = src.sample(r, g, b)
                out[p++] = v[0]; out[p++] = v[1]; out[p++] = v[2]
            }
            return M43Lut(size, out, title)
        }

        fun readCube(text: String): M43Lut = readCube(text.lineSequence())

        private fun triplet(parts: List<String>, offset: Int): FloatArray {
            require(parts.size >= offset + 3) { "Expected three LUT components" }
            return FloatArray(3) { c ->
                parts[offset + c].toFloatOrNull()?.also {
                    require(it.isFinite())
                } ?: error("Invalid LUT component")
            }
        }

        private fun fmt6(v: Float): String =
            String.format(java.util.Locale.US, "%.6f", v)
    }
}

/** Flattened LUT atlas used by the GLES uploader. */
internal fun M43Lut.toAtlas(): FloatArray = data.copyOf()

internal fun M43Lut.atlasWidth(tile: Int = size): Int = size * tile
