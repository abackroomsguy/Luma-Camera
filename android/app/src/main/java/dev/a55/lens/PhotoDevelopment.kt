package dev.a55.lens

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal enum class PhotoMode(val title:String) {
    INSTANT("Instant"), SMART("Smart"), MAXIMUM("Maximum"), DESKTOP_ULTRA("Desktop Ultra")
}

internal data class PhotoRecipe(val mode:PhotoMode,val profile:String,val strength:Float,
                               val hdr:Boolean,val night:Boolean,val reconstruction:Boolean)

/** A single in-flight development job. A new shutter press can always take an ordinary still. */
internal class PhotoDevelopment(private val context:Context, outputDirectory:File?=null) {
    private val worker=Executors.newSingleThreadExecutor()
    private val main=Handler(Looper.getMainLooper())
    private val store=StillStore(context,outputDirectory)
    private val reserved=AtomicBoolean(false)
    private val cancellation=AtomicBoolean(false)
    private var closed=false
    val busy get()=reserved.get()

    private fun checkCancelled() { if(cancellation.get()) throw CancellationException() }

    fun start(bundle:CaptureBundle,recipe:PhotoRecipe,finished:(Uri?,String)->Unit):Boolean {
        if (closed || (bundle.rawMosaic==null && bundle.computationalFrames.isEmpty()) || !reserved.compareAndSet(false,true)) return false
        cancellation.set(false)
        worker.execute {
            val result=runCatching { bundle.rawMosaic?.let { developRaw(bundle,it,recipe) } ?: developYuv(bundle,recipe) }
            main.post {
                reserved.set(false)
                if(!closed) result.fold({ (uri,details)->finished(uri,details) },{
                    finished(null,if(cancellation.get()) "Development cancelled · original retained"
                        else "Original retained · ${it.message ?: it.javaClass.simpleName}")
                })
            }
        }
        return true
    }

    private fun developRaw(bundle:CaptureBundle,mosaic:RawMosaic,recipe:PhotoRecipe):Pair<Uri,String> {
        val started=SystemClock.elapsedRealtime()
        val frame=CameraRawDevelopment.develop(mosaic,bundle.crop,recipe.profile,recipe.strength,cancellation::get)
        checkCancelled()
        val bitmap=Bitmap.createBitmap(frame.argb,frame.width,frame.height,Bitmap.Config.ARGB_8888)
        return try {
            val report="Calibrated RAW development\n${bundle.captureDiagnostics}\n${frame.diagnostics}"
            val uri=publish(bundle,bitmap,bundle.orientationDegrees,"RAW_SENSOR",report)
            uri to "$report\nDevelopment and encoding ${SystemClock.elapsedRealtime()-started} ms"
        } finally { bitmap.recycle() }
    }

    private fun developYuv(bundle:CaptureBundle,recipe:PhotoRecipe):Pair<Uri,String> {
        val started=SystemClock.elapsedRealtime()
        val developed=BurstFusion.develop(bundle.computationalFrames,recipe.profile,recipe.strength,
            bundle.crop,recipe.reconstruction,cancellation::get)
        checkCancelled()
        val sensor=Bitmap.createBitmap(developed.argb,developed.width,developed.height,Bitmap.Config.ARGB_8888)
        try {
            val full=if(recipe.mode==PhotoMode.MAXIMUM && !recipe.reconstruction && bundle.crop<8f)
                transferToJpeg(bundle,sensor) else null
            try {
                checkCancelled()
                val bitmap=full?.bitmap ?: sensor
                val spatial=if(full!=null) "Native JPEG detail with registered burst color · match ${"%.3f".format(java.util.Locale.US,full.confidence)}"
                    else "YUV sample grid"
                val report="${recipe.mode.title} · ${recipe.profile} · ${(recipe.strength*100).roundToInt()}%\n${bundle.captureDiagnostics}\n${developed.diagnostics}\n$spatial"
                val result=publish(bundle,bitmap,if(full!=null) 0 else bundle.orientationDegrees,"YUV",report)
                return result to "$report\nDevelopment and encoding ${SystemClock.elapsedRealtime()-started} ms · ${bitmap.width}×${bitmap.height}"
            } finally { full?.bitmap?.recycle() }
        } finally { sensor.recycle() }
    }

    private fun transferToJpeg(bundle:CaptureBundle,sensor:Bitmap):FullSizeResult? {
        val ungraded=BurstFusion.develop(listOf(bundle.computationalFrames.first()),"Neutral",0f,
            bundle.crop,false,cancellation::get)
        val reference=Bitmap.createBitmap(ungraded.argb,ungraded.width,ungraded.height,Bitmap.Config.ARGB_8888)
        return try {
            FullSizeDevelopment.compose(context,bundle.photo,reference,sensor,1f,
                bundle.orientationDegrees,cancellation::get)
        } catch(_:java.io.IOException) { null } finally { reference.recycle() }
    }

    private fun publish(bundle:CaptureBundle,bitmap:Bitmap,orientation:Int,source:String,report:String):Uri {
        checkCancelled()
        val filename="Lens-${bundle.captureId}-developed.jpg"
        val sourceExif=context.contentResolver.openInputStream(bundle.originals.first())?.use { ExifInterface(it) }
        return store.write(filename,"image/jpeg",{ pending ->
            checkCancelled()
            context.contentResolver.openFileDescriptor(pending,"rw")!!.use { fd ->
                val x=ExifInterface(fd.fileDescriptor)
                for(tag in listOf("DateTime","DateTimeOriginal","DateTimeDigitized","SubSecTimeOriginal",
                    "Make","Model","FocalLength","FNumber","ExposureTime","PhotographicSensitivity","WhiteBalance")) {
                    sourceExif?.getAttribute(tag)?.let { x.setAttribute(tag,it) }
                }
                x.setAttribute("Orientation",(when(orientation){90->6;180->3;270->8;else->1}).toString())
                x.setAttribute("DigitalZoomRatio","${(bundle.crop*10000).roundToInt()}/10000")
                x.setAttribute("ImageUniqueID",bundle.captureId)
                x.setAttribute("Software","Luma computational photography")
                x.setAttribute("ImageDescription","Camera2 ${bundle.cameraId}; $source derivative; $report")
                x.saveAttributes()
            }
        }) { check(bitmap.compress(Bitmap.CompressFormat.JPEG,96,it)) { "JPEG encoding failed" } }
    }

    fun cancel(){ cancellation.set(true) }
    fun close(){ closed=true;cancel();worker.shutdown() }
}
