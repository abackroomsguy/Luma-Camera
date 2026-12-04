package studio.luma.gallery

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking

/** Self-targeted instrumentation exercises synthetic, probe-owned MediaStore photographs. */
class EditorProbe : Instrumentation() {
    private val measurements = mutableListOf<String>()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            runBlocking { exercise(targetContext) }
            result.putString("stream", measurements.joinToString("\n", postfix = "\nAll editor assertions passed"))
            finish(android.app.Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            result.putString("stream", e.stackTraceToString())
            finish(android.app.Activity.RESULT_CANCELED, result)
        }
    }

    private fun record(message: String) {
        measurements += message
        android.util.Log.i("LumaEditorProbe", message)
    }

    private suspend fun exercise(context: Context) {
        record("device=${Build.MODEL} sdk=${Build.VERSION.SDK_INT}")
        val source = Bitmap.createBitmap(1120, 747, Bitmap.Config.ARGB_8888)
        val row =
            IntArray(source.width) { x ->
                0xff000000.toInt() or (x % 256 shl 16) or (x % 128 shl 8) or 80
            }
        for (y in 0 until source.height) source.setPixels(
            row,
            0,
            source.width,
            0,
            y,
            source.width,
            1,
        )
        val neutral = renderEdit(source, emptyMap(), null, false)
        check(neutral === source)
        val levels =
            mapOf("Highlights" to -.2f, "Saturation" to .2f, "Sharpness" to .3f, "Vignette" to .12f)
        repeat(5) { iteration ->
            val start = SystemClock.elapsedRealtimeNanos()
            val photo = renderEdit(source, levels, null, false)
            val milliseconds = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
            check(photo !== source && photo.getPixel(320, 82) != source.getPixel(320, 82))
            check(source.getPixel(320, 82) == row[320])
            record("preview 1120x747 iteration=$iteration ms=$milliseconds")
            photo.recycle()
        }
        val rotated = renderEdit(source, mapOf("Quarter turn" to 1f), null, false)
        check(rotated.width == source.height && rotated.height == source.width)
        val cropped =
            renderEdit(source, mapOf("Crop left" to .5f, "Crop bottom" to .4f), null, false)
        check(cropped.width in 1 until source.width && cropped.height in 1 until source.height)
        check(PhotoStyle.AVIATION.blend(emptyMap(), 0f).isEmpty())
        check(PhotoStyle.AUTHENTIC.blend(levels, 1f) === levels)
        check(PhotoStyle.entries.size == 8)
        val developed = renderEdit(source, PhotoStyle.AVIATION.blend(emptyMap(), .65f), null, false)
        check(developed.getPixel(320, 82) != source.getPixel(320, 82))
        check(source.getPixel(320, 82) == row[320])
        developed.recycle()
        record("PASS neutral identity, original pixels, rotation, cropping, and local style strength")
        exportProbe(context, source)
        cropped.recycle()
        rotated.recycle()
        source.recycle()
    }

    private suspend fun exportProbe(context: Context, pixels: Bitmap) {
        val resolver = context.contentResolver
        val generated = mutableListOf<Uri>()
        try {
            val source =
                checkNotNull(
                    resolver.insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        ContentValues().apply {
                            put("_display_name", "luma-test-source.jpg")
                            put("relative_path", "Pictures/Luma Editor Test/")
                            put("mime_type", "image/jpeg")
                            put("is_pending", 1)
                        },
                    )
                )
            generated.add(source)
            checkNotNull(resolver.openOutputStream(source)).use {
                check(pixels.compress(Bitmap.CompressFormat.JPEG, 96, it))
            }
            resolver.openFileDescriptor(source, "rw")!!.use {
                val exif = ExifInterface(it.fileDescriptor)
                exif.setAttribute(ExifInterface.TAG_MODEL, "Synthetic editor test")
                exif.saveAttributes()
            }
            fun digest() =
                resolver.openInputStream(source)!!.use {
                    MessageDigest.getInstance("SHA-256").digest(it.readBytes()).contentToString()
                }
            val initial = digest()
            for (format in EditFormat.entries) {
                val start = SystemClock.elapsedRealtimeNanos()
                val output =
                    saveEdit(
                        context,
                        source,
                        "test.jpg",
                        mapOf("Quarter turn" to 1f, "Exposure" to .2f),
                        null,
                        0,
                        format,
                        92,
                    )
                generated.add(output)
                val result = decodeEdit(context, output, 0)
                check(result.height == pixels.width && result.width == pixels.height)
                val exif = resolver.openInputStream(output)!!.use { ExifInterface(it) }
                check(exif.getAttribute(ExifInterface.TAG_MODEL) == "Synthetic editor test")
                check(exif.getAttribute(ExifInterface.TAG_ORIENTATION) == "1")
                check(digest() == initial && output != source)
                record("PASS ${format.name} export, dimensions, EXIF, original digest; ms=${(SystemClock.elapsedRealtimeNanos()-start)/1_000_000.0}")
                result.recycle()
            }
        } finally {
            generated.asReversed().forEach { resolver.delete(it, null, null) }
        }
    }
}
