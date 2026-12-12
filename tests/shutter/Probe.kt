package dev.luma.shutterprobe

import android.app.Activity
import android.hardware.camera2.*
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureRequest as R
import android.os.*
import android.util.Range
import android.view.*
import android.graphics.SurfaceTexture
import java.io.File

@Suppress("DEPRECATION")
class Probe:Activity() {
    val h=Handler(Looper.getMainLooper())
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private val log by lazy { File(filesDir,"status") }
    private var opened:CameraDevice?=null
    private lateinit var surface:Surface
    private fun fail(reason:String) {
        log.appendText("FAIL $reason\n")
        opened?.close()
        finish()
    }
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        log.writeText("START\n")
        val view=TextureView(this)
        setContentView(view)
        view.surfaceTextureListener=object:TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureSizeChanged(t:SurfaceTexture,w:Int,h:Int) {}
            override fun onSurfaceTextureUpdated(t:SurfaceTexture) {}
            override fun onSurfaceTextureDestroyed(t:SurfaceTexture)=true
            override fun onSurfaceTextureAvailable(t:SurfaceTexture,w:Int,h:Int) {
                t.setDefaultBufferSize(1280,720)
                surface=Surface(t)
                test("2")
            }
        }
    }
    override fun onPause() { opened?.close(); super.onPause() }

    @android.annotation.SuppressLint("MissingPermission")
    private fun test(id:String) {
        val c=manager.getCameraCharacteristics(id)
        val keys=c.availableCaptureRequestKeys
        val modes=c.get(C.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
        val manual=R.CONTROL_AE_MODE_OFF in modes && R.SENSOR_EXPOSURE_TIME in keys && R.SENSOR_SENSITIVITY in keys
        val scenes=c.get(C.CONTROL_AVAILABLE_SCENE_MODES) ?: intArrayOf()
        log.appendText("id=$id AE=${modes.toList()} exposure=${R.SENSOR_EXPOSURE_TIME in keys} iso=${R.SENSOR_SENSITIVITY in keys} manualKeys=$manual scenes=${scenes.toList()} fps=${c.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList()} clock=${c.get(C.SENSOR_INFO_TIMESTAMP_SOURCE)}\n")
        manager.openCamera(id,object:CameraDevice.StateCallback(){
            override fun onError(d:CameraDevice,error:Int) { d.close();fail("camera $error") }
            override fun onDisconnected(d:CameraDevice) { d.close();fail("disconnected") }
            override fun onOpened(d:CameraDevice) {
                opened=d
                val callback=object:CameraCaptureSession.StateCallback() {
                    override fun onConfigureFailed(s:CameraCaptureSession) = fail("session")
                    override fun onConfigured(s:CameraCaptureSession) {
                        val cases=mutableListOf("normal","record")
                        if(R.CONTROL_AE_MODE_OFF in modes) cases.addAll(listOf("manual125","manual250","manual500","auto"))
                        if(R.CONTROL_SCENE_MODE_SPORTS in scenes) cases.add("sports")
                        fun step() {
                            if(cases.isEmpty()) {
                                s.close();d.close();opened=null
                                if(id=="2") h.postDelayed({test("0")},500)

                                else { log.appendText("DONE\n"); finish() }
                                return
                            }
                            val kind=cases.removeAt(0)
                            val b=d.createCaptureRequest(if(kind=="normal") CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_RECORD)
                            b.addTarget(surface)
                            b.set(R.CONTROL_AE_TARGET_FPS_RANGE,Range(30,30))
                            when(kind) {
                                "manual125","manual250","manual500" -> {
                                    b.set(R.CONTROL_AE_MODE,R.CONTROL_AE_MODE_OFF)
                                    b.set(R.SENSOR_EXPOSURE_TIME,1_000_000_000L/kind.removePrefix("manual").toLong())
                                    b.set(R.SENSOR_FRAME_DURATION,33_333_333L)
                                    b.set(R.SENSOR_SENSITIVITY,800)
                                }
                                "sports" -> {
                                    b.set(R.CONTROL_MODE,R.CONTROL_MODE_USE_SCENE_MODE)
                                    b.set(R.CONTROL_SCENE_MODE,R.CONTROL_SCENE_MODE_SPORTS)
                                }
                            }
                            var n=0
                            var start=0L
                            val meter=object:CameraCaptureSession.CaptureCallback(){
                                override fun onCaptureCompleted(session:CameraCaptureSession,r:R,res:TotalCaptureResult) {
                                    val now=res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                                    if(++n==10) start=now
                                    if(n==34) {
                                        log.appendText("$id $kind ns=${res.get(CaptureResult.SENSOR_EXPOSURE_TIME)} iso=${res.get(CaptureResult.SENSOR_SENSITIVITY)} fps=${(n-10)*1e9/(now-start)}\n")
                                        step()
                                    }
                                }
                            }
                            try { s.setRepeatingRequest(b.build(),meter,h) }
                            catch(e:Exception) { log.appendText("FAIL $kind rejected $e\n");finish() }
                        }
                        step()
                    }
                }
                d.createCaptureSession(listOf(surface),callback,h)
            }
        },h)
    }
}
