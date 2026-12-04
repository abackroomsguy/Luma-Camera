package studio.luma.gallery

import org.junit.Assert.*
import org.junit.Test

class ColorGradeTest {
    private fun output(grade: ColorGrade, pixel: Int): Int =
        grade.pixel(pixel, pixel, pixel, pixel, pixel, 0f)

    @Test
    fun neutralSettingsPreservePixelsAndAlpha() {
        val grade = ColorGrade(emptyMap(), null)
        val random = java.util.Random(13)
        repeat(4096) {
            val value = random.nextInt()
            assertEquals(value, output(grade, value))
        }
    }

    @Test
    fun fullDesaturationAndExposureUseIndependentControls() {
        val source = 0xff8a5631.toInt()
        val neutral = output(ColorGrade(mapOf("Saturation" to -1f), null), source)
        val brighter =
            output(ColorGrade(mapOf("Saturation" to -1f, "Exposure" to .5f), null), source)
        assertEquals(neutral and 255, (neutral ushr 8) and 255)
        assertEquals(neutral and 255, (neutral ushr 16) and 255)
        assertTrue((brighter and 255) > (neutral and 255))
    }

    @Test
    fun cubeIdentityInterpolatesBetweenSamples() {
        val cube =
            ColorCube.read(
                sequence {
                    yield("LUT_3D_SIZE 2")
                    for (b in 0..1) for (g in 0..1) for (r in 0..1) yield("$r $g $b")
                }
            )
        val random = java.util.Random(17)
        repeat(1024) {
            val rgb = random.nextInt() and 0xffffff
            assertEquals(rgb, cube.map(rgb))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun incompleteCubeIsRejected() {
        ColorCube.read(sequenceOf("LUT_3D_SIZE 2", "0 0 0"))
    }
}
