package dev.luma.acquisition

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import android.view.WindowManager
import dev.a55.lens.*
import java.io.File

class AcquisitionProbe:Activity() {
    private val ui=Handler(Looper.getMainLooper())
    private lateinit var engine:CameraEngine
    private var requestedAt=0L
    private fun record(message:String) {
        File(filesDir,"acquisition.log").appendText(message+"\n")
    }
    private var step=0
    private var armed=true
    private var started=0L
    private var firstSavedMs=-1L
    private var busyResponses=0
    private var unavailableResponses=0
    private var interruptedResponses=0
    private val zooms=floatArrayOf(1f,2f,2f,2f,1.99f)
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        File(filesDir,"acquisition.log").writeText("")
        val view=TextureView(this)
        setContentView(view)
        engine=CameraEngine(this,view,{ msg ->
            record("status=$msg")
            if(armed && msg.contains(" · ID ")) {
                if(requestedAt>0) record("Handoff to $msg elapsedMs=${SystemClock.elapsedRealtime()-requestedAt}")
                armed=false
                ui.postDelayed(::take,1500L)
            }
            if(step==3 && msg.startsWith("Acquiring 2/")) engine.cancelComputationalCapture()
        },::captured,File(cacheDir,"owned"))
        engine.capture(onCaptureRejected={ rejected ->
            check(rejected.reason==CaptureRejectionReason.UNAVAILABLE && Looper.myLooper()==Looper.getMainLooper())
            unavailableResponses++
        }) { error("Unavailable camera resolved as a successful capture") }
        engine.setComputationalEnabled(true)
        engine.setZoom(zooms.first())
    }
    private fun take() {
        started=SystemClock.elapsedRealtime()
        record("BEFORE index=$step camera=${engine.activeCameraId()} nativeFps=${engine.nativeCameraFps()} renderFps=${engine.cameraFps()} ${engine.gpuName()}")
        val plan=when(step){
            0 -> ComputationalOptions("SMART",true,false,0f)
            1,3 -> ComputationalOptions("MAXIMUM",true,true,0f)
            2 -> ComputationalOptions("SMART",true,false,.9f)
            else -> null
        }
        firstSavedMs=-1
        engine.capture(plan=plan,metadataSidecar=step<2,onReferenceSaved={
            check(Looper.myLooper()==Looper.getMainLooper())
            firstSavedMs=SystemClock.elapsedRealtime()-started
        },onCaptureRejected={ error("Unexpected shutter rejection $it") })
        if(step==0) engine.capture(onCaptureRejected={ rejected ->
            check(rejected.reason==CaptureRejectionReason.BUSY && Looper.myLooper()==Looper.getMainLooper())
            busyResponses++
        }) { error("Busy shutter completed twice") }
    }
    private fun captured(b:CaptureBundle) {
        try {
            val files=b.originals.map { File(it.path!!) }
            check(files.all { it.isFile })
            check(firstSavedMs>=0)
            val meta=BitmapFactory.Options().apply {inJustDecodeBounds=true}
            BitmapFactory.decodeFile(files.first().path,meta)
            check(meta.outWidth.toLong()*meta.outHeight>=11_000_000L)
            check(b.cameraId==(if(zooms[step]<2f) "2" else "0"))
            if(step<2) {
                val frames=b.computationalFrames
                check(frames.size in 2..5 && frames.size==files.size) { b.captureDiagnostics }
                check(frames.zipWithNext().all { (a,c)->c.timestampNs>a.timestampNs })
                val sidecar=File(files.first().parentFile,"Lens-${b.captureId}.json")
                val savedFrames=org.json.JSONObject(sidecar.readText()).getJSONArray("yuv_frames")
                check(savedFrames.length()==frames.size && savedFrames.getJSONObject(0).getLong("sensor_timestamp_ns")==frames[0].timestampNs)
                sidecar.delete()
                for(f in frames) check(f.y.size==f.width*f.height && f.v.size==f.u.size && f.u.size==f.y.size/4 && f.y.any { it.toInt()!=0 })
            } else if(step==3) check(b.captureCancelled && b.computationalFrames.isEmpty())
            else check(files.size==1 && b.computationalFrames.isEmpty())
            record("CASE index=$step zoom=${b.zoom} elapsedMs=${SystemClock.elapsedRealtime()-started} firstSavedMs=$firstSavedMs dataspace=${b.computationalFrames.firstOrNull()?.dataSpace} full=${meta.outWidth}x${meta.outHeight} cancelled=${b.captureCancelled} ${b.captureDiagnostics}")
            files.forEach(File::delete)
            File(b.photo.path!!).delete()
            if(++step==zooms.size) {
                File(filesDir,"summary.txt").writeText(engine.diagnostics())
                engine.capture(onCaptureRejected={ rejected ->
                    check(rejected.reason==CaptureRejectionReason.INTERRUPTED && Looper.myLooper()==Looper.getMainLooper())
                    interruptedResponses++
                    ui.postDelayed({
                        check(unavailableResponses==1 && busyResponses==1 && interruptedResponses==1)
                        record("PASS acquisition, cancellation, fallback, backward routing and one terminal callback for unavailable/busy/interrupted requests")
                        finish()
                    },550)
                }) { error("Interrupted shutter completed twice") }
                engine.stop()
                return
            }
            if(step==4) engine.setComputationalEnabled(false)
            armed=zooms[step]!=zooms[step-1]
            requestedAt=SystemClock.elapsedRealtime()
            engine.setZoom(zooms[step])
            if(!armed) ui.postDelayed(::take,600L)
        } catch(e:Exception) {
            record("FAIL $step $e");finish()
        }
    }
    override fun onResume(){super.onResume();engine.start()}
    override fun onPause(){engine.stop();super.onPause()}
    override fun onDestroy(){ui.removeCallbacksAndMessages(null);engine.release();super.onDestroy()}
}
