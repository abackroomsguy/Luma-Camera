package studio.luma.gallery

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import luma.m43.M43ColorEngine
import luma.m43.M43Recipe
import java.util.UUID
import kotlin.math.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class EditFormat(
    val extension: String,
    val mime: String,
    val compression: Bitmap.CompressFormat,
) {
    JPEG("jpg", "image/jpeg", Bitmap.CompressFormat.JPEG),
    PNG("png", "image/png", Bitmap.CompressFormat.PNG),
    WebP("webp", "image/webp", Bitmap.CompressFormat.WEBP_LOSSY),
}

internal fun decodeEdit(
    context: Context,
    uri: Uri,
    longEdge: Int,
    bytesPerPixel: Long = 8,
): Bitmap {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.isMutableRequired = true
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        val largest = max(info.size.width, info.size.height)
        val factor = if (longEdge > 0) min(1.0, longEdge.toDouble() / largest) else 1.0
        val w = max(1, (info.size.width * factor).roundToInt())
        val h = max(1, (info.size.height * factor).roundToInt())
        val runtime = Runtime.getRuntime()
        val free = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
        require(w.toLong() * h * bytesPerPixel + 4L * 1024 * 1024 < free) {
            "This photograph exceeds available memory. Select a smaller output size."
        }
        decoder.setTargetSize(w, h)
    }
}

private val geometry =
    setOf(
        "Crop left",
        "Crop right",
        "Crop top",
        "Crop bottom",
        "Straighten",
        "Perspective H",
        "Perspective V",
        "Quarter turn",
    )

internal suspend fun renderEdit(
    source: Bitmap,
    values: Map<String, Float>,
    cube: ColorCube?,
    canReuse: Boolean,
    m43: M43Recipe? = null,
): Bitmap {
    val hasGeometry = values.any { it.key in geometry && it.value != 0f }
    val hasManualGrade = cube != null || values.any { it.key !in geometry && it.value != 0f }
    val effectiveM43 = resolveM43Recipe(m43, false)
    val hasM43 = effectiveM43 != null && effectiveM43.strength > 0f
    val hasGrade = hasManualGrade || hasM43
    val result =
        when {
            hasGeometry -> transformGeometry(source, values)
            canReuse || !hasGrade -> source
            else -> requireNotNull(source.copy(Bitmap.Config.ARGB_8888, true))
        }
    if (!hasGrade) return result
    val context = currentCoroutineContext()
    val width = result.width
    val height = result.height
    if (hasM43) {
        val pixels = IntArray(width * height)
        result.getPixels(pixels, 0, width, 0, 0, width, height)
        M43ColorEngine.processArgbInPlace(pixels, width, height, effectiveM43) {
            context.ensureActive()
            false
        }
        result.setPixels(pixels, 0, width, 0, 0, width, height)
        if (!hasManualGrade) return result
    }
    val grade = ColorGrade(values, cube)
    val out = IntArray(width)
    var prev = IntArray(width)
    var curr = IntArray(width)
    var next = IntArray(width)
    result.getPixels(curr, 0, width, 0, 0, width, 1)
    curr.copyInto(prev)
    val xDistance = FloatArray(width) { x -> ((x + .5f) * 2 / width - 1).pow(2) }
    val local = if ((values["Clarity"] ?: 0f) != 0f) LocalLuminance(result) else null
    for (y in 0 until height) {
        local?.advance(y)
        context.ensureActive()
        val yDistance = ((y + .5f) * 2 / height - 1).pow(2)
        if (y + 1 < height) result.getPixels(next, 0, width, 0, y + 1, width, 1)
        else curr.copyInto(next)
        for (x in 0 until width) {
            out[x] =
                grade.pixel(
                    curr[x],
                    curr[max(0, x - 1)],
                    curr[min(width - 1, x + 1)],
                    prev[x],
                    next[x],
                    (xDistance[x] + yDistance) * .5f,
                    local?.at(x) ?: 0f,
                )
        }
        result.setPixels(out, 0, width, 0, y, width, 1)
        val old = prev
        prev = curr
        curr = next
        next = old
    }
    return result
}

private fun transformGeometry(source: Bitmap, v: Map<String, Float>): Bitmap {
    val w = source.width.toFloat()
    val h = source.height.toFloat()
    fun value(k: String) = v[k] ?: 0f
    val l = value("Crop left") * w * .46f
    val r = w - value("Crop right") * w * .46f
    val t = value("Crop top") * h * .46f
    val b = h - value("Crop bottom") * h * .46f
    val px = value("Perspective H") * (r - l) * .28f
    val py = value("Perspective V") * (b - t) * .28f
    val quad =
        floatArrayOf(
            l + max(0f, px),
            t + max(0f, py),
            r - max(0f, px),
            t + max(0f, -py),
            r - max(0f, -px),
            b - max(0f, -py),
            l + max(0f, -px),
            b - max(0f, py),
        )
    val dw = r - l
    val dh = b - t
    val matrix = Matrix()
    check(matrix.setPolyToPoly(quad, 0, floatArrayOf(0f, 0f, dw, 0f, dw, dh, 0f, dh), 0, 4))
    val deg = value("Straighten") * 15f
    val rotation = (value("Quarter turn").roundToInt() % 4) * 90
    val rad = Math.toRadians(abs(deg.toDouble()))
    val scale = (cos(rad) + sin(rad) * max(dw / dh, dh / dw)).toFloat()
    matrix.postScale(scale, scale, dw / 2, dh / 2)
    matrix.postRotate(deg + rotation, dw / 2, dh / 2)
    val ow = if (rotation % 180 == 0) dw else dh
    val oh = if (rotation % 180 == 0) dh else dw
    matrix.postTranslate((ow - dw) / 2, (oh - dh) / 2)
    val out =
        Bitmap.createBitmap(
            max(1, ow.roundToInt()),
            max(1, oh.roundToInt()),
            Bitmap.Config.ARGB_8888,
        )
    Canvas(out).drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
    return out
}

