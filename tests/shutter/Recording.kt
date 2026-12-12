package dev.luma.shutterprobe

import android.app.Activity
import android.media.MediaExtractor
import android.os.*
import android.view.TextureView
import dev.a55.lens.*
import java.io.File

class Recording:Activity() {
    private lateinit var engine:CameraEngine
    private val ui=Handler(Looper.getMainLooper())
    private val result by lazy { File(filesDir,"status") }
    private var waiting=true
    private val options=VideoOptions(sound=false,horizon=true)
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        result.writeText("START\n")
        val view=TextureView(this)
        setContentView(view)
        engine=CameraEngine(this,view,{ message ->
            result.appendText("$message\n")
            if(waiting && " · ID " in message) {
                waiting=false
                ui.postDelayed({ record() },1500)
            }
        },{})
        engine.setAutomatedTest(true)
        engine.setZoom(1f)
        engine.setVideoOptions(options)
        engine.start()
    }
    private fun record() {
        val id=engine.activeCameraId()
        engine.beginVideo(options,true,{ ok ->
            if(!ok) { result.appendText("FAIL start\n"); finish() }
            else ui.postDelayed({
                result.appendText(engine.diagnostics().lineSequence().first { it.startsWith("Preview ") }+"\n")
                engine.stopVideo()
            },3000)
        },{ uri ->
            if(uri==null) { result.appendText("FAIL stop\n");finish() }
            else {
                val reader=MediaExtractor()
                try {
                    reader.setDataSource(this,uri,null)
                    reader.selectTrack(0)
                    val pts=mutableListOf<Long>()
                    while(reader.sampleTime>=0) { pts.add(reader.sampleTime);reader.advance() }
                    val intervals=pts.zipWithNext { a,b -> b-a }.sorted()
                    val fps=intervals.size*1e6/(pts.last()-pts.first())
                    result.appendText("id=$id frames=${pts.size} fps=$fps p50us=${intervals[intervals.size/2]} p95us=${intervals[intervals.size*95/100]} maxUs=${intervals.last()}\n")
                    check(fps>23 && pts.size>=65)
                } catch(e:Exception) {
                    result.appendText("FAIL $e\n")
                    finish()
                    return@beginVideo
                } finally {
                    reader.release()
                    contentResolver.delete(uri,null,null)
                }
                if(id=="2") { waiting=true;engine.setZoom(2f) }
                else { result.appendText("DONE\n");finish() }
            }
        })
    }
    override fun onPause(){ui.removeCallbacksAndMessages(null);engine.stop();super.onPause()}
    override fun onDestroy(){engine.release();super.onDestroy()}
}
