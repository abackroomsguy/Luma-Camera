package dev.a55.lens

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

enum class CaptureRejectionReason { UNAVAILABLE, BUSY, INTERRUPTED, FAILED }
data class CaptureRejection(val reason:CaptureRejectionReason, val message:String)

data class CaptureBundle(val originals: List<Uri>, val photo: Uri, val crop: Float, val zoom: Float, val cameraId: String, val captureId: String = "",
    val computationalFrames:List<ComputationalFrame> = emptyList(), val orientationDegrees:Int=0,
    val captureDiagnostics:String="", val rawOriginal:Uri?=null, val captureCancelled:Boolean=false, val rawMosaic:RawMosaic?=null)

internal class StillStore(private val context: Context, private val captureDirectory: File? = null) {
    private val media get() = context.contentResolver

    fun write(name: String, mime: String, after: (Uri)->Unit = {}, body: (OutputStream)->Unit): Uri {
        captureDirectory?.let { directory ->
            check(directory.isDirectory || directory.mkdirs())
            val file = File(directory,name)
            return try {
                file.outputStream().use(body)
                Uri.fromFile(file).also(after)
            } catch (e: Throwable) {
                file.delete()
                throw e
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/A55 Lens")
            name.substringAfter("Lens-").substringBefore('-').toLongOrNull()?.let {
                put(MediaStore.Images.Media.DATE_TAKEN, it)
            }
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(media.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values))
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

    fun writeSidecar(key: String, dateTaken: Long, lens: Lens, zoom: Float, factor: Float,
                     originals: List<Uri>, displayed: Uri, nativeZoom: Float = 1f,
                     frames:List<ComputationalFrame> = emptyList(), diagnostics:String="") {
        val first = originals.first()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val exif = requireNotNull(media.openInputStream(first)).use { ExifInterface(it) }
        requireNotNull(media.openInputStream(first)).use { BitmapFactory.decodeStream(it,null,bounds) }
        val w = bounds.outWidth
        val h = bounds.outHeight
        val crop = centerCrop(w,h,factor)
        val data = JSONObject()
            .put("capture_id", key).put("capture_unix_ms",dateTaken)
            .put("exif_datetime_original",exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: JSONObject.NULL)
            .put("camera2_id",lens.id).put("focal_length_mm",lens.focal.toDouble())
            .put("display_zoom",zoom.toDouble()).put("digital_crop",factor.toDouble())
            .put("camera2_zoom_ratio",nativeZoom.toDouble())
            .put("jpeg_crop_ltrb",JSONArray(listOf(crop.left,crop.top,crop.right,crop.bottom)))
            .put("jpeg_dimensions",JSONArray(listOf(w,h)))
            .put("sensor_pixel_array",lens.c.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let {
                JSONArray(listOf(it.width,it.height))
            } ?: JSONObject.NULL)
            .put("original_uris",JSONArray(originals.map(Uri::toString))).put("display_uri",displayed.toString())
        if(diagnostics.isNotEmpty()) data.put("acquisition",diagnostics)
        if(frames.isNotEmpty()) data.put("yuv_frames",JSONArray(frames.map { frame ->
            JSONObject().put("format","YUV_420_888").put("width",frame.width).put("height",frame.height)
                .put("dataspace",frame.dataSpace).put("sensor_timestamp_ns",frame.timestampNs)
                .put("exposure_ns",frame.exposureNs).put("iso",frame.iso).put("ae_compensation_steps",frame.compensation)
        }))
        captureDirectory?.let { File(it,"Lens-$key.json").writeText(data.toString(2)); return }
        val pending = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,"Lens-$key.json")
            put(MediaStore.MediaColumns.MIME_TYPE,"application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/A55 Lens")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }
        val uri = requireNotNull(media.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),pending))
        try {
            requireNotNull(media.openOutputStream(uri)).use { it.write(data.toString(2).toByteArray(Charsets.UTF_8)) }
            pending.clear()
            pending.put(MediaStore.MediaColumns.IS_PENDING,0)
            check(media.update(uri,pending,null,null) == 1)
        } catch (e: Exception) {
            media.delete(uri,null,null)
            throw e
        }
    }

    private fun centerCrop(w: Int, h: Int, factor: Float): Rect {
        val cw = (w/factor).roundToInt().coerceIn(1,w)
        val ch = (h/factor).roundToInt().coerceIn(1,h)
        val left = (w-cw)/2
        val top = (h-ch)/2
        return Rect(left,top,left+cw,top+ch)
    }

    fun crop(original: Uri, name: String, factor: Float, zoom: Float, lens: Lens, nativeZoom: Float = 1f): Uri {
        val source = requireNotNull(media.openInputStream(original)).use { ExifInterface(it) }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        requireNotNull(media.openInputStream(original)).use { BitmapFactory.decodeStream(it, null, bounds) }
        val w = bounds.outWidth
        val h = bounds.outHeight
        val crop = centerCrop(w,h,factor)
        val region = requireNotNull(media.openInputStream(original)).use {
            val decoder = requireNotNull(BitmapRegionDecoder.newInstance(it))
            try { requireNotNull(decoder.decodeRegion(crop, null)) }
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
                    if (source.getAttribute(ExifInterface.TAG_FOCAL_LENGTH) == null)
                        exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(lens.focal*1000).roundToInt()}/1000")
                    exif.setAttribute(ExifInterface.TAG_IMAGE_UNIQUE_ID,name.removePrefix("Lens-").split("-",limit=3).take(2).joinToString("-"))
                    exif.setAttribute(ExifInterface.TAG_DIGITAL_ZOOM_RATIO, "${(factor*10000).roundToInt()}/10000")
                    exif.setAttribute("ImageDescription", String.format(Locale.US,
                        "Camera2 ID %s; physical %.2f mm; digital crop %.4fx; equivalent framing %.2fx; JPEG crop [%d,%d,%d,%d] of %dx%d; Camera2 zoom ratio %.4fx; no AI",
                        lens.id, lens.focal, factor, zoom, crop.left, crop.top, crop.right, crop.bottom,w,h,nativeZoom))
                    exif.saveAttributes()
                }
            }) { check(out.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        } finally { out.recycle() }
    }
}