internal suspend fun saveEdit(
    context: Context,
    sourceUri: Uri,
    name: String,
    values: Map<String, Float>,
    cube: ColorCube?,
    m43: M43Recipe?,
    edge: Int,
    format: EditFormat,
    quality: Int,
): Uri {
    val transformed = values.any { (key, value) -> key in geometry && value != 0f }
    val resolver = context.contentResolver
    val sourceExif = runCatching { resolver.openInputStream(sourceUri)?.use { ExifInterface(it) } }.getOrNull()
    val sourceM43 = sequenceOf(
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_SOFTWARE,
    ).mapNotNull { sourceExif?.getAttribute(it) }.firstOrNull(luma.m43.M43Metadata::isM43)
    val effectiveM43 = resolveM43Recipe(m43, sourceM43 != null)
    val source = decodeEdit(context, sourceUri, edge, if (transformed || effectiveM43 != null) 8 else 4)
    try {
        val edited = renderEdit(source, values, cube, true, effectiveM43)
        try {
            currentCoroutineContext().ensureActive()
            val id = UUID.randomUUID().toString().take(8)
            val metadata =
                ContentValues().apply {
                    put(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        name.substringBeforeLast('.').take(100) +
                            "_edit_" +
                            id +
                            "." +
                            format.extension,
                    )
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/AI Gallery/Edits/")
                    put(MediaStore.MediaColumns.MIME_TYPE, format.mime)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            val uri =
                requireNotNull(
                    resolver.insert(
                        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        metadata,
                    )
                )
            try {
                requireNotNull(resolver.openOutputStream(uri)).use {
                    check(edited.compress(format.compression, quality, it)) {
                        "Image encoder failed"
                    }
                }
                val original =
                    runCatching { resolver.openInputStream(sourceUri)?.use { ExifInterface(it) } }
                        .getOrNull()
                if (original != null) {
                    resolver.openFileDescriptor(uri, "rw")?.use { fd ->
                        val exif = ExifInterface(fd.fileDescriptor)
                        for (tag in
                            listOf(
                                "Make",
                                "Model",
                                "LensMake",
                                "LensModel",
                                "DateTimeOriginal",
                                "OffsetTimeOriginal",
                                "SubSecTimeOriginal",
                                "ExposureTime",
                                "FNumber",
                                "PhotographicSensitivity",
                                "FocalLength",
                                "Copyright",
                                "Artist",
                            )) {
                            original.getAttribute(tag)?.let { exif.setAttribute(tag, it) }
                        }
                        if (effectiveM43 != null) {
                            for ((tag, value) in m43ExifFields(effectiveM43)) exif.setAttribute(tag, value)
                        } else {
                            exif.setAttribute("Software", "AI Gallery photo editor")
                            if (sourceM43 != null) {
                                exif.setAttribute("ImageDescription", sourceM43)
                                exif.setAttribute("UserComment", sourceM43)
                            }
                        }
                        exif.setAttribute("Orientation", "1")
                        exif.saveAttributes()
                    }
                }
                currentCoroutineContext().ensureActive()
                check(
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null,
                        null,
                    ) == 1
                )
                return uri
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
        } finally {
            if (edited !== source) edited.recycle()
        }
    } finally {
        source.recycle()
    }
}

/**
 * Sliding box mean. Future rows enter the ring before the renderer overwrites their source pixels.
 */
private class LocalLuminance(private val bitmap: Bitmap) {
    private val width = bitmap.width
    private val radius = (min(width, bitmap.height) / 80).coerceIn(2, 32)
    private val diameter = 2 * radius + 1
    private val rows = Array(diameter) { FloatArray(width) }
    private val sums = FloatArray(width)
    private val pixels = IntArray(width)
    private val input = FloatArray(width)
    private val divisor = 255f * diameter * diameter

    init {
        for (i in 0 until diameter) replace(i, i - radius)
    }

    fun advance(y: Int) {
        if (y > 0) replace((y - 1) % diameter, y + radius)
    }

    fun at(x: Int) = sums[x] / divisor

    private fun replace(slot: Int, y: Int) {
        bitmap.getPixels(pixels, 0, width, 0, y.coerceIn(0, bitmap.height - 1), width, 1)
        for (x in pixels.indices) {
            val p = pixels[x]
            input[x] =
                ((p ushr 16) and 255) * .2126f +
                    ((p ushr 8) and 255) * .7152f +
                    (p and 255) * .0722f
        }
        var horizontal = 0f
        for (i in -radius..radius) horizontal += input[i.coerceIn(0, width - 1)]
        val row = rows[slot]
        for (x in input.indices) {
            sums[x] += horizontal - row[x]
            row[x] = horizontal
            horizontal += input[min(width - 1, x + radius + 1)] - input[max(0, x - radius)]
        }
    }
}
