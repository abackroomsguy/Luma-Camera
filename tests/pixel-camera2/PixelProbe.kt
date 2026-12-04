package dev.luma.pixelsmoke

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import dev.a55.lens.CameraEngine
import dev.a55.lens.CaptureBundle
import java.io.File
import kotlin.math.abs

private const val TAG = "LumaPixelProbe"

class PixelProbe : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var engine: CameraEngine
    private var next = 0
    private var attempted = false
    private var expected: Float? = null
    private var requestedAt = 0L
    private val steps = listOf(.6f,1f,1.99f,2f,5.99f,6f,10f,100f,5.99f,1.99f,.6f)
    private var rawRequested = false
    private var rawTest = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this)
        val preview = TextureView(this)
        root.addView(preview,FrameLayout.LayoutParams(-1,-1))
        setContentView(root)
        val samples = File(filesDir,"captures-${System.currentTimeMillis()}")
        engine = CameraEngine(this,preview,::status,::captured,samples)
        rawTest=intent.getBooleanExtra("raw",false)
        engine.setZoom(steps.first())
    }

    private fun status(message: String) {
        Log.i(TAG,message)
        if (!message.contains(" · ID ") || attempted || expected != null) return
        expected=steps[next]
        requestedAt=SystemClock.uptimeMillis()
        ui.postDelayed(::take,450)
    }

    private fun take() {
        val zoom=expected ?: return
        val id=when {
            zoom<2f -> "3"
            zoom<6f -> "2"
            else -> "4"
        }
        check(engine.activeCameraId()==id) { "Expected physical $id at $zoom, received ${engine.activeCameraId()}" }
        Log.i(TAG,"DISPLAY zoom=$zoom id=$id framing=${engine.fieldEquivalentMm(zoom)} crop=${engine.digitalCrop()} preview=${engine.cameraFps()}")
        attempted=true
        rawRequested=rawTest && zoom==2f && engine.hasRaw()
        engine.capture(count=if (zoom==6f) 3 else 1,raw=rawRequested)
    }

    private fun captured(bundle: CaptureBundle) {
        val zoom=expected ?: error("Unexpected capture")
        check(abs(bundle.zoom-zoom)<.001f)
        check(bundle.originals.all { File(it.path!!).isFile })
        check(File(bundle.photo.path!!).isFile)
        Log.i(TAG,"CAPTURE zoom=${bundle.zoom} id=${bundle.cameraId} originals=${bundle.originals.size} raw=$rawRequested elapsedMs=${SystemClock.uptimeMillis()-requestedAt} bytes=${File(bundle.photo.path!!).length()}")
        next++
        attempted=false
        if(next>=steps.size){
            Log.i(TAG,"PASS Pixel route and stills")
            finish()
            return
        }
        expected=steps[next]
        requestedAt=SystemClock.uptimeMillis()
        engine.setZoom(steps[next])
        ui.postDelayed(::take,1000)
    }

    override fun onResume() { super.onResume(); engine.start() }
    override fun onPause() { engine.stop(); super.onPause() }
    override fun onDestroy() { ui.removeCallbacksAndMessages(null); engine.release(); super.onDestroy() }
}
