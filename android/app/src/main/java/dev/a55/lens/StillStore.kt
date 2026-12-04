package dev.a55.lens

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import java.io.OutputStream
import java.util.Locale
import kotlin.math.roundToInt

data class CaptureBundle(val originals: List<Uri>, val photo: Uri, val crop: Float, val zoom: Float, val cameraId: String)

internal class StillStore(private val context: Context) {
    private val media get() = context.contentResolver

    fun write(name: String, mime: String, after: (Uri)->Unit = {}, body: (OutputStream)->Unit): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/A55 Lens")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(media.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            requireNotNull(media.openOutputStream(uri)).use(body)
            after(uri)
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            check(media.update(uri, values, null, null) == 1)
            return uri
        } catch (e: Throwable) {
            media.delete(uri, null, null)
            throw e
        }
    }

    fun crop(original: Uri, name: String, factor: Float, zoom: Float, lens: Lens): Uri {
        val source = requireNotNull(media.openInputStream(original)).use { ExifInterface(it) }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        requireNotNull(media.openInputStream(original)).use { BitmapFactory.decodeStream(it, null, bounds) }
        val w = bounds.outWidth
        val h = bounds.outHeight
        val cw = (w / factor).roundToInt().coerceIn(1, w)
        val ch = (h / factor).roundToInt().coerceIn(1, h)
        val left = (w - cw) / 2
        val top = (h - ch) / 2
        val region = requireNotNull(media.openInputStream(original)).use {
            val decoder = requireNotNull(BitmapRegionDecoder.newInstance(it))
            try { requireNotNull(decoder.decodeRegion(Rect(left, top, left+cw, top+ch), null)) }
            finally { decoder.recycle() }
        }
        val out = Bitmap.createScaledBitmap(region, w, h, true)
        if (out !== region) region.recycle()
        try {
            return write(name, "image/jpeg", { uri ->
                requireNotNull(media.openFileDescriptor(uri, "rw")).use { fd ->
                    val exif = ExifInterface(fd.fileDescriptor)
                    val tags = listOf("Orientation","DateTime","DateTimeOriginal","DateTimeDigitized","SubSecTimeOriginal",
                        "Make","Model","FocalLength","FNumber","ExposureTime",ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,"WhiteBalance")
                    for (tag in tags) source.getAttribute(tag)?.let { exif.setAttribute(tag, it) }
                    exif.setAttribute(ExifInterface.TAG_DIGITAL_ZOOM_RATIO, "${(factor*10000).roundToInt()}/10000")
                    exif.setAttribute("ImageDescription", String.format(Locale.US,
                        "Camera2 ID %s; physical %.2f mm; digital crop %.4fx; simulated %.2fx; no AI", lens.id, lens.focal, factor, zoom))
                    exif.saveAttributes()
                }
            }) { check(out.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        } finally { out.recycle() }
    }
}
