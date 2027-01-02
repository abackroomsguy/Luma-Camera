package dev.a55.lens

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureRequest as R
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import java.util.concurrent.Executor
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import luma.m43.M43ColorEngine
import luma.m43.M43GpuProfile
import luma.m43.M43Recipe
import kotlin.math.*

class CameraEngine(
    private val context: Context,
    private val preview: TextureView,
    private val onStatus: (String) -> Unit,
    private val onCapture: (CaptureBundle) -> Unit,
    captureDirectory: File? = null
) : TextureView.SurfaceTextureListener {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val worker = HandlerThread("Camera2 control").apply { start() }
    private val camera = Handler(worker.looper)
    private val graphics = HandlerThread("A55 GLES preview").apply { start() }
    private val render = Handler(graphics.looper)
    private val renderedFrames = java.util.concurrent.atomic.AtomicLong()
    private val firstFramePending = java.util.concurrent.atomic.AtomicBoolean()

    // Lifecycle calls serialize GL resource ownership. Per-frame work does not run on the camera handler.
    private fun <T> onRenderer(action: () -> T): T {
        val task = java.util.concurrent.FutureTask(action)
        check(render.post(task)) { "Preview thread closed" }
        return try { task.get() } catch (e: java.util.concurrent.ExecutionException) {
            throw IllegalStateException("Preview setup failed",e.cause)
        }
    }

    private fun updateRenderer(action: (LensRenderer) -> Unit) {
        renderer?.let { current -> render.post { action(current) } }
    }
    private val ui = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()
    private val store = StillStore(context,captureDirectory)
    @Volatile private var inventory: LensInventory? = null
    @Volatile private var desiredZoom = 1f
    @Volatile private var desiredSettled = true
    @Volatile private var lens: Lens? = null
    @Volatile private var routeModuleId: String? = null
    @Volatile private var macroModuleId: String? = null
    /** True while the software close-focus assist is engaged on the main camera. */
    @Volatile private var softwareMacro = false
    @Volatile private var activeModuleId: String? = null
    @Volatile private var activePinnedId: String? = null
    @Volatile private var activeOpenId: String? = null
    @Volatile private var activeHalZoom: Float? = null
    private var boundRoute: LensRoute? = null
    private var macroController: MacroController? = null
    @Volatile private var unavailableModules: Set<String> = emptySet()
    @Volatile private var unavailableOpen: Set<String> = emptySet()
    private var switchRequestedAt = 0L
    @Volatile private var renderer: LensRenderer? = null
    @Volatile private var shutterNs: Long? = null
    @Volatile private var sensitivity: Int? = null
    @Volatile private var released = false
    @Volatile private var captureRotation = OrientationEventListener.ORIENTATION_UNKNOWN
    private val orientationSensor = object : OrientationEventListener(context) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN) return
            val rounded = ((degrees + 45) / 90 * 90) % 360
            // Hysteresis keeps JPEG orientation stable near a diagonal.
            val distance = abs((degrees - captureRotation + 540) % 360 - 180)
            if (captureRotation == ORIENTATION_UNKNOWN || distance >= 50) captureRotation = rounded
        }
    }
    private var running = false
    private var target: SurfaceTexture? = null
    private var width = 1
    private var height = 1
    @Volatile private var display = 0
    private var opening = false
    private var closing = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var jpeg: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var computationalEnabled=false
    private var configuredForComputational=false
    private val yuvCandidateIndex=mutableMapOf<String,Int>()
    @Volatile private var lastAcquisition="No completed capture"
    @Volatile private var characteristicReport="Camera characteristics pending"
    @Volatile private var allowRaw = true
    private var announce = false
    private var generation = 0
    private var ev = 0
    private var torch = false
    private val flashSafety = FlashSafetyInterlock()
    private var iso: Int? = null
    private var time: Long? = null
    private var wb = R.CONTROL_AWB_MODE_AUTO
    private var focusDpt: Float? = null
    private var focusArea: MeteringRectangle? = null
    private var focusEpoch = 0
    private var series: Series? = null
    private var rawImage: Image? = null
    private var rawResult: TotalCaptureResult? = null
    private var activeZoom = 1f
    @Volatile private var zoomChangedLensAt = 0L
    private var lastRequestedRoute: String? = null
    private val reconcileZoom = Runnable { if (!released) reconcile() }
    private var previewSettings = PreviewSettings()
    @Volatile private var m43Profile: M43GpuProfile? = null
    private var thermalStatus = 0
    private var focusLocked = false
    private var cancelFocusTrigger = false
    private var fixedBenchmarkFps = false
    private var nativeFirst = 0L
    private var repeats = 0
    @Volatile private var nativeFps = 0f
    @Volatile private var sourceFrameCount = 0L
    private var sourceWindow = 0L
    @Volatile private var previewDrops = 0L

    private var videoOptions: VideoOptions? = null
    private var clip: VideoCapture? = null
    private var clipPaused = false
    private var clipSaved: ((Uri?) -> Unit)? = null

    internal fun setVideoOptions(value: VideoOptions?) = post {
        val previous = videoOptions
        if (previous == value) return@post
        if (previous?.horizon != value?.horizon ||
            previous?.shutterDenominator != value?.shutterDenominator) resetShutter()
        videoOptions = value
        updateRenderer { it.videoOptions=value; it.resetEnhancement() }
        repeatPreview()
    }

    internal val horizon = Horizon()
    private var priority:HorizonExposure? = null
    private var autoFrames = 0
    private var mismatch = 0
    private var rejected = false
    private var lastMeter = 0L

    private fun resetShutter() {
        priority=null
        autoFrames=0
        mismatch=0
        rejected=false
        horizon.timing(0,0)
    }

    internal fun supportsHorizonShutter():Boolean = selected()?.lens?.let(::supportsShutter) == true

    private fun supportsShutter(l:Lens):Boolean {
        // Some devices expose AE_OFF and the sensor exposure/sensitivity
        // ranges without advertising MANUAL_SENSOR or the corresponding
        // request keys, yet still honor them. Attempt the manual request on
        // any such lens; meterShutter and repeatPreview verify the reported
        // sensor values and fall back to auto exposure on rejection/mismatch.
        return inventory?.isPinned(l)!=true &&
            R.CONTROL_AE_MODE_OFF in (l.c.get(C.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()) &&
            l.c.get(C.SENSOR_INFO_SENSITIVITY_RANGE)!=null &&
            l.c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)!=null
    }

    private fun rejectShutter() {
        rejected=true
        priority=null
        status("Fast shutter unavailable · using auto exposure")
        repeatPreview()
    }

    private fun meterShutter(r:R) {
        val options=videoOptions ?: return
        val l=lens ?: return
        if (!options.horizon || rejected || options.shutterDenominator<=0 || series!=null) return
        val state=priority
        if (state==null) {
            if (r.get(R.CONTROL_AE_MODE)!=R.CONTROL_AE_MODE_ON || ++autoFrames<8) return
            val ns=shutterNs ?: return
            val gain=sensitivity ?: return
            if (!supportsShutter(l)) { rejected=true; return }
            val ir=l.c.get(C.SENSOR_INFO_SENSITIVITY_RANGE) ?: return
            val tr=l.c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return
            priority=HorizonExposure(options.shutterDenominator,ir.lower..ir.upper,tr.lower..tr.upper,ns,gain)
            lastMeter=renderer?.meterSequence ?: 0L
            repeatPreview()
        } else if (r.tag===state) {
            val expected=r.get(R.SENSOR_EXPOSURE_TIME) ?: return
            val measured=shutterNs ?: 0L
            mismatch=if(abs(expected-measured)>max(100_000L,expected/8)) mismatch+1 else 0
            if (mismatch>=8) { rejectShutter(); return }
            val gl=renderer ?: return
            if (focusLocked || lastMeter==gl.meterSequence || expected!=state.ns ||
                r.get(R.SENSOR_SENSITIVITY)!=state.iso) return
            lastMeter=gl.meterSequence
            if(state.adjust(gl.meterLuma,ev*exposureStep())) repeatPreview()
        }
    }

    internal fun beginVideo(options: VideoOptions, portrait: Boolean, started: (Boolean) -> Unit, saved: (Uri?) -> Unit) = post {
        val current = renderer
        val active = selected()
        if (clip != null || current == null || session == null || announce || series != null ||
            active == null || !isActive(active)) {
            status("Wait for the camera before recording")
            ui.post { started(false) }
            return@post
        }
        var entry: VideoCapture? = null
        try {
            entry = VideoCapture.create(context,options,portrait)
            val recording = entry
            onRenderer { current.attachEncoder(recording.recorder.surface,recording.size) }
            recording.recorder.start()
            Log.i("A55Video","Started id=${lens?.id} zoom=$activeZoom size=${recording.size} fps=${options.fps} audio=${options.sound} horizon=${options.horizon}")
            clip = recording
            clipSaved = saved
            clipPaused = false
            ui.post { started(true) }
        } catch (e: Exception) {
            onRenderer { current.detachEncoder() }
            entry?.abort()
            status(e.message ?: "Video recording failed to start")
            ui.post { started(false) }
        }
    }

    internal fun pauseVideo(callback: (Boolean) -> Unit) = post {
        val entry = clip ?: return@post
        val current = renderer ?: return@post
        val paused = !clipPaused
        try {
            if (paused) {
                onRenderer { current.recordingPaused=true }
                entry.recorder.pause()
            } else {
                entry.recorder.resume()
                onRenderer { current.recordingPaused=false }
            }
            clipPaused=paused
            Log.i("A55Video",if (paused) "Paused" else "Resumed")
            ui.post { callback(paused) }
        } catch (e: Exception) {
            status(e.message ?: "Recording control unavailable")
            finishVideo()
        }
    }

    internal fun stopVideo() = post { finishVideo() }

    private fun finishVideo() {
        val entry = clip ?: return
        val notify = clipSaved
        clip = null
        clipPaused = false
        clipSaved = null
        renderer?.let { current -> onRenderer { current.detachEncoder() } }
        writer.execute {
            val result = runCatching { entry.finish() }.onFailure { Log.w("A55Video","Video publish failed",it) }.getOrNull()
            Log.i("A55Video",if (result!=null) "Published MediaStore video" else "Video not published")
            ui.post { notify?.invoke(result) }
        }
    }

    internal fun useFixedBenchmarkFps() = post { fixedBenchmarkFps = true; repeatPreview() }
    internal fun setPreviewEnhancement(settings: PreviewSettings) = post {
        previewSettings = settings
        updateRenderer { it.enhancement = settings }
    }

    /**
     * Applies an M43 recipe to the viewfinder. Compilation happens once on the
     * camera thread; the GL thread only receives the flattened uniform block.
     * A null recipe is an exact pass-through.
     */
    internal fun setM43(recipe: M43Recipe?) = post {
        m43Profile = recipe?.let { runCatching { M43ColorEngine.gpuProfile(it) }.getOrNull() }
        updateRenderer { it.setM43(m43Profile) }
    }

    /** Strength-only update so preview switching never re-uploads a LUT texture. */
    internal fun setM43Strength(value: Float) = post {
        val profile = m43Profile ?: return@post
        m43Profile = profile.copy(strength = value.coerceIn(0f, 1f))
        updateRenderer { it.setM43Strength(value.coerceIn(0f, 1f)) }
    }
    internal fun updateThermalStatus(value: Int) = post {
        thermalStatus = value
        val decision = flashSafety.setThermalStatus(value)
        if (decision == TorchDecision.DENIED_THERMAL && torch) {
            disableTorch("severe thermal status")
            status("Torch off · severe thermal status")
        }
        updateRenderer { it.thermal = value }
    }

    /** Automated test launches must call this before opening the camera. */
    internal fun setAutomatedTest(enabled: Boolean) = post {
        flashSafety.setAutomatedTest(enabled)
        if (enabled && torch) {
            disableTorch("automated test")
            status("Torch off · automated test")
        }
    }

    internal fun torchAllowed(): Boolean =
        running && !released && session != null && series == null && selected()?.let(::isActive) == true &&
            hasFlash() && !flashSafety.automatedTest && flashSafety.thermalStatus < FlashSafetyInterlock.THERMAL_SEVERE

    internal fun flashSafetyDiagnostics(): String = flashSafety.diagnostics()
    internal fun resetPreviewEnhancement() = post { updateRenderer { it.resetEnhancement() } }
    internal fun previewStats(): PreviewStats = renderer?.aiStats ?: PreviewStats()
    internal fun nativeCameraFps() = nativeFps
    internal fun droppedPreviewFrames() = previewDrops
    internal fun activeCameraId() = lens?.id
    internal fun minimumZoom() = inventory?.minimumZoom() ?: 0.1f
    internal fun lensTransitionZooms() = inventory?.transitionZooms() ?: emptyList()
    internal fun lensLabel() = selected()?.selection?.label ?: ""
    internal fun logicalZoom() = inventory?.seamlessSupported == true
    internal fun macroActive() = macroModuleId != null || softwareMacro
    internal fun gpuName() = renderer?.gpu.orEmpty()

    private fun selection(zoom: Float = desiredZoom, settled: Boolean = desiredSettled): LensRoute? =
        selectWithMacro(zoom, settled)

    /**
     * Resolve the current binding including any engaged software close-focus
     * magnification. Optical routing always comes first; only framing scales
     * afterwards, and only while the assist belongs to this main-camera route.
     */
    private fun selectWithMacro(zoom: Float, settled: Boolean): LensRoute? {
        val db = inventory ?: return null
        val base = db.select(zoom, settled, routeModuleId, macroModuleId, unavailableModules, unavailableOpen) ?: return null
        if (!softwareMacro || macroModuleId != null) return base
        if (base.selection.moduleId != db.main?.id) return base
        val gain = softwareMacroMagnification(db.jpegPixelsOf(base.selection.moduleId), base.selection.crop)
        if (gain <= 1f + 1e-4f) return base
        return db.select(zoom, settled, routeModuleId, macroModuleId, unavailableModules, unavailableOpen,
            softwareMagnification = gain) ?: base
    }

    private fun selected(): LensRoute? = selection()

    private fun isActive(route: LensRoute): Boolean =
        lens?.id == route.lens.id &&
            activeModuleId == route.selection.moduleId &&
            activePinnedId == route.selection.pinPhysicalId &&
            activeOpenId == route.selection.openId

    private class Temporal(val options:ComputationalOptions) {
        val metadata=mutableMapOf<Long,Pair<Int,CaptureResult>>()
        val incoming=mutableMapOf<Long,ComputationalFrame>()
        val frames=sortedMapOf<Int,ComputationalFrame>()
        var schedule:List<Float>?=null
        var submitted=0
        var waiting=false
        var cancelled=false
        var fallback=""
        var lastComp:Int?=null
    }

    private class Series(var n:Int,val raw:Boolean,val lens:Lens,val zoom:Float,val crop:Float,val zoomRatio:Float?,val jpegOrientation:Int,val sidecar:Boolean,val onSaved: ((CaptureBundle) -> Unit)?,
                         val temporal:Temporal?,val requestedPlan:Boolean,val onReferenceSaved: ((Uri) -> Unit)?,
                         val developRaw:Boolean,val onRejected: ((CaptureRejection) -> Unit)?) {
        val dateTaken = System.currentTimeMillis()
        val key = "$dateTaken-${UUID.randomUUID().toString().take(6)}"
        var next = 0
        val originals = arrayOfNulls<Uri>(if(temporal!=null) 5 else n)
        var halZslRequested=false
        var rawUri:Uri?=null
        var rawMosaic:RawMosaic?=null
        var rawReason=""
        var rawDone = !raw
        var stillMetadataReady = false
        var physicalVerified = false
        var finishing = false
        val started = SystemClock.elapsedRealtime()
    }

    init { preview.surfaceTextureListener = this }

    private fun status(message: String) {
        Log.i("A55Camera", message)
        ui.post { if (!released) onStatus(message) }
    }
    private fun post(action: ()->Unit) { if (!released) camera.post {
        if (!released) try { action() } catch (e: Exception) {
            // Clearing a Boolean cannot cancel an already submitted repeating
            // request. Retire the camera before doing any slower video cleanup.
            failed("Camera: ${e.message}")
        }
    } }

    fun start() {
        if (orientationSensor.canDetectOrientation()) orientationSensor.enable()
        val st = preview.surfaceTexture
        val w = preview.width; val h = preview.height; val d = displayDegrees()
        post {
            running = true
            if(inventory==null) {
                val discovered=LensInventory(manager)
                val features=context.packageManager.systemAvailableFeatures.mapNotNull { feature ->
                    feature.name?.takeIf { it.contains("vulkan",true) || it.contains("opengles",true) ||
                        it.contains("neural",true) }?.let { "$it (version ${feature.version})" }
                }
                characteristicReport=discovered.report()+"\nPlatform compute declarations: ${features.sorted()}\n" +
                    "CPU instruction ABIs: ${android.os.Build.SUPPORTED_ABIS.contentToString()}\n"
                inventory=discovered
                File(context.filesDir, "camera2-diagnostics.txt").writeText(characteristicReport)
            }
            if (inventory != null) {
                unavailableModules = emptySet()
                unavailableOpen = emptySet()
                macroModuleId = null
                softwareMacro = false
                routeModuleId = null
                boundRoute = null
                macroController = inventory?.createMacroController()?.also { it.reset(SystemClock.uptimeMillis()) }
                lastRequestedRoute = null
            }
            desiredZoom = desiredZoom.coerceIn(minimumZoom(), POLICY_MAX_ZOOM)
            if (st != null) attach(st,w,h,d)
            reconcile()
        }
    }

    fun stop() {
        orientationSensor.disable()
        post { running = false; closeCamera(); finishVideo() }
    }

    fun release() {
        if (released) return
        released = true
        orientationSensor.disable()
        camera.post {
            running = false
            closeCamera()
            try {
                finishVideo()
            } catch (e: Exception) {
                Log.w("A55Camera", "Video cleanup during release failed", e)
            } finally {
                updateRenderer { it.close() }
                renderer = null
                graphics.quitSafely()
                writer.shutdown()
                worker.quitSafely()
            }
        }
    }

    /** Submit an OFF preview; a rejected request retires the camera in repeatPreview(). */
    private fun disableTorch(reason: String) {
        val wasOn = torch || flashSafety.isOn
        torch = false
        flashSafety.forceOff(reason)
        if (wasOn) repeatPreview()
    }

    private fun displayDegrees(): Int = (preview.display?.rotation ?: Surface.ROTATION_0) * 90
    override fun onSurfaceTextureAvailable(st:SurfaceTexture,w:Int,h:Int) {
        val d = displayDegrees()
        post { attach(st,w,h,d); reconcile() }
    }

    private fun attach(st:SurfaceTexture,w:Int,h:Int,d:Int) {
        if (target !== st) {
            finishVideo()
            closeCamera()
            updateRenderer { it.close() }
            renderer = null
            target = st
            val settings = previewSettings
            val thermal = thermalStatus
            lateinit var created: LensRenderer
            created = onRenderer {
                LensRenderer(st, render, context.assets, horizon) {
                    renderedFrames.incrementAndGet()
                    if (firstFramePending.compareAndSet(true,false)) camera.post {
                        if (created === renderer && announce && session!=null) {
                            announce = false
                            val cameraId = activeCameraId() ?: lens?.id
                            if (cameraId != null) {
                                if (switchRequestedAt>0L) Log.i("A55Camera","First rendered frame pin=$cameraId elapsedMs=${SystemClock.uptimeMillis()-switchRequestedAt}")
                                switchRequestedAt=0L
                                status("${lensLabel()} · ID $cameraId")
                            }
                        }
                    }
                }.also {
                    it.enhancement = settings
                    it.thermal = thermal
                    it.videoOptions = videoOptions
                    it.setM43(m43Profile)
                }
            }
            renderer = created
        }
        width=w; height=h; display=d
        updateRenderer { it.resize(w,h,d) }
    }

    override fun onSurfaceTextureSizeChanged(st:SurfaceTexture,w:Int,h:Int) {
        val d = displayDegrees()
        post { width=w; height=h; display=d; updateRenderer { it.resize(w,h,d) } }
    }
    override fun onSurfaceTextureUpdated(st:SurfaceTexture) {
        val d = displayDegrees()
        if (d!=display) post {
            display=d
            val w=width; val h=height
            updateRenderer { it.resize(w,h,d) }
        }
    }
    override fun onSurfaceTextureDestroyed(st:SurfaceTexture): Boolean {
        if (released) return true
        // Let the render thread retire its EGL surface before releasing the texture.
        camera.post {
            if (target === st) {
                closeCamera()
                runCatching { finishVideo() }.onFailure { Log.w("A55Camera", "Video cleanup after surface loss failed", it) }
                updateRenderer { it.close() }
                renderer=null; target=null
            }
            render.post { st.release() }
        }
        return false
    }

    fun setZoom(value: Float, settle: Boolean = true) {
        if (!value.isFinite()) return
        val requested = value.coerceIn(minimumZoom(), POLICY_MAX_ZOOM)
        desiredZoom = requested
        desiredSettled = settle
        camera.removeCallbacks(reconcileZoom)
        if (!released) camera.post(reconcileZoom)
    }

    fun digitalCrop(): Float = selected()?.selection?.crop ?: 1f
    fun navigationCrop(): Float = selected()?.selection?.previewCrop ?: 1f
    fun fieldEquivalentMm(zoom: Float = desiredZoom): Float = inventory?.equivalentFocal(zoom) ?: 0f
    fun exposureRange():IntRange = selected()?.lens?.c?.get(C.CONTROL_AE_COMPENSATION_RANGE)?.let { it.lower..it.upper } ?: 0..0
    fun exposureStep():Float = selected()?.lens?.c?.get(C.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    fun isoRange():IntRange? = selected()?.lens?.takeIf { it.manual }?.c?.get(C.SENSOR_INFO_SENSITIVITY_RANGE)?.let { it.lower..it.upper }
    fun timeRange():LongRange? = selected()?.lens?.takeIf { it.manual }?.c?.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { it.lower..it.upper }
    fun hasFlash():Boolean = selected()?.lens?.c?.get(C.FLASH_INFO_AVAILABLE) == true
    fun hasRaw():Boolean = selected()?.lens?.raw != null && allowRaw
    fun wbModes():IntArray = selected()?.lens?.c?.get(C.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf(R.CONTROL_AWB_MODE_AUTO)
    fun maxFocusDiopters():Float = selected()?.lens?.takeIf { R.LENS_FOCUS_DISTANCE in it.c.availableCaptureRequestKeys }?.c?.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    fun navigationFrame():Bitmap? = renderer?.navigation
    fun previewFrame(width:Int):Bitmap? {
        if (!preview.isAvailable || preview.width==0 || width<=0) return null
        return runCatching { preview.getBitmap(width,(width.toFloat()*preview.height/preview.width).roundToInt().coerceAtLeast(1)) }.getOrNull()
    }
    fun cameraFps():Float = renderer?.fps ?: 0f
    fun diagnostics():String = buildString {
        val active = selected()
        appendLine("Active ${lensLabel()} · Camera2 ID ${activeCameraId() ?: "—"} · requested ${desiredZoom}× · 35 mm equivalent framing ${fieldEquivalentMm().roundToInt()} mm")
        active?.let { route ->
            val l = route.lens
            appendLine("Physical focal length ${l.focal} mm · application crop ${route.selection.crop}× · preview crop ${route.selection.previewCrop}×")
            appendLine("Camera2 session ${route.selection.openId} · physically pinned ${route.selection.pinPhysicalId != null} · seamless HAL zoom ${route.selection.halZoom ?: "unavailable"} · macro ${macroModuleId ?: "off"}")
        }
        appendLine("Preview ${cameraFps().roundToInt()} fps · measured ISO ${sensitivity ?: "—"} · exposure ${shutterNs ?: "—"} ns")
        appendLine("Last acquisition: $lastAcquisition")
        appendLine("Compute: ${gpuName()} · ${previewStats().backend}")
        append(characteristicReport)
    }

    fun setExposure(steps:Int) = post { ev=steps; repeatPreview() }
    internal fun setTorch(on:Boolean, result:((Boolean,TorchDecision)->Unit)?=null) = post {
        val previous = torch
        val decision = if (on && (!running || session == null || device == null ||
                series != null || selected()?.let(::isActive) != true)) {
            disableTorch("camera unavailable for manual torch")
            TorchDecision.DENIED_DISABLED
        } else flashSafety.request(on, userInitiated = true, flashAvailable = hasFlash())
        torch = on && decision == TorchDecision.ALLOWED
        if (on && !torch) {
            status(decision.message)
        }
        if (torch != previous) repeatPreview()
        val applied = torch
        result?.let { callback -> ui.post { callback(applied, decision) } }
    }
    fun setManual(iso:Int?,exposureNs:Long?) = post {
        if (this.iso == iso && this.time == exposureNs) return@post
        this.iso=iso; time=exposureNs; repeatPreview()
    }
    fun setWhiteBalance(mode:Int) = post {
        if (wb == mode) return@post
        wb=mode; repeatPreview()
    }
    fun setFocusDistance(diopters:Float?) = post {
        if (diopters != null) clearMacro("Manual focus")
        if (focusDpt == diopters && focusArea == null) return@post
        focusDpt=diopters; focusArea=null; repeatPreview()
    }

    private fun clearMacro(reason: String? = null) {
        if (macroModuleId != null || softwareMacro) {
            macroModuleId = null
            softwareMacro = false
            routeModuleId = null
            // An explicit override ends the automatic session entirely instead of
            // letting frozen metadata keep a stale assist engaged.
            macroController?.reset(SystemClock.uptimeMillis())
            if (reason != null) status(reason)
            reconcile()
        }
    }

    private fun reconcile() {
        val db=inventory ?: return
        if (!running || renderer==null || released) return
        // Drain a burst before changing its stream configuration.
        if (series != null) return
        val currentDevice=device
        val currentLens=lens
        if(currentDevice!=null && currentLens!=null && session!=null && configuredForComputational!=computationalEnabled) {
            val route = boundRoute ?: return
            clearReaders()
            try { configure(currentDevice,route) } catch(e:Exception) { routeFailed(route,"Session: ${e.message}") }
            return
        }
        val controller = macroController
        if (controller != null && macroModuleId != null) {
            val decision = controller.onZoom(SystemClock.uptimeMillis(), desiredZoom, unavailableModules)
            if (decision.changed) {
                macroModuleId = decision.moduleId
                routeModuleId = decision.moduleId
            }
        }
        val wanted = selectWithMacro(desiredZoom, desiredSettled)
        if (wanted==null) {
            closeCamera(); status("No compatible rear camera available"); return
        }
        if (macroModuleId != null && wanted.selection.moduleId != macroModuleId) {
            // The close-focus module became unavailable or was not selected.
            macroModuleId = null
            routeModuleId = null
        }
        val wantedModule = wanted.selection.moduleId
        if (wantedModule != lastRequestedRoute || desiredSettled) {
            zoomChangedLensAt = if (desiredSettled) 0L else SystemClock.uptimeMillis()
            lastRequestedRoute = wantedModule
        }
        val bound = boundRoute
        val bindingChanged = bound == null ||
            bound.lens.id != wanted.lens.id ||
            bound.selection.openId != wanted.selection.openId ||
            bound.selection.pinPhysicalId != wanted.selection.pinPhysicalId ||
            bound.selection.seamless != wanted.selection.seamless
        if (bindingChanged && (device!=null || opening)) {
            val remaining = zoomChangedLensAt + 72 - SystemClock.uptimeMillis()
            if (remaining > 0) {
                camera.removeCallbacks(reconcileZoom)
                camera.postDelayed(reconcileZoom, remaining)
                return
            }
            status("Switching lenses")
            switchRequestedAt=SystemClock.uptimeMillis()
            val opened=device
            if (opened!=null && opened.id==wanted.selection.openId) {
                clearReaders()
                prepareLens(wanted)
                activeZoom=desiredZoom
                updateRenderer { it.crop=wanted.selection.previewCrop; it.zoom=activeZoom }
                try { configure(opened,wanted) } catch (e: Exception) { routeFailed(wanted,"Lens ${wanted.lens.id}: ${e.message}") }
            } else {
                routeModuleId = wantedModule
                closeCamera(lensSwitch=true)
            }
            return
        }
        if (bound != null && !bindingChanged) {
            activeZoom = desiredZoom
            routeModuleId = wantedModule
            activeModuleId = wantedModule
            activeHalZoom = wanted.selection.halZoom
            val halChanged = wanted.selection.seamless && bound.selection.halZoom != wanted.selection.halZoom
            boundRoute = wanted
            updateRenderer { it.crop=wanted.selection.previewCrop; it.zoom=activeZoom }
            if (device!=null || opening || closing) {
                if (halChanged && session != null) repeatPreview()
                return
            }
        } else {
            activeZoom = desiredZoom
            updateRenderer { it.crop=wanted.selection.previewCrop; it.zoom=activeZoom }
        }
        if (device!=null || opening || closing) return
        open(wanted)
    }

    private fun prepareLens(route: LensRoute) {
        lens=route.lens
        boundRoute=route
        routeModuleId=route.selection.moduleId
        activeModuleId=route.selection.moduleId
        activePinnedId=route.selection.pinPhysicalId
        activeOpenId=route.selection.openId
        activeHalZoom=route.selection.halZoom
        resetShutter()
        focusArea=null; focusLocked=false; allowRaw=true
        nativeFirst=0; repeats=0; nativeFps=0f
        sourceWindow=0; sourceFrameCount=0; renderedFrames.set(0); previewDrops=0
    }

    @SuppressLint("MissingPermission")
    private fun open(route: LensRoute) {
        opening=true
        prepareLens(route)
        val epoch=++generation
        val openId=route.selection.openId
        try {
            manager.openCamera(openId,object:CameraDevice.StateCallback(){
                override fun onOpened(d:CameraDevice) {
                    opening=false
                    val wanted = selected()
                    if (epoch!=generation || released || !running || target==null ||
                        wanted == null || wanted.selection.openId != d.id || wanted.lens.id != lens?.id) {
                        closing=true; d.close(); return
                    }
                    device=d
                    val active = boundRoute ?: route
                    try { configure(d,active) } catch (e:Exception) { routeFailed(active,"Session: ${e.message}") }
                }
                override fun onClosed(d:CameraDevice) {
                    closing=false
                    if (device===d) device=null
                    if (running && !released) reconcile()
                }
                override fun onDisconnected(d:CameraDevice) {
                    opening=false; d.close()
                    if (epoch==generation) routeFailed(boundRoute ?: route,"Camera ${d.id} disconnected",openFailure=true)
                }
                override fun onError(d:CameraDevice,code:Int) {
                    opening=false; d.close()
                    if (epoch==generation) routeFailed(boundRoute ?: route,"Camera ${d.id} error $code",openFailure=true)
                }
            },camera)
        } catch(e:Exception) {
            opening=false
            routeFailed(route,"Open ID $openId: ${e.message}",openFailure=true)
        }
    }

    /**
     * Retire a failed binding and route to the next available module instead of
     * stopping the whole camera. Each physical module is attempted at most once
     * per start until the user reopens the camera.
     */
    private fun routeFailed(route: LensRoute, reason: String, openFailure: Boolean = false) {
        if (openFailure) unavailableOpen = unavailableOpen + route.selection.openId
        val key = if (route.selection.seamless) route.selection.openId else route.selection.moduleId
        unavailableModules = unavailableModules + key
        val controller = macroController
        if (macroModuleId != null && routeModuleId == macroModuleId && controller != null) {
            val decision = controller.markUnavailable(SystemClock.uptimeMillis(), desiredZoom,
                routeModuleId ?: route.selection.moduleId, unavailableModules)
            macroModuleId = decision.moduleId
            routeModuleId = decision.moduleId
        } else if (routeModuleId == route.selection.moduleId) {
            routeModuleId = null
        }
        closeCamera()
        runCatching { finishVideo() }.onFailure { Log.w("A55Camera", "Video cleanup after camera failure failed", it) }
        val fallback = selectWithMacro(desiredZoom, true)
        if (fallback != null && running) {
            Log.w("A55Camera", "Camera route fallback: $reason")
            status("Switching lenses")
            reconcile()
        } else {
            running = false
            status(reason)
        }
    }

    private fun failed(reason:String) {
        running=false
        closeCamera()
        runCatching { finishVideo() }.onFailure { Log.w("A55Camera", "Video cleanup after camera error failed", it) }
        status(reason)
    }

    private fun clearReaders() {
        val oldSession=session; session=null
        val oldRawImage=rawImage; rawImage=null; rawResult=null
        val oldJpeg=jpeg; jpeg=null
        val oldYuv=yuvReader; yuvReader=null
        val oldRawReader=rawReader; rawReader=null
        // A failed reader/session close must not prevent the device itself from
        // closing, or leave stale references available to late callbacks.
        runCatching { oldSession?.close() }.onFailure { Log.w("A55Camera", "Session close failed", it) }
        runCatching { oldRawImage?.close() }.onFailure { Log.w("A55Camera", "RAW image close failed", it) }
        runCatching { oldJpeg?.close() }.onFailure { Log.w("A55Camera", "JPEG reader close failed", it) }
        runCatching { oldYuv?.close() }.onFailure { Log.w("A55Camera", "YUV reader close failed", it) }
        runCatching { oldRawReader?.close() }.onFailure { Log.w("A55Camera", "RAW reader close failed", it) }
        firstFramePending.set(false)
        // Keep the GL input texture/SurfaceTexture across lens switches: the
        // preview surface is reusable by the next Camera2 session and leaving
        // it intact preserves the last displayed frame until the new lens
        // delivers its first buffer.
        surface=null
    }
    private fun closeCamera(lensSwitch:Boolean=false) {
        val flush = !lensSwitch || torch || series!=null || clip!=null
        generation++
        torch = false
        flashSafety.forceOff("camera closed")
        series?.let { b ->
            reject(b.onRejected,CaptureRejectionReason.INTERRUPTED,"Capture interrupted · completed originals are saved")
        }
        series=null; announce=false
        val opened=device
        device=null
        lens=null
        boundRoute=null
        activeModuleId=null
        activePinnedId=null
        activeOpenId=null
        activeHalZoom=null
        // Stop the old repeating torch request, then close the device even if
        // flushing or releasing one of its readers fails.
        // Closing the session already stops ordinary preview. Avoid a second HAL
        // flush for a preview-only handoff between independent rear devices.
        if (flush) {
            runCatching { session?.stopRepeating() }.onFailure { Log.w("A55Camera", "Stop repeating during close failed", it) }
            runCatching { session?.abortCaptures() }.onFailure { Log.w("A55Camera", "Abort captures during close failed", it) }
        }
        try {
            clearReaders()
        } finally {
            opened?.let {
                closing=true
                runCatching { it.close() }.onFailure { error -> Log.w("A55Camera", "Camera device close failed", error) }
            }
        }
        // If an open operation is in flight, its callback observes the generation change.
    }

    @Suppress("DEPRECATION")
    private fun configure(d:CameraDevice,route:LensRoute) {
        val l=route.lens
        val current = checkNotNull(renderer)
        val p = onRenderer { current.connect(l.preview!!,l.orientation,
            l.c.get(C.SENSOR_INFO_TIMESTAMP_SOURCE)==C.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) }
        surface=p
        val size=l.jpeg!!
        val jpg=ImageReader.newInstance(size.width,size.height,ImageFormat.JPEG,3)
        jpeg=jpg; jpg.setOnImageAvailableListener({ reader -> consumeJpeg(reader) },camera)
        val outputs=mutableListOf(p,jpg.surface)
        configuredForComputational=computationalEnabled
        if (computationalEnabled) l.computationalSizes.getOrNull(yuvCandidateIndex[l.id] ?: 0)?.let { size ->
            val ir=ImageReader.newInstance(size.width,size.height,ImageFormat.YUV_420_888,2)
            yuvReader=ir
            outputs.add(ir.surface)
            ir.setOnImageAvailableListener({ reader -> consumeComputational(reader) },camera)
        }
        if (allowRaw) l.raw?.let { raw ->
            val ir=ImageReader.newInstance(raw.width,raw.height,ImageFormat.RAW_SENSOR,2)
            rawReader=ir; outputs.add(ir.surface)
            ir.setOnImageAvailableListener({ reader ->
                val image=reader.acquireNextImage() ?: return@setOnImageAvailableListener
                if (reader!==rawReader || series?.raw!=true || series?.rawDone==true) image.close()
                else { rawImage?.close(); rawImage=image; saveRaw() }
            },camera)
        }
        val gen=generation
        val callback=object:CameraCaptureSession.StateCallback() {
            override fun onConfigured(s:CameraCaptureSession) {
                if (gen!=generation || d!==device || l!==lens || jpg!==jpeg) { s.close(); return }
                session=s; announce=true
                firstFramePending.set(inventory?.isPinned(l)!=true)
                Log.i("A55Camera","session id=${l.id} device=${d.id} jpeg=$size preview=${l.preview} zoom=$activeZoom hal=${route.selection.halZoom}")
                repeatPreview()
            }
            override fun onConfigureFailed(s:CameraCaptureSession) {
                s.close()
                if (gen!=generation || d!==device || l!==lens || jpg!==jpeg) return
                retryConfiguration(d,route,"Camera ${l.id} rejected stream combination")
            }
        }
        try {
            if (inventory?.isPinned(l)==true) {
                val configurations=outputs.map { target -> OutputConfiguration(target).apply { setPhysicalCameraId(l.id) } }
                d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,configurations,
                    Executor { command -> camera.post(command) },callback))
            } else d.createCaptureSession(outputs,callback,camera)
        } catch(e:Exception) {
            retryConfiguration(d,route,"Camera session: ${e.message}")
        }
    }

    private fun retryConfiguration(d:CameraDevice,route:LensRoute,reason:String) {
        val l=route.lens
        if (yuvReader!=null) {
            val next=(yuvCandidateIndex[l.id] ?: 0)+1
            yuvCandidateIndex[l.id]=next
            val reduced=l.computationalSizes.getOrNull(next)
            status(if (reduced!=null) "Retrying computational YUV at $reduced" else "Optional YUV unavailable · preserving full JPEG")
        } else if (rawReader!=null) {
            allowRaw=false
            status("Optional RAW unavailable with this stream combination · preserving full JPEG")
        } else { routeFailed(route,reason);return }
        clearReaders()
        try { configure(d,route) } catch(e:Exception) { routeFailed(route,"Camera session: ${e.message}") }
    }

    private fun request(device: CameraDevice, template: Int, lens: Lens): R.Builder =
        if (inventory?.isPinned(lens)==true) device.createCaptureRequest(template,setOf(lens.id))
        else device.createCaptureRequest(template)

    private fun controls(b:R.Builder,l:Lens,allowTorch:Boolean=false,zoomRatio:Float?=null) {
        b.set(R.CONTROL_MODE,R.CONTROL_MODE_AUTO)
        if (R.DISTORTION_CORRECTION_MODE_FAST in (l.c.get(C.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: intArrayOf()))
            b.set(R.DISTORTION_CORRECTION_MODE,R.DISTORTION_CORRECTION_MODE_FAST)
        val manual=l.manual && (iso!=null || time!=null)
        b.set(R.CONTROL_AE_MODE,if (manual) R.CONTROL_AE_MODE_OFF else R.CONTROL_AE_MODE_ON)
        if (manual) {
            l.c.get(C.SENSOR_INFO_SENSITIVITY_RANGE)?.let { b.set(R.SENSOR_SENSITIVITY,it.clamp(iso ?: sensitivity ?: 100)) }
            l.c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { b.set(R.SENSOR_EXPOSURE_TIME,it.clamp(time ?: shutterNs ?: 8_333_333L)) }
        } else l.c.get(C.CONTROL_AE_COMPENSATION_RANGE)?.let { b.set(R.CONTROL_AE_EXPOSURE_COMPENSATION,it.clamp(ev)) }
        if (!manual && l.c.get(C.CONTROL_AE_LOCK_AVAILABLE) == true) b.set(R.CONTROL_AE_LOCK,focusLocked)
        val wbModes=l.c.get(C.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
        if (wb in wbModes) b.set(R.CONTROL_AWB_MODE,wb)
        val modes=l.c.get(C.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val manualFocus=focusDpt!=null && (l.c.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f)>0 && R.LENS_FOCUS_DISTANCE in l.c.availableCaptureRequestKeys
        val af=when {
            manualFocus -> R.CONTROL_AF_MODE_OFF
            focusArea!=null && R.CONTROL_AF_MODE_AUTO in modes -> R.CONTROL_AF_MODE_AUTO
            R.CONTROL_AF_MODE_CONTINUOUS_PICTURE in modes -> R.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            else -> modes.firstOrNull() ?: R.CONTROL_AF_MODE_OFF
        }
        b.set(R.CONTROL_AF_MODE,af)
        if (manualFocus) b.set(R.LENS_FOCUS_DISTANCE,focusDpt!!.coerceIn(0f,l.c.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE)!!))
        focusArea?.let { area ->
            if ((l.c.get(C.CONTROL_MAX_REGIONS_AE) ?: 0)>0) b.set(R.CONTROL_AE_REGIONS,arrayOf(area))
            if ((l.c.get(C.CONTROL_MAX_REGIONS_AF) ?: 0)>0) b.set(R.CONTROL_AF_REGIONS,arrayOf(area))
        }
        // Only the ordinary live preview opts into manual torch use. Capture
        // requests and AE-settling previews remain OFF throughout a still series.
        b.set(R.FLASH_MODE, if (allowTorch && running && !released && series == null &&
            torch && flashSafety.isOn && l.c.get(C.FLASH_INFO_AVAILABLE) == true)
            R.FLASH_MODE_TORCH else R.FLASH_MODE_OFF)
        if (R.LENS_OPTICAL_STABILIZATION_MODE_ON in (l.c.get(C.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()))
            b.set(R.LENS_OPTICAL_STABILIZATION_MODE,R.LENS_OPTICAL_STABILIZATION_MODE_ON)
        if (zoomRatio != null && R.CONTROL_ZOOM_RATIO in l.c.availableCaptureRequestKeys) {
            l.zoomRange?.let { range -> b.set(R.CONTROL_ZOOM_RATIO,zoomRatio.coerceIn(range.lower,range.upper)) }
        }
    }

    private val meter=object:CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s:CameraCaptureSession,r:R,result:TotalCaptureResult) {
            if (s!==session) return
            shutterNs=result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            sensitivity=result.get(CaptureResult.SENSOR_SENSITIVITY)
            if(videoOptions?.horizon==true) horizon.timing(shutterNs ?: 0L,
                result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L)
            meterShutter(r)
            val selected=lens
            if (selected!=null && announce && inventory?.isPinned(selected)==true) {
                val physical=result.physicalCameraTotalResults[selected.id]
                if (physical!=null && !firstFramePending.get()) firstFramePending.set(true)
            }
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            if (nativeFirst == 0L) { nativeFirst=timestamp }
            repeats++
            sourceFrameCount++
            if (timestamp-nativeFirst >= 1_000_000_000L) {
                nativeFps = (repeats-1)*1e9f/(timestamp-nativeFirst)
                val rendered = renderedFrames.getAndSet(0)
                if (sourceWindow != 0L) previewDrops += max(0L, sourceFrameCount - rendered - 2)
                sourceWindow = timestamp; sourceFrameCount = 0
                repeats=1; nativeFirst=timestamp
            }
            updateMacro(result)
        }
    }

    /**
     * Feed Camera2 focus distance and AF state to the hysteretic macro
     * controller. Switching is frozen during captures, video, manual focus,
     * focus lock, exposure/focus metering and active pinch gestures so AE/AF
     * stays stable while a frame sequence is being acquired.
     */
    private fun updateMacro(result: TotalCaptureResult) {
        val controller = macroController ?: return
        val db = inventory ?: return
        if ((!controller.hasCandidates && !controller.supportsSoftwareFallback) || !desiredSettled) return
        if (series != null || clip != null || announce || device == null || session == null) return
        if (focusLocked || focusDpt != null || focusArea != null) return
        val activeRoute = boundRoute ?: return
        val activeMacro = macroModuleId
        val mainId = db.main?.id
        if (activeMacro == null && activeRoute.selection.moduleId != mainId) return
        val effective = result.physicalCameraTotalResults[activeRoute.lens.id] ?: result
        val phase = when (effective.get(CaptureResult.CONTROL_AF_STATE)) {
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN,
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> FocusPhase.SCANNING
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED,
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> FocusPhase.FOCUSED
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> FocusPhase.FAILED
            CaptureResult.CONTROL_AF_STATE_INACTIVE -> FocusPhase.INACTIVE
            else -> FocusPhase.UNKNOWN
        }
        val focus = effective.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val decision = controller.update(SystemClock.uptimeMillis(), desiredZoom, focus, phase,
            unavailableModules + unavailableOpen)
        if (decision.changed) {
            macroModuleId = decision.moduleId
            routeModuleId = decision.moduleId
            softwareMacro = controller.softwareEngaged
            when {
                decision.moduleId != null -> status("Macro camera · close focus")
                decision.software && controller.softwareEngaged -> status("Auto macro · close-focus assist on")
                decision.software -> status("Auto macro released")
                else -> status("Macro camera released")
            }
            camera.post { if (!released && running) reconcile() }
        }
    }

    private fun repeatPreview(trigger:Boolean=false) {
        val d=device ?: return; val s=session ?: return; val l=lens ?: return
        try {
            val b=request(d,if(priority!=null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW,l)
            val route = boundRoute
            val zoomRatio = if (route?.selection?.seamless == true) route.selection.halZoom else null
            b.addTarget(surface!!); controls(b,l,allowTorch=true,zoomRatio=zoomRatio)
            priority?.let { state ->
                b.setTag(state)
                b.set(R.CONTROL_AE_MODE,R.CONTROL_AE_MODE_OFF)
                if (l.c.get(C.CONTROL_AE_LOCK_AVAILABLE)==true) b.set(R.CONTROL_AE_LOCK,false)
                b.set(R.SENSOR_EXPOSURE_TIME,state.ns)
                b.set(R.SENSOR_SENSITIVITY,state.iso)
                b.set(R.SENSOR_FRAME_DURATION,1_000_000_000L/(videoOptions?.fps ?: 30))
            }
            val fast = l.previewFps
            val desiredFps = videoOptions?.fps ?: fast?.upper
            val fixed = desiredFps?.let { android.util.Range(it,it) }
            val supported = l.c.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            if ((videoOptions != null || fixedBenchmarkFps) && fixed != null && fixed in supported) b.set(R.CONTROL_AE_TARGET_FPS_RANGE,fixed)
            else if (fast != null && (b.get(R.CONTROL_AE_TARGET_FPS_RANGE)?.upper ?: 0) <= fast.upper)
                b.set(R.CONTROL_AE_TARGET_FPS_RANGE,fast)
            if (cancelFocusTrigger) {
                cancelFocusTrigger=false
                b.set(R.CONTROL_AF_TRIGGER,R.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(b.build(),null,camera)
                b.set(R.CONTROL_AF_TRIGGER,R.CONTROL_AF_TRIGGER_IDLE)
            }
            if (trigger && b.get(R.CONTROL_AF_MODE)==R.CONTROL_AF_MODE_AUTO) {
                b.set(R.CONTROL_AF_TRIGGER,R.CONTROL_AF_TRIGGER_START)
                s.capture(b.build(),null,camera)
                b.set(R.CONTROL_AF_TRIGGER,R.CONTROL_AF_TRIGGER_IDLE)
            }
            s.setRepeatingRequest(b.build(),meter,camera)
        } catch(e:Exception) {
            if (priority!=null && !torch) { rejectShutter(); return }
            // In particular, never leave the old TORCH request running when an
            // OFF request could not be submitted. Camera closure is the fallback,
            // and a rejected route falls back to the next optical module.
            val route = boundRoute
            if (route != null) routeFailed(route,"Preview control: ${e.message}")
            else failed("Preview control: ${e.message}")
        }
    }

    fun focus(x:Float,y:Float,lock:Boolean=false) = post {
        val l=lens ?: return@post
        val a=l.c.get(C.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
        val route=boundRoute ?: return@post
        val pinned=route.selection.pinPhysicalId != null
        val z=route.selection.previewCrop * (route.selection.halZoom ?: 1f)
        val angle=(l.orientation-display+360)%360
        val rotated=angle%180!=0
        val stream=l.preview
        val nativeAspect=if (pinned && stream != null) stream.width.toFloat()/stream.height else a.width().toFloat()/a.height()
        val aspect=if (rotated) 1f/nativeAspect else nativeAspect
        val viewAspect=width.toFloat()/height.coerceAtLeast(1)
        val locked=videoOptions?.horizon==true
        val roll=if(locked) renderer?.horizonRoll ?: 0f else 0f
        val inset=if(locked && stream!=null) {
            val ratio=stream.width.toFloat()/stream.height
            Horizon.inset(if(rotated) 1f/ratio else ratio,viewAspect)
        } else 1f
        val dx=x.coerceIn(0f,1f)-0.5f
        val dy=y.coerceIn(0f,1f)-0.5f
        val u=(dx*cos(roll)+dy*sin(roll)/viewAspect)*min(1f,viewAspect/aspect)/(z*inset)
        val v=(dy*cos(roll)-dx*sin(roll)*viewAspect)*min(1f,aspect/viewAspect)/(z*inset)
        val (sensorU,sensorV)=when(angle) { 90 -> v to -u; 180 -> -u to -v; 270 -> -v to u; else -> u to v }
        val widthFraction=if (pinned) l.previewWidthFraction else 1f
        val heightFraction=if (pinned) l.previewHeightFraction else 1f
        val rw=max(8,(a.width()*widthFraction*0.1f/z).roundToInt()).coerceAtMost(a.width())
        val rh=max(8,(a.height()*heightFraction*0.1f/z).roundToInt()).coerceAtMost(a.height())
        val left=(a.centerX()+sensorU*a.width()*widthFraction-rw/2).roundToInt().coerceIn(a.left,a.right-rw)
        val top=(a.centerY()+sensorV*a.height()*heightFraction-rh/2).roundToInt().coerceIn(a.top,a.bottom-rh)
        if (lock && focusLocked) {
            focusLocked=false; focusArea=null; cancelFocusTrigger=true
            repeatPreview()
            status("AE/AF unlocked")
            return@post
        }
        cancelFocusTrigger = focusLocked
        focusLocked = lock
        focusDpt=null
        focusArea=MeteringRectangle(Rect(left,top,left+rw,top+rh),MeteringRectangle.METERING_WEIGHT_MAX)
        repeatPreview(true)
        val epoch=++focusEpoch
        if (lock) {
            val ae = l.c.get(C.CONTROL_AE_LOCK_AVAILABLE) == true
            val af = R.CONTROL_AF_MODE_AUTO in (l.c.get(C.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf())
            status(when {
                ae && af -> "AE/AF locked"
                ae -> "Exposure locked"
                af -> "Focus locked"
                else -> "Focus and exposure lock unavailable"
            })
        } else camera.postDelayed({ if (!released && epoch==focusEpoch) { focusArea=null; repeatPreview() } },3000)
    }

    fun setComputationalEnabled(enabled:Boolean) = post {
        if(computationalEnabled!=enabled) { computationalEnabled=enabled;reconcile() }
    }

    fun cancelComputationalCapture() = post {
        val b=series ?: return@post
        val t=b.temporal ?: return@post
        if(b.finishing) return@post
        disableTorch("capture cancelled")
        if (series !== b) return@post // Off-request failure already closed/rejected the series.
        t.cancelled=true
        t.waiting=false
        b.n=t.submitted.coerceAtLeast(1)
        repeatPreview()
        status("Cancelling burst · keeping captured originals")
        finish(b)
    }

    private fun reject(callback:((CaptureRejection)->Unit)?,reason:CaptureRejectionReason,message:String) {
        status(message)
        if(callback!=null) ui.post { callback(CaptureRejection(reason,message)) }
    }

    fun capture(count:Int=1,raw:Boolean=false,metadataSidecar:Boolean=false,plan:ComputationalOptions?=null,
                onReferenceSaved: ((Uri) -> Unit)?=null, developRaw:Boolean=raw && plan!=null,
                onCaptureRejected: ((CaptureRejection) -> Unit)?=null, onSaved: ((CaptureBundle) -> Unit)? = null) {
        val accepted=!released && camera.post {
            val l=lens
            val activeRoute=boundRoute
            if (released || session==null || device==null || l==null || jpeg==null || announce ||
                activeRoute==null || selected()?.let(::isActive)!=true ||
                activeRoute.lens.id!=l.id) {
                reject(onCaptureRejected,CaptureRejectionReason.UNAVAILABLE,"Camera is switching or unavailable")
                return@post
            }
            if (series!=null) {
                reject(onCaptureRejected,CaptureRejectionReason.BUSY,"Capture in progress")
                return@post
            }
            // An OFF still request alone is insufficient: an ON repeating preview
            // can otherwise resume between burst frames and after the shutter.
            disableTorch("still capture")
            if (session==null || device==null) {
                reject(onCaptureRejected,CaptureRejectionReason.UNAVAILABLE,"Camera closed while disabling torch")
                return@post
            }
            val rotation=captureRotation.takeUnless { it==OrientationEventListener.ORIENTATION_UNKNOWN } ?: -display
            val temporal=plan?.takeIf { yuvReader!=null && thermalStatus<android.os.PowerManager.THERMAL_STATUS_SEVERE &&
                it.motion<=.68f }?.let(::Temporal)
            val b=Series(if(plan!=null) 1 else count.coerceIn(1,8),raw && rawReader!=null,l,activeZoom,
                activeRoute.selection.crop,if(activeRoute.selection.seamless) activeRoute.selection.halZoom else null,
                (l.orientation+rotation+360)%360,metadataSidecar,onSaved,temporal,
                plan!=null,onReferenceSaved,developRaw,onCaptureRejected)
            series=b
            submitStills(b,0 until b.n,0f)
            camera.postDelayed({ if(series===b && !b.finishing) abortSeries("Capture timed out") },30_000L)
        }
        if(!accepted) reject(onCaptureRejected,CaptureRejectionReason.UNAVAILABLE,"Camera has closed")
    }

    private fun compensation(b:Series,delta:Float):Int {
        val step=b.lens.c.get(C.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: return ev
        val bounds=b.lens.c.get(C.CONTROL_AE_COMPENSATION_RANGE) ?: return ev
        return if(step>0f) bounds.clamp(ev+(delta/step).roundToInt()) else ev
    }

    private fun submitStills(b:Series,indices:IntRange,delta:Float) {
        val d=device ?: return
        val cs=session ?: return
        val reader=jpeg ?: return
        val t=b.temporal
        try {
            val comp=compensation(b,delta)
            val requests=indices.map { i ->
                request(d,CameraDevice.TEMPLATE_STILL_CAPTURE,b.lens).apply {
                    addTarget(reader.surface)
                    if(t!=null) addTarget(checkNotNull(yuvReader).surface)
                    if(b.raw && i==0) {
                        addTarget(rawReader!!.surface)
                        if(b.developRaw) {
                            val keys=b.lens.c.availableCaptureRequestKeys
                            if(R.STATISTICS_LENS_SHADING_MAP_MODE in keys &&
                                b.lens.c.get(C.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)?.contains(R.STATISTICS_LENS_SHADING_MAP_MODE_ON)==true)
                                set(R.STATISTICS_LENS_SHADING_MAP_MODE,R.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                            if(R.STATISTICS_HOT_PIXEL_MAP_MODE in keys &&
                                b.lens.c.get(C.STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES)?.contains(true)==true)
                                set(R.STATISTICS_HOT_PIXEL_MAP_MODE,true)
                        }
                    }
                    setTag(i)
                    controls(this,b.lens,allowTorch=false,zoomRatio=b.zoomRatio)
                    if(!b.requestedPlan && b.n==1 && !b.raw && !torch && iso==null && time==null &&
                        videoOptions==null && b.lens.halZsl) {
                        set(R.CONTROL_ENABLE_ZSL,true)
                        b.halZslRequested=true
                    }
                    if(t!=null && delta!=0f) set(R.CONTROL_AE_EXPOSURE_COMPENSATION,comp)
                    set(R.JPEG_ORIENTATION,b.jpegOrientation)
                    set(R.JPEG_QUALITY,96.toByte())
                }.build()
            }
            cs.captureBurst(requests,object:CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session:CameraCaptureSession,r:R,res:TotalCaptureResult) {
                    if(series!==b) return
                    val index=r.tag as Int
                    val result=if(inventory?.isPinned(b.lens)==true) res.physicalCameraTotalResults[b.lens.id] else res
                    if(result==null) { abortSeries("Missing physical result on lens ${b.lens.id}");return }
                    val timestamp=result.get(CaptureResult.SENSOR_TIMESTAMP)
                    if(t!=null && timestamp!=null) t.metadata[timestamp]=index to result
                    if(index==0) {
                        b.stillMetadataReady=true;b.physicalVerified=true
                        Log.i("A55Camera","Still result id=${b.lens.id} focal=${result.get(CaptureResult.LENS_FOCAL_LENGTH)} mm")
                        if(b.raw) { rawResult=result;saveRaw() }
                    }
                    finish(b)
                }
                override fun onCaptureFailed(session:CameraCaptureSession,r:R,f:CaptureFailure) {
                    if(series===b) abortSeries("Capture failed (reason ${f.reason})")
                }
                override fun onCaptureSequenceAborted(session:CameraCaptureSession,id:Int) {
                    if(series===b) abortSeries("Capture sequence interrupted")
                }
            },camera)
            if(t!=null) {
                t.submitted=indices.last+1
                t.waiting=false
                t.lastComp=comp
                val index=indices.last
                camera.postDelayed({
                    if(series===b && !b.finishing && t.submitted==index+1 && index !in t.frames) {
                        t.fallback="YUV or matching sensor metadata unavailable"
                        b.n=t.submitted
                        repeatPreview();finish(b)
                    }
                },3500)
            }
            status(if(t==null) "Capturing ${b.n} frame${if(b.n==1) "" else "s"}" else if(indices.first==0) "Acquiring reference · YUV" else "Acquiring ${indices.last+1}/${b.n} · YUV")
        } catch(e:Exception) { abortSeries("Capture: ${e.message}") }
    }

    private fun consumeComputational(reader:ImageReader) {
        if(reader!==yuvReader) return
        val img=reader.acquireNextImage() ?: return
        img.use {
            val b=series ?: return
            val t=b.temporal ?: return
            if (t.fallback.isNotEmpty() || t.cancelled) return
            try {
                t.incoming[it.timestamp]=copyYuv(it)
            } catch(e:Exception) { t.fallback="YUV copy: ${e.message}";b.n=t.submitted }
            finish(b)
        }
    }

    /** Each temporal request receives its actual Image plus physical result before another is issued. */
    private fun advanceTemporal(b:Series,t:Temporal):Boolean {
        for (timestamp in t.metadata.keys.toList()) {
            val plane=t.incoming.remove(timestamp) ?: continue
            val (index,result)=t.metadata.remove(timestamp)!!
            t.frames[index]=plane.copy(exposureNs=result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                iso=result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                compensation=result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0)
        }
        if(t.cancelled || t.fallback.isNotEmpty()) return true
        val base=t.frames[0] ?: return false
        if(t.schedule==null) {
            val range=b.lens.c.get(C.CONTROL_AE_COMPENSATION_RANGE)
            val canBracket=range!=null && range.upper>range.lower && !focusLocked && iso==null && time==null
            t.schedule=exposureSchedule(base,t.options,thermalStatus,canBracket)
            b.n=t.schedule!!.size
        }
        if(t.waiting || t.frames.size<t.submitted) return false
        if(t.submitted>=b.n) return true
        val index=t.submitted
        val delta=t.schedule!![index]
        val comp=compensation(b,delta)
        if(t.lastComp==comp) {
            // Submit identical-exposure requests directly to the hardware queue. Cap a chunk at
            // two and keep night capture sequential so that cancelling leaves little work in flight.
            val next=index+1
            val last=if (!t.options.night && next<b.n && t.schedule!![next]==delta) next else index
            submitStills(b,index..last,delta)
        } else {
            // AE compensation needs several preview frames on LIMITED cameras. Use measured
            // exposure in the final still, even if AE reports convergence early or times out.
            val d=device ?: return false
            val cs=session ?: return false
            t.waiting=true
            val fire=Runnable {
                if(series===b && t.waiting && !t.cancelled && t.submitted==index)
                    submitStills(b,index..index,delta)
            }
            try {
                val preview=request(d,CameraDevice.TEMPLATE_PREVIEW,b.lens).apply {
                    addTarget(checkNotNull(surface))
                    controls(this,b.lens,zoomRatio=b.zoomRatio)
                    set(R.CONTROL_AE_EXPOSURE_COMPENSATION,comp)
                }.build()
                var observed=0
                cs.setRepeatingRequest(preview,object:CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session:CameraCaptureSession,r:R,result:TotalCaptureResult) {
                        meter.onCaptureCompleted(session,r,result)
                        if(result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)!=comp) return
                        observed++
                        val state=result.get(CaptureResult.CONTROL_AE_STATE)
                        if(observed>=3 && (state==CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                            state==CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)) fire.run()
                    }
                },camera)
                camera.postDelayed(fire,950)
            } catch(e:Exception) { fire.run() }
        }
        return false
    }

    private fun consumeJpeg(reader:ImageReader) {
        if (reader!==jpeg) return
        val image=reader.acquireNextImage() ?: return
        val b=series
        if (b==null || b.next>=b.n) { image.close(); return }
        val bytes=image.use { img ->
            val buf=img.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        }
        val index=b.next++
        writer.execute {
            try {
                val uri=store.write("Lens-${b.key}-original-${index+1}.jpg","image/jpeg") { it.write(bytes) }
                if(index==0 && b.onReferenceSaved!=null) ui.post { if(!released) b.onReferenceSaved.invoke(uri) }
                camera.post { if (series===b) { b.originals[index]=uri; finish(b) } }
            } catch(e:Exception) { camera.post { if (series===b) abortSeries("Save: ${e.message}") } }
        }
    }

    private fun saveRaw() {
        val b=series ?: return
        val img=rawImage ?: return
        val res=rawResult ?: return
        if (res.get(CaptureResult.SENSOR_TIMESTAMP)!=img.timestamp) {
            rawImage=null; img.close(); abortSeries("RAW frame timestamp mismatch"); return
        }
        rawImage=null; rawResult=null
        val size=android.util.Size(img.width,img.height)
        val orientation=when(b.jpegOrientation) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 }
        // Keep the full RAW plane and its sensor margins for DNG. The local renderer applies its own active crop.
        val budget=minOf(32L shl 20,Runtime.getRuntime().maxMemory()/8L)
        val packed=if (b.developRaw && 2L*img.width*img.height<=budget) try {
            packRaw16(img.planes[0].buffer,img.width,img.height,img.planes[0].rowStride,img.planes[0].pixelStride)
        } catch(e:Exception) {
            b.rawReason="local RAW copy unavailable (${e.javaClass.simpleName})";null
        } catch(e:OutOfMemoryError) {
            b.rawReason="local RAW memory budget exhausted";null
        } else null

        if(packed==null) {
            if(b.developRaw && b.rawReason.isEmpty()) b.rawReason="local RAW skipped for memory budget"
            try {
                img.use { frame -> DngCreator(b.lens.c,res).use { creator ->
                    creator.setOrientation(orientation)
                    b.rawUri=store.write("Lens-${b.key}.dng","image/x-adobe-dng") { creator.writeImage(it,frame) }
                } }
                b.rawDone=true
                finish(b)
            } catch(e:Exception) { abortSeries("DNG: ${e.message}") }
            return
        }
        img.close()
        writer.execute {
            try {
                val dng=DngCreator(b.lens.c,res).use { creator ->
                    creator.setOrientation(orientation)
                    store.write("Lens-${b.key}.dng","image/x-adobe-dng") {
                        creator.writeByteBuffer(it,size,packed.duplicate(),0L)
                    }
                }
                var reason=""
                val mosaic=try {
                    CameraRawDevelopment.copy(packed.asReadOnlyBuffer().order(java.nio.ByteOrder.nativeOrder()),
                        size.width,size.height,b.lens.c,res)
                } catch(e:Exception) {
                    reason="DNG saved, local RAW unavailable (${e.message})";null
                } catch(e:OutOfMemoryError) {
                    reason="DNG saved, local RAW memory budget exhausted";null
                }
                camera.post {
                    if(series===b) {
                        b.rawUri=dng;b.rawMosaic=mosaic;b.rawDone=true;b.rawReason=reason
                        finish(b)
                    }
                }
            } catch(e:Exception) { camera.post { if(series===b) abortSeries("DNG: ${e.message}") } }
        }
    }

    private fun finish(b:Series) {
        if (b.finishing) return
        val temporal=b.temporal
        if (temporal!=null && !advanceTemporal(b,temporal)) return
        if (!b.rawDone || !b.stillMetadataReady || (0 until b.n).any { b.originals[it]==null }) return
        if(temporal!=null) repeatPreview()
        b.finishing=true
        writer.execute {
            try {
                val originals=b.originals.filterNotNull()
                val photo=if (b.crop<=1.00001f) originals.first() else
                    store.crop(originals.first(),"Lens-${b.key}-${b.zoom}x-digital.jpg",b.crop,b.zoom,b.lens)
                val frames=if(temporal!=null && !temporal.cancelled) temporal.frames.values.toList() else emptyList()
                val source=when {
                    temporal?.cancelled==true -> "cancelled · originals retained"
                    temporal?.fallback?.isNotEmpty()==true -> temporal.fallback
                    frames.isNotEmpty() -> "YUV_420_888 ${frames.first().width}×${frames.first().height}"
                    b.requestedPlan -> "single JPEG fallback (stream, motion or thermal constraint)"
                    b.halZslRequested -> "camera JPEG · HAL ZSL requested"
                    else -> "camera JPEG"
                }
                val interval=if(frames.size>1) frames.last().timestampNs-frames.first().timestampNs else 0L
                val rate=if(interval>0L) java.lang.String.format(java.util.Locale.US,"%.2f fps",1e9*(frames.size-1)/interval) else "unmeasured"
                val report="$source · camera ${b.lens.id} · ${originals.size} JPEG / ${frames.size} YUV · " +
                    "measured sensor burst $rate · exposures ns/ISO ${frames.joinToString { "${it.exposureNs}/${it.iso}" }} · " +
                    "acquisition + original storage ${SystemClock.elapsedRealtime()-b.started} ms"
                if(b.sidecar) runCatching {
                    store.writeSidecar(b.key,b.dateTaken,b.lens,b.zoom,b.crop,originals,photo,frames=frames,diagnostics=report)
                }.onFailure { Log.w("A55Camera","Capture saved but sidecar export failed",it) }
                val captureReport=if(b.rawReason.isEmpty()) report else "$report · ${b.rawReason}"
                lastAcquisition=captureReport
                Log.i("LumaAcquisition",captureReport)
                val bundle=CaptureBundle(originals,photo,b.crop,b.zoom,b.lens.id,b.key,frames,b.jpegOrientation,
                    captureReport,b.rawUri,temporal?.cancelled==true,if(temporal?.cancelled==true) null else b.rawMosaic)
                camera.post {
                    if(series!==b) return@post
                    series=null;reconcile()
                    status("Saved ${b.n} original${if (b.n==1) "" else "s"}")
                    Log.i("A55Camera","capture id=${b.lens.id} session=${activeOpenId} verified=${b.physicalVerified} zoom=${b.zoom} crop=${b.crop} frames=${b.n} size=${b.lens.jpeg} durationMs=${SystemClock.elapsedRealtime()-b.started}")
                    ui.post { (b.onSaved ?: onCapture)(bundle) }
                }
            } catch (e:Exception) { camera.post { if (series===b) abortSeries("Digital photo: ${e.message}") } }
        }
    }

    private fun abortSeries(reason:String) {
        val b=series ?: return
        disableTorch("capture aborted")
        if (series !== b) return // Off-request failure already closed/rejected the series.
        series=null
        rawImage?.close(); rawImage=null; rawResult=null
        reject(b.onRejected,CaptureRejectionReason.FAILED,reason)
        // Retire this reader so a late JPEG cannot enter the next burst.
        closeCamera()
        reconcile()
    }
}
