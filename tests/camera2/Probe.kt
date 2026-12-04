package dev.a55.probe
import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.TextureView
import android.widget.FrameLayout
import dev.a55.lens.*
class Probe:Activity() {
    lateinit var engine: CameraEngine
    lateinit var texture:TextureView
    val h=Handler(Looper.getMainLooper())
    var i=0
    var started=false
    var zs=floatArrayOf(.6f,1f,4.99f,5f,10f,100f,4.99f,.6f)
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        window.addFlags(128)
        setTurnScreenOn(true)
        texture=TextureView(this)
        val frame=FrameLayout(this)
        frame.addView(texture,FrameLayout.LayoutParams(600,800))
        setContentView(frame)
        engine=CameraEngine(this,texture,{ msg ->
            Log.i("A55Probe","status=$msg")
            if (!started && " · ID " in msg) { started=true; h.postDelayed({ step() },1200) }
        },{bundle ->
            Log.i("A55Probe","result zoom=${bundle.zoom} id=${bundle.cameraId} crop=${bundle.crop} originals=${bundle.originals.size} output=${bundle.photo}")
            i++
            if (i<zs.size) { engine.setZoom(zs[i]); h.postDelayed({step()},2200) }
            else {
                engine.stop()
                h.postDelayed({ engine.start(); h.postDelayed({ Log.i("A55Probe","RESUME fps=${engine.cameraFps()}");finish() },2500) },800)
            }
        })
    }
    fun step(){
        val nav=engine.navigationFrame()
        val snap=engine.previewFrame(240)
        Log.i("A55Probe","preview zoom=${zs[i]} fps=${engine.cameraFps()} nav=${nav?.width} equivalent=${engine.fieldEquivalentMm()} snapshot=${snap?.width}x${snap?.height} lum=${snap?.getPixel(100,100)}")
        engine.focus(.47f,.51f);engine.setExposure(0)
        h.postDelayed({ engine.capture(if (i==2) 3 else 1) },150)
    }
    override fun onResume(){super.onResume();engine.start()}
    override fun onPause(){engine.stop();super.onPause()}
    override fun onDestroy(){engine.release();super.onDestroy()}
}
