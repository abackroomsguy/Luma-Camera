package dev.a55.probe
import android.app.Activity
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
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
    private val benchmark get() = intent.getBooleanExtra("benchmark",false)
    private val thermal by lazy { getSystemService(android.os.PowerManager::class.java) }
    private val battery by lazy { getSystemService(android.os.BatteryManager::class.java) }

    private fun benchmark() {
        val report=java.io.File(filesDir,"preview-benchmark.txt")
        report.writeText("")
        fun record(line:String) {
            report.appendText(line+"\n")
            Log.i("A55Probe",line)
        }
        val variants = listOf(
            PreviewSettings(PreviewMode.OFF),
            PreviewSettings(PreviewMode.LOW),
            PreviewSettings(PreviewMode.MEDIUM,benchmarkModel=PreviewModel.FSRCNN,benchmarkSide=128),
            PreviewSettings(PreviewMode.MEDIUM,benchmarkModel=PreviewModel.ESPCN,benchmarkSide=128),
            PreviewSettings(PreviewMode.MEDIUM),
            PreviewSettings(PreviewMode.HIGH)
        )
        var elapsed = 0L
        variants.forEachIndexed { index, setup ->
            h.postDelayed({ engine.setPreviewEnhancement(setup); engine.updateThermalStatus(thermal.currentThermalStatus) },elapsed)
            for (sample in 1..5) h.postDelayed({
                val ai = engine.previewStats()
                record("BENCH case=$index sample=$sample native=${engine.nativeCameraFps()} " +
                    "render=${engine.cameraFps()} thermal=${thermal.currentThermalStatus} drops=${engine.droppedPreviewFrames()} " +
                    "batteryUa=${battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)} $ai")
            },elapsed + 3500L + sample*1000L)
            elapsed += 9000L
        }
        h.postDelayed({
            record("BENCH_DONE")
            finish()
        },elapsed)
    }
    var zs=floatArrayOf(.6f,1f,1.99f,2f,10f,100f,1.99f,.6f)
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
            if (!started && " · ID " in msg) { started=true; h.postDelayed({ if (benchmark) benchmark() else step() },1200) }
        },{bundle ->
            Log.i("A55Probe","result zoom=${bundle.zoom} id=${bundle.cameraId} crop=${bundle.crop} originals=${bundle.originals.size} output=${bundle.photo}")
            validateStills(bundle)
            i++
            if (i<zs.size) { engine.setZoom(zs[i]); h.postDelayed({step()},2200) }
            else {
                engine.stop()
                h.postDelayed({ engine.start(); h.postDelayed({ Log.i("A55Probe","RESUME fps=${engine.cameraFps()}");recordTestClip() },2500) },800)
            }
        })
        if (!benchmark) engine.setZoom(zs.first())
        if (benchmark) {
            java.io.File(filesDir,"preview-benchmark.txt").delete()
            engine.setZoom(12f)
            if (intent.getBooleanExtra("fixed",false)) engine.useFixedBenchmarkFps()
        }
    }
    private fun validateStills(bundle:CaptureBundle) {
        val uris=(bundle.originals + bundle.photo).distinct()
        val sidecarName="Lens-${bundle.captureId}.json"
        try {
            for (uri in uris) {
                val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
                requireNotNull(contentResolver.openInputStream(uri)).use { BitmapFactory.decodeStream(it,null,bounds) }
                check(bounds.outWidth>=3000 && bounds.outHeight>=3000)
                val exif=requireNotNull(contentResolver.openInputStream(uri)).use { ExifInterface(it) }
                val focal=exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH,0.0)
                check(focal>0)
                if (uri==bundle.photo || uri==bundle.originals.first())
                    Log.i("A55Probe","JPEG zoom=${bundle.zoom} original=${uri in bundle.originals} size=${bounds.outWidth}x${bounds.outHeight} focal=$focal")
            }
        } finally {
            // Operate only on URIs supplied by this probe's just-completed shutter event.
            uris.forEach { contentResolver.delete(it,null,null) }
            if (i==2 || i==3) {
                contentResolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "relative_path=? AND _display_name=? AND owner_package_name=?",
                    arrayOf("Download/A55 Lens/",sidecarName,packageName))
            }
        }
    }

    private fun recordTestClip() {
        val options=VideoOptions(resolution=720,fps=30,sound=false)
        engine.setVideoOptions(options)
        engine.beginVideo(options,portrait=false,started={ ok ->
            check(ok) { "Recorder failed" }
            h.postDelayed({ engine.pauseVideo { paused ->
                check(paused)
                h.postDelayed({ engine.pauseVideo { stillPaused ->
                    check(!stillPaused)
                    h.postDelayed({ engine.stopVideo() },1500)
                } },350)
            } },1500)
        },saved={ uri ->
            requireNotNull(uri)
            val reader=MediaExtractor()
            try {
                reader.setDataSource(this,uri,null)
                check(reader.trackCount==1)
                val track=reader.getTrackFormat(0)
                check(track.getString(MediaFormat.KEY_MIME)=="video/avc")
                val w=track.getInteger(MediaFormat.KEY_WIDTH)
                val height=track.getInteger(MediaFormat.KEY_HEIGHT)
                val duration=track.getLong(MediaFormat.KEY_DURATION)/1000
                check(w==1280 && height==720 && duration>=1600)
                reader.selectTrack(0)
                var samples=0
                while(reader.sampleTime>=0) { samples++;reader.advance() }
                check(samples>=15)
                Log.i("A55Probe","VIDEO_PASS size=${w}x$height durationMs=$duration encodedFrames=$samples codec=video/avc")
            } finally {
                reader.release()
                contentResolver.delete(uri,null,null)
                finish()
            }
        })
    }

    fun step(){
        val nav=engine.navigationFrame()
        val snap=engine.previewFrame(240)
        Log.i("A55Probe","preview zoom=${zs[i]} fps=${engine.cameraFps()} nav=${nav?.width} equivalent=${engine.fieldEquivalentMm()} snapshot=${snap?.width}x${snap?.height} lum=${snap?.getPixel(100,100)}")
        engine.focus(.47f,.51f);engine.setExposure(0)
        h.postDelayed({ engine.capture(if (i==2) 3 else 1, metadataSidecar=i==2 || i==3) },150)
    }
    override fun onResume(){super.onResume();engine.start()}
    override fun onPause(){engine.stop();super.onPause()}
    override fun onDestroy(){engine.release();super.onDestroy()}
}
