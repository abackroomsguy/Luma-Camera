package dev.a55.lens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.exifinterface.media.ExifInterface
import luma.m43.M43Adjustments
import luma.m43.M43ColorEngine
import luma.m43.M43InputSpace
import luma.m43.M43Metadata
import luma.m43.M43Recipe
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Full-resolution development for the Luma M43 profile family.
 *
 * The source is the camera's display-referred JPEG/YUV-derived image, never a
 * RAW mosaic. A55 Camera2 does not expose RAW_SENSOR; the Panasonic sensor
 * matrix is therefore not applied to Samsung data. The original capture is
 * preserved and the M43 render is written as a separate derivative with a
 * machine-readable marker so gallery edits cannot silently apply it twice.
 */
internal class M43Development(private val context: Context, outputDirectory: File? = null) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val store = StillStore(context, outputDirectory)
    private val reserved = AtomicBoolean(false)
    private val cancellation = AtomicBoolean(false)
    private var closed = false
    val busy get() = reserved.get()

    private fun checkCancelled() {
        if (cancellation.get()) throw CancellationException()
    }

    fun start(
        bundle: CaptureBundle,
        recipe: M43Recipe,
        force: Boolean = false,
        sourceUri: Uri = bundle.photo,
        finished: (Uri?, String) -> Unit,
    ): Boolean {
        if (closed || !reserved.compareAndSet(false, true)) return false
        cancellation.set(false)
        worker.execute {
            val result = runCatching { develop(bundle, recipe, force, sourceUri) }
            main.post {
                reserved.set(false)
                if (closed) return@post
                result.fold(
                    { (uri, details) -> finished(uri, details) },
                    {
                        finished(
                            null,
                            if (cancellation.get()) "M43 development cancelled · original retained"
                            else "Original retained · ${it.message ?: it.javaClass.simpleName}",
                        )
                    },
                )
            }
        }
        return true
    }

    private fun develop(
        bundle: CaptureBundle,
        requested: M43Recipe,
        force: Boolean,
        sourceUri: Uri,
    ): Pair<Uri, String> {
        val started = SystemClock.elapsedRealtime()
        checkCancelled()
        val sourceExif = context.contentResolver.openInputStream(sourceUri)?.use { ExifInterface(it) }
            ?: error("Cannot read capture metadata")
        if (!force) {
            val marker = sequenceOf(
                ExifInterface.TAG_IMAGE_DESCRIPTION,
                ExifInterface.TAG_USER_COMMENT,
                ExifInterface.TAG_SOFTWARE,
            ).mapNotNull { sourceExif.getAttribute(it) }.firstOrNull(M43Metadata::isM43)
            check(marker == null) {
                "Source already carries M43 metadata; re-apply is disabled to avoid double development"
            }
        }
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val source = context.contentResolver.openInputStream(sourceUri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: error("Cannot decode capture")
        try {
            checkCancelled()
            // Bitmap.getPixels returns packed sRGB, including for a wide-gamut Bitmap.
            // Applying its backing color space again would convert these pixels twice.
            val recipe = requested.copy(input = M43InputSpace.SRGB_ISP)
            val width = source.width
            val height = source.height
            check(width > 0 && height > 0) { "Capture has no pixels" }
            val pixels = IntArray(width * height)
            source.getPixels(pixels, 0, width, 0, 0, width, height)
            // The source Bitmap is no longer needed; release it before allocating the render.
            source.recycle()
            checkCancelled()
            M43ColorEngine.processArgbInPlace(pixels, width, height, recipe, cancellation::get)
            checkCancelled()
            val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            try {
                val orientation = sourceExif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
                val report = buildString {
                    append("Luma M43 · ").append(recipe.style.label)
                    append(" · strength ").append((recipe.strength * 100).roundToInt()).append('%')
                    append(" · ").append(recipe.input.label)
                    append(" · profile ").append(recipe.profileVersion)
                    append("\nISP-output adaptation, not Panasonic RAW reproduction")
                    append("\n").append(recipe.provenance)
                    append("\n").append(recipe.adjustments.summary())
                    append("\n").append(bundle.captureDiagnostics)
                }
                val uri = publish(bundle, bitmap, orientation, recipe, report)
                val elapsed = SystemClock.elapsedRealtime() - started
                return uri to "$report\nFull-resolution M43 encode $elapsed ms · ${width}×${height}"
            } finally {
                bitmap.recycle()
            }
        } finally {
            if (!source.isRecycled) source.recycle()
        }
    }

    private fun publish(
        bundle: CaptureBundle,
        bitmap: Bitmap,
        orientation: Int,
        recipe: M43Recipe,
        report: String,
    ): Uri {
        checkCancelled()
        val filename = "Lens-${bundle.captureId}-m43.jpg"
        val sourceExif = context.contentResolver.openInputStream(bundle.photo)?.use { ExifInterface(it) }
        return store.write(filename, "image/jpeg", { pending ->
            checkCancelled()
            context.contentResolver.openFileDescriptor(pending, "rw")!!.use { fd ->
                val exif = ExifInterface(fd.fileDescriptor)
                for (tag in listOf(
                    ExifInterface.TAG_DATETIME,
                    ExifInterface.TAG_DATETIME_ORIGINAL,
                    ExifInterface.TAG_DATETIME_DIGITIZED,
                    ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
                    ExifInterface.TAG_MAKE,
                    ExifInterface.TAG_MODEL,
                    ExifInterface.TAG_FOCAL_LENGTH,
                    ExifInterface.TAG_F_NUMBER,
                    ExifInterface.TAG_EXPOSURE_TIME,
                    ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                    ExifInterface.TAG_WHITE_BALANCE,
                )) {
                    sourceExif?.getAttribute(tag)?.let { exif.setAttribute(tag, it) }
                }
                // Bitmap.createBitmap(IntArray, ...) and this JPEG output are sRGB.
                exif.setAttribute(ExifInterface.TAG_COLOR_SPACE, "1")
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                exif.setAttribute(
                    ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
                    "${(bundle.crop * 10000).roundToInt()}/10000",
                )
                exif.setAttribute(ExifInterface.TAG_IMAGE_UNIQUE_ID, bundle.captureId)
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Luma M43 ${recipe.profileVersion}")
                exif.setAttribute(
                    ExifInterface.TAG_IMAGE_DESCRIPTION,
                    "Camera2 ${bundle.cameraId}; M43 derivative\n${recipe.encode()}\n$report",
                )
                exif.setAttribute(ExifInterface.TAG_USER_COMMENT, recipe.encode())
                exif.saveAttributes()
            }
        }) { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 96, it)) { "JPEG encoding failed" } }
    }

    fun cancel() {
        cancellation.set(true)
    }

    fun close() {
        closed = true
        cancel()
        worker.shutdown()
    }
}

private fun M43Adjustments.summary(): String {
    val active = buildList {
        if (contrast != 0f) add("contrast ${pct(contrast)}")
        if (saturation != 0f) add("saturation ${pct(saturation)}")
        if (sharpness != 0f) add("sharpness ${pct(sharpness)}")
        if (noiseReduction != 0f) add("NR ${pct(noiseReduction)}")
        if (highlights != 0f) add("highlights ${pct(highlights)}")
        if (shadows != 0f) add("shadows ${pct(shadows)}")
        if (temperature != 0f) add("temperature ${pct(temperature)}")
        if (tint != 0f) add("tint ${pct(tint)}")
    }
    return if (active.isEmpty()) "Adjustments: neutral" else "Adjustments: ${active.joinToString(", ")}"
}

private fun pct(value: Float): String = "${(value * 100).roundToInt()}"
