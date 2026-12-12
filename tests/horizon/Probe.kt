package dev.luma.horizonprobe

import android.app.Activity
import android.graphics.*
import android.media.MediaRecorder
import android.os.*
import android.util.Size
import android.view.TextureView
import dev.a55.lens.*
import java.io.File
import kotlin.math.*

class Probe : Activity() {
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        val view=TextureView(this)
        setContentView(view)
        val result=File(filesDir,"status")
        result.writeText("RUN")
        view.surfaceTextureListener=object:TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureSizeChanged(t:SurfaceTexture,w:Int,h:Int) {}
            override fun onSurfaceTextureUpdated(t:SurfaceTexture) {}
            override fun onSurfaceTextureDestroyed(t:SurfaceTexture)=true
            override fun onSurfaceTextureAvailable(t:SurfaceTexture,w:Int,h:Int) {
                val thread=HandlerThread("Test GL").apply { start() }
                val handler=Handler(thread.looper)
                handler.post {
                    try {
                        val tracker=Horizon()
                        val renderer=LensRenderer(t,handler,assets,tracker) {}
                        renderer.resize(w,h,90)
                        renderer.videoOptions=VideoOptions(resolution=720,sound=false,horizon=true)
                        val input=renderer.connect(Size(960,1280),0,false)
                        val recorder=MediaRecorder(this@Probe).apply {
                            setVideoSource(MediaRecorder.VideoSource.SURFACE)
                            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                            setVideoSize(1280,720)
                            setVideoFrameRate(30)
                            setVideoEncodingBitRate(8_000_000)
                            setOutputFile(File(cacheDir,"chart.mp4"))
                            prepare()
                        }
                        renderer.attachEncoder(recorder.surface,Size(1280,720))
                        recorder.start()
                        val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {color=Color.BLACK}
                        var index=0
                        fun tick() {
                            try {
                                if (index>90) {
                                    renderer.close()
                                    recorder.stop()
                                    recorder.release()
                                    result.writeText("DONE")
                                    thread.quitSafely()
                                    runOnUiThread { finish() }
                                    return
                                }
                                val degrees=90f+4*index++
                                val a=Math.toRadians(degrees.toDouble()).toFloat()
                                tracker.sample(SystemClock.elapsedRealtimeNanos(),sin(a),cos(a))
                                val canvas=input.lockCanvas(null)
                                canvas.drawColor(Color.WHITE)
                                canvas.translate(480f,640f)
                                canvas.rotate(degrees)
                                canvas.drawRect(-600f,-15f,600f,15f,paint)
                                canvas.drawCircle(0f,-100f,32f,paint)
                                input.unlockCanvasAndPost(canvas)
                                handler.postDelayed({tick()},50)
                            } catch (e:Throwable) { result.writeText("FAIL $e");thread.quitSafely() }
                        }
                        tick()
                    } catch(e:Throwable) { result.writeText("FAIL $e");thread.quitSafely() }
                }
            }
        }
    }
}
