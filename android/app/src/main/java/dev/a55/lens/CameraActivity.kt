package dev.a55.lens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.util.Size
import android.view.*
import android.widget.*
import luma.m43.M43Adjustments
import luma.m43.M43InputSpace
import luma.m43.M43Recipe
import luma.m43.M43Style
import kotlin.math.*

class CameraActivity : Activity() {
    internal val prefs by lazy { getSharedPreferences("controls", Context.MODE_PRIVATE) }
    internal lateinit var engine: CameraEngine
    internal lateinit var desktop: Desktop
    internal lateinit var root: FrameLayout
    private lateinit var texture: TextureView
    private lateinit var finder: FrameLayout
    private lateinit var marks: FinderOverlay
    private lateinit var liveImage: ImageView
    private lateinit var stillOverlay: ImageView
    private lateinit var nav: ImageView
    private lateinit var navBox: FrameLayout
    private lateinit var navReticle: View
    private lateinit var toolbar: LinearLayout
    private lateinit var carousel: LinearLayout
    private lateinit var presets: LinearLayout
    private lateinit var pro: LinearLayout
    private lateinit var dial: Wheel
    private lateinit var wheelPanel: FrameLayout
    private lateinit var wheelReadout: TextView
    private lateinit var reveal: WheelReveal
    private lateinit var pinch: ZoomGesture
    private var touchingZoom = false
    private var zoomRequestPending = false
    private var zoomSettled = false
    private var displayedPhysicalId: String? = null
    private var showLensFeedback = false
    private var uiStops = stops
    private var lastMinimum = Float.NaN
    private val dismissWheel = Runnable { if (!touchingZoom) toggleWheel(false) }
    private val submitZoom = Runnable {
        zoomRequestPending = false
        engine.setZoom(zoom, zoomSettled)
    }
    private lateinit var dialKey: Icon
    private lateinit var shutter: Icon
    private lateinit var album: FrameLayout
    private lateinit var thumb: ImageView
    private lateinit var readout: TextView
    private lateinit var message: TextView
    private lateinit var liveTag: TextView
    private lateinit var exposureButton: TextView
    private lateinit var timerKey: Icon
    private lateinit var gridKey: Icon
    private lateinit var torchKey: Icon
    private lateinit var aiKey: TextView
    private lateinit var previewOverlay: TextView
    private var previewConfiguration = PreviewSettings()
    private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val thermalListener = PowerManager.OnThermalStatusChangedListener {
        thermalStatus = it
        engine.updateThermalStatus(it)
    }
    private var presetGroup = -1
    private var presetSelection = -1f
    private val presetViews = mutableMapOf<Float, TextView>()
    private lateinit var presetHighlight: GradientDrawable
    private var navFrame: Bitmap? = null
    private var lastOverlayAt = 0L
    internal lateinit var panels: Panels
    private val ui = Handler(Looper.getMainLooper())
    private val qrWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var qrBusy = false
    private var scanning = false
    private var scanDeadline = 0L
    private var nextScan = 0L

    internal fun scanPairingCode() {
        if (videoBusy) { tell("Finish recording before pairing"); return }
        dismissPanel()
        desktop.stopLive()
        liveImage.visibility = View.GONE
        liveTag.visibility = View.GONE
        scanning = true
        scanDeadline = SystemClock.elapsedRealtime() + 40_000L
        if (inVideo) selectMode(modes.indexOf("Photo"))
        if (zoom != 1f) changeZoom(1f)
        tell("Point the finder at the desktop pairing QR")
    }

    private fun scanFrame(now: Long) {
        if (!scanning) return
        if (now >= scanDeadline) { scanning = false; tell("QR scan timed out"); return }
        if (qrBusy || now < nextScan) return
        val frame = engine.previewFrame(720) ?: return
        qrBusy = true
        nextScan = now + 280
        qrWorker.execute {
            val qr = runCatching {
                val pixels = IntArray(frame.width*frame.height)
                frame.getPixels(pixels,0,frame.width,0,0,frame.width,frame.height)
                val source = com.google.zxing.RGBLuminanceSource(frame.width,frame.height,pixels)
                val binary = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
                org.json.JSONObject(com.google.zxing.qrcode.QRCodeReader().decode(binary).text)
                    .takeIf { it.optString("type") == "a55-pair-v1" &&
                        it.optString("code").matches(Regex("[0-9]{8}")) &&
                        it.optString("pin").matches(Regex("[a-fA-F0-9]{64}")) && it.optString("host").isNotBlank() }
            }.getOrNull()
            frame.recycle()
            runOnUiThread {
                qrBusy = false
                if (qr != null && scanning && running) {
                    scanning = false
                    tell("Pairing with desktop…")
                    desktop.pair(qr.getString("host"),qr.getString("pin"),qr.getString("code")) { result ->
                        tell(result)
                        val away = qr.optString("away")
                        if (result == "Desktop paired" && away.isNotBlank()) desktop.setAwayAddress(away) { msg,_ -> tell(msg) }
                    }
                }
            }
        }
    }

    private var running = false
    private var ready = false
    private val development by lazy { PhotoDevelopment(applicationContext) }
    private val m43Development by lazy { M43Development(applicationContext) }
    internal var m43Enabled = false
        private set
    internal var m43Style = M43Style.STANDARD
        private set
    internal var m43Strength = 1f
        private set
    internal var m43Adjustments = M43Adjustments()
        private set
    private var computationPending=false
    private var cancelRequested=false
    private var developmentEpoch=0L
    internal val m43Busy get()=m43Development.busy
    internal val computationActive get()=computationPending || development.busy || m43Development.busy
    internal var lastDevelopment="No computational photograph yet"
        private set
    private var gyroMotion=-1f
    private var gyroAt=0L
    private val gyroListener=object:android.hardware.SensorEventListener {
        override fun onAccuracyChanged(sensor:android.hardware.Sensor?, accuracy:Int) {}
        override fun onSensorChanged(e:android.hardware.SensorEvent) {
            val speed=hypot(hypot(e.values[0],e.values[1]),e.values[2])
            val level=(speed/.7f).coerceIn(0f,1f)
            val dt=(e.timestamp-gyroAt).coerceAtLeast(0L)*1e-9f
            gyroMotion=if(gyroAt==0L) level else max(level,gyroMotion*exp(-dt/.45f))
            gyroAt=e.timestamp
        }
    }

    internal fun recipe():PhotoRecipe {
        val default=if(prefs.getBoolean("autoDevelop",false)) "DESKTOP_ULTRA" else "SMART"
        val processing=PhotoMode.entries.firstOrNull { it.name==prefs.getString("photoMode",default) } ?: PhotoMode.SMART
        return PhotoRecipe(processing,prefs.getString("photoProfile","Natural") ?: "Natural",
            prefs.getInt("photoStrength",65).coerceIn(0,100)/100f,prefs.getBoolean("photoHdr",true),
            prefs.getBoolean("photoNight",false),processing in listOf(PhotoMode.MAXIMUM,PhotoMode.DESKTOP_ULTRA) && prefs.getBoolean("photoReconstruct",false))
    }

    internal fun m43Recipe(): M43Recipe = M43Recipe(
        style = m43Style,
        adjustments = m43Adjustments,
        strength = m43Strength,
        input = M43InputSpace.SRGB_ISP,
    )

    private fun loadM43Settings() {
        m43Enabled = prefs.getBoolean("m43Enabled", false)
        m43Style = M43Style.fromKey(prefs.getString("m43Style", null)) ?: M43Style.STANDARD
        m43Strength = prefs.getInt("m43Strength", 100).coerceIn(0, 100) / 100f
        m43Adjustments = M43Adjustments.decode(prefs.getString("m43Adjustments", ""))
    }

    private fun saveM43Settings() {
        prefs.edit()
            .putBoolean("m43Enabled", m43Enabled)
            .putString("m43Style", m43Style.key)
            .putInt("m43Strength", (m43Strength * 100).roundToInt())
            .putString("m43Adjustments", m43Adjustments.encode())
            .apply()
    }

    internal fun setM43Enabled(value: Boolean) {
        m43Enabled = value
        saveM43Settings()
        applyM43()
    }

    internal fun setM43Style(value: M43Style) {
        m43Style = value
        saveM43Settings()
        applyM43()
    }

    internal fun setM43Strength(value: Float) {
        m43Strength = value.coerceIn(0f, 1f)
        saveM43Settings()
        if (m43Enabled) engine.setM43Strength(m43Strength)
    }

    internal fun setM43Adjustments(value: M43Adjustments) {
        m43Adjustments = value
        saveM43Settings()
        applyM43()
    }

    internal fun resetM43Adjustments() = setM43Adjustments(M43Adjustments())

    internal fun applyM43() {
        engine.setM43(if (m43Enabled) m43Recipe() else null)
    }

    internal fun configureAcquisition() {
        val enabled=mode=="Photo" && recipe().mode!=PhotoMode.INSTANT && !(prefs.getBoolean("raw",false) && engine.hasRaw())
        engine.setComputationalEnabled(enabled)
    }

    internal fun cancelDevelopment() {
        if(!computationActive) return
        cancelRequested=true
        developmentEpoch++
        development.cancel()
        m43Development.cancel()
        if (computationPending) engine.cancelComputationalCapture()
        tell("Cancelling development")
    }
    private var showWheel = false
    private var lensStatus = ""
    internal var zoom = 1f
        private set
    private var mode = "Photo"
    private val modes = listOf("Pro","Photo","Video","Burst")
    internal val inVideo get() = mode == "Video"
    internal val videoBusy get() = recording || videoStarting
    private var recording = false
    private var videoStarting = false
    private var videoStopping = false
    private var videoPaused = false
    private var recordingSince = 0L
    private var pausedAt = 0L
    private var pausedTotal = 0L
    private lateinit var recordClock: TextView
    private lateinit var pauseButton: TextView
    private val sensorManager by lazy { getSystemService(android.hardware.SensorManager::class.java) }
    private var orientationBeforeRecord = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private val gravityListener = object : android.hardware.SensorEventListener {
        private val rotation = FloatArray(9)
        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
        override fun onSensorChanged(event: android.hardware.SensorEvent) {
            if (event.sensor.type == android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR) {
                android.hardware.SensorManager.getRotationMatrixFromVector(rotation,event.values)
                engine.horizon.sample(event.timestamp,rotation[6],rotation[7])
            } else {
                val g = android.hardware.SensorManager.GRAVITY_EARTH
                engine.horizon.sample(event.timestamp,event.values[0]/g,event.values[1]/g,
                    event.sensor.type == android.hardware.Sensor.TYPE_ACCELEROMETER)
            }
        }
    }

    internal fun videoOptions() = VideoOptions(
        prefs.getInt("videoResolution",1080), prefs.getInt("videoFps",30), prefs.getBoolean("videoMic",true),
        prefs.getInt("videoZebra",0), prefs.getBoolean("videoFalseColor",false),prefs.getBoolean("videoHorizon",false),
        prefs.getBoolean("videoLandscape",false),prefs.getInt("horizonShutter",250)
    )

    internal fun updateVideoSettings() {
        val options = videoOptions().takeIf { inVideo }
        engine.setVideoOptions(options)
        if (!videoBusy) {
            val orientation = if (options?.landscape==true) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            if (requestedOrientation!=orientation) requestedOrientation=orientation
        }
        sensorManager.unregisterListener(gravityListener)
        engine.horizon.reset()
        if (running && options?.horizon == true) {
            val registered = listOf(android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR,
                android.hardware.Sensor.TYPE_GRAVITY, android.hardware.Sensor.TYPE_ACCELEROMETER).any { type ->
                val sensor = sensorManager.getDefaultSensor(type) ?: return@any false
                sensorManager.registerListener(gravityListener,sensor,10_000)
            }
            if (!registered) {
                prefs.edit().putBoolean("videoHorizon",false).apply()
                engine.setVideoOptions(options.copy(horizon=false))
                tell("Horizon lock unavailable on this device")
            }
        }
    }

    private fun showVideoState() {
        aiKey.text=if(inVideo) "Tools" else "AI"
        aiKey.contentDescription=if(inVideo) "Video settings" else "On-device preview enhancement"
        shutter.recordVideo=inVideo
        shutter.active=recording
        shutter.contentDescription = if (recording) "Stop recording" else if (inVideo) "Record video" else "Shutter"
        pauseButton.visibility=if (recording) View.VISIBLE else View.GONE
        pauseButton.text=if (videoPaused) "Resume" else "Pause"
        recordClock.visibility=if (recording) View.VISIBLE else View.GONE
    }

    private fun videoShutter() {
        if (videoStarting || videoStopping) return
        if (recording) {
            videoStopping=true
            engine.stopVideo()
            return
        }
        if (!ready) { tell("Waiting for camera"); return }
        val options = videoOptions()
        if (options.sound && checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),8)
            return
        }
        videoStarting=true
        orientationBeforeRecord=requestedOrientation
        requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED
        engine.beginVideo(options,root.height>=root.width,{ ok ->
            videoStarting=false
            recording=ok
            if (ok) { recordingSince=SystemClock.elapsedRealtime();pausedTotal=0;videoPaused=false }
            else requestedOrientation=orientationBeforeRecord
            showVideoState()
        },{ uri ->
            recording=false
            videoPaused=false
            videoStopping=false
            requestedOrientation=orientationBeforeRecord
            showVideoState()
            if (uri!=null) { remember(uri);tell("Video saved") } else tell("Video was too short to save")
        })
    }
    private var torch = false
    internal var ev = 0
    internal var iso: Int? = null
    internal var exposureNs: Long? = null
    internal var focusDistance: Float? = null
    internal var wb = 1
    private var countdown = false
    internal var latest: Uri? = null
    private val history = mutableListOf<Uri>()
    private var navTime = 0L
    private var returnTime = 0L
    private var returnFps = 0f
    internal var modal: View? = null
    internal fun dp(n:Int)=(n*resources.displayMetrics.density).roundToInt()
    internal fun shape(color:Int, radius:Int=12, stroke:Int=0):GradientDrawable = GradientDrawable().apply {
        setColor(color);cornerRadius=dp(radius).toFloat()
        if(stroke!=0)setStroke(dp(1),stroke)
    }
    internal fun label(value:String, sp:Int, color:Int=Color.WHITE)=TextView(this).apply {
        text=value; textSize=sp.toFloat();setTextColor(color);gravity=Gravity.CENTER
        typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL);includeFontPadding=false
    }
    private fun icon(name:String, action:()->Unit) = Icon(this,name).apply {
        contentDescription=name;isFocusable=true;setOnClickListener{action()}
    }
    private fun imageLayer()=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_XY;visibility=View.GONE }
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        loadM43Settings()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes=window.attributes.apply { layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        root=FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        val current = display?.mode
        val fastest = display?.supportedModes?.filter {
            it.physicalWidth == current?.physicalWidth && it.physicalHeight == current.physicalHeight
        }?.maxByOrNull { it.refreshRate }
        if (fastest != null && fastest.refreshRate > 60f) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = fastest.modeId }
        }
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior=WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        finder=FrameLayout(this)
        root.addView(finder)
        texture=TextureView(this);finder.addView(texture)
        liveImage=imageLayer();finder.addView(liveImage)
        stillOverlay=imageLayer().apply { setBackgroundColor(0x34000000) };finder.addView(stillOverlay)
        marks=FinderOverlay(this).apply { contentDescription="Camera viewfinder" };finder.addView(marks)
        navBox=FrameLayout(this).apply { background=shape(0x99000000.toInt(),4,0x88ffffff.toInt());setPadding(dp(2),dp(2),dp(2),dp(2));visibility=View.GONE }
        nav=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER }
        navBox.addView(nav)
        navReticle=View(this).apply { background=shape(Color.TRANSPARENT,0,GOLD) }
        navBox.addView(navReticle,FrameLayout.LayoutParams(dp(12),dp(12),Gravity.CENTER))
        finder.addView(navBox,FrameLayout.LayoutParams(dp(82),dp(108),Gravity.TOP or Gravity.END).apply { rightMargin=dp(12);topMargin=dp(12) })
        liveTag=label("AI preview",11,GOLD).apply { background=shape(0xb51b1b1b.toInt(),12);visibility=View.GONE }
        finder.addView(liveTag,FrameLayout.LayoutParams(dp(90),dp(24),Gravity.TOP or Gravity.START).apply { leftMargin=dp(12);topMargin=dp(12) })
        previewOverlay = label("",10).apply {
            gravity = Gravity.START
            typeface = Typeface.MONOSPACE
            setPadding(dp(7),dp(5),dp(7),dp(5))
            background = shape(0xbe151515.toInt(),6)
            visibility = View.GONE
        }
        recordClock=label("00:00",12,0xffff5359.toInt()).apply {
            background=shape(0xcc111111.toInt(),14)
            visibility=View.GONE
        }
        finder.addView(recordClock,FrameLayout.LayoutParams(dp(70),dp(25),Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin=dp(12) })
        finder.addView(previewOverlay,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(10); topMargin = dp(25)
        })
        readout=label("",11).apply { setShadowLayer(dp(2).toFloat(),0f,1f,Color.BLACK) }
        root.addView(readout)
        message=label("",12).apply {setPadding(dp(10),0,dp(10),0);background=shape(0xbe151515.toInt(),15);visibility=View.GONE;maxLines=2}
        message.setOnClickListener { if(computationActive) cancelDevelopment() }
        message.isClickable=false
        root.addView(message)
        engine=CameraEngine(this,texture,::cameraStatus,{ remember(it.photo) })
        engine.setAutomatedTest(intent.getBooleanExtra("luma_automated_test", false))
        desktop=Desktop(this,::tell,::remember)
        panels=Panels(this)
        toolbar=LinearLayout(this).apply { gravity=Gravity.CENTER }
        root.addView(toolbar)
        fun top(v:View){toolbar.addView(v,LinearLayout.LayoutParams(0,-1,1f))}
        torchKey=icon("Torch") {
            if(!engine.torchAllowed()) {
                torch=false;torchKey.active=false
                tell(engine.flashSafetyDiagnostics())
            } else {
                val want=!torch
                engine.setTorch(want){on,decision ->
                    torch=on;torchKey.active=on
                    if(want&&!on) tell(decision.message)
                }
            }
        };top(torchKey)
        timerKey=icon("Timer") {
            val t=when(prefs.getInt("timer",0)){0->3;3->10;else->0}
            prefs.edit().putInt("timer",t).apply();timerKey.active=t!=0;tell(if(t==0)"Timer off" else "$t s timer")
        };top(timerKey)
        gridKey=icon("Grid") {marks.grid=!marks.grid;gridKey.active=marks.grid;prefs.edit().putBoolean("grid",marks.grid).apply()};top(gridKey)
        aiKey = label("AI",16).apply {
            contentDescription = "On-device preview enhancement"
            setOnClickListener { if (inVideo) panels.videoSettings() else panels.localPreview() }
            setOnLongClickListener { panels.enhancement(); true }
        }
        top(aiKey)
        top(icon("Settings"){panels.settings()})
        presets=LinearLayout(this).apply {gravity=Gravity.CENTER;background=shape(0xaf111216.toInt(),24)}
        root.addView(presets)
        presetHighlight = shape(0xff343437.toInt(),20)
        wheelPanel=FrameLayout(this).apply { visibility=View.GONE }
        wheelReadout=label("",15,GOLD).apply {
            contentDescription="Zoom framing"
            setShadowLayer(dp(3).toFloat(),0f,1f,Color.BLACK)
        }
        dial=Wheel(this,{ changeZoom(it, false) },::trackWheel).apply {
            contentDescription="Radial zoom wheel"
            isClickable=true
        }
        wheelPanel.addView(dial,FrameLayout.LayoutParams(-1,-1).apply { topMargin=dp(30) })
        wheelPanel.addView(wheelReadout,FrameLayout.LayoutParams(-2,dp(26),Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        root.addView(wheelPanel)
        reveal=WheelReveal(wheelPanel,dp(18).toFloat()) { refreshZoom() }
        carousel=LinearLayout(this).apply{gravity=Gravity.CENTER};root.addView(carousel)
        pro=LinearLayout(this).apply {gravity=Gravity.CENTER;background=shape(0xbb161618.toInt(),8);visibility=View.GONE};root.addView(pro)
        exposureButton=label("EV  0",11).apply {setOnClickListener{panels.exposure()}}
        pro.addView(exposureButton)
        for ((key,action) in listOf<Pair<String,()->Unit>>("ISO / S" to {panels.manual()}, "WB" to {panels.whiteBalance()}, "AF" to {panels.focus()})){
            pro.addView(label(key,11).apply { setPadding(dp(9),0,dp(9),0);setOnClickListener{action()} },LinearLayout.LayoutParams(-2,-1))
        }
        shutter=icon("Shutter"){shoot()};root.addView(shutter)
        shutter.setOnLongClickListener { shoot(burst=true);true }
        dialKey=icon("Zoom dial"){toggleWheel(!showWheel)};root.addView(dialKey)
        album=FrameLayout(this).apply { contentDescription="Recent photos";setOnClickListener{panels.gallery(history.toList())};isFocusable=true }
        album.addView(Icon(this,"Gallery"))
        thumb=ImageView(this).apply {scaleType=ImageView.ScaleType.CENTER_CROP;background=shape(0xff222222.toInt(),8);clipToOutline=true;visibility=View.GONE}
        album.addView(thumb,FrameLayout.LayoutParams(dp(37),dp(37),Gravity.CENTER))
        root.addView(album)
        pauseButton=label("Pause",12).apply {
            background=shape(0xf0222222.toInt(),18)
            visibility=View.GONE
            setOnClickListener {
                if (!videoStopping) engine.pauseVideo { paused ->
                    val now=SystemClock.elapsedRealtime()
                    if (paused) pausedAt=now else pausedTotal+=now-pausedAt
                    videoPaused=paused
                    showVideoState()
                }
            }
        }
        root.addView(pauseButton)
        zoom=state?.getFloat("zoom",1f) ?: 1f;engine.setZoom(zoom)
        mode=state?.getString("mode") ?: "Photo"
        loadHistory(); installGestures()
        marks.grid=prefs.getBoolean("grid",false);gridKey.active=marks.grid
        timerKey.active=prefs.getInt("timer",0)!=0
        updateControls()
        showVideoState()
        updateVideoSettings()
        root.addOnLayoutChangeListener { _,l,t,r,b,ol,ot,or,ob -> if(r-l!=or-ol || b-t!=ob-ot) layout() }
        root.setOnApplyWindowInsetsListener { _,ins -> root.post { layout() };ins }
    }

    private fun place(view:View,x:Int,y:Int,w:Int,h:Int){
        val lp=view.layoutParams as? FrameLayout.LayoutParams
        if(lp!=null && lp.width==w && lp.height==h && lp.leftMargin==x && lp.topMargin==y)return
        view.layoutParams=FrameLayout.LayoutParams(w.coerceAtLeast(1),h.coerceAtLeast(1)).apply {leftMargin=x;topMargin=y}
    }
    private fun layout(){
        val w=root.width;val h=root.height;if(w==0||h==0)return
        val cut=root.rootWindowInsets?.displayCutout
        val insetTop=max(dp(6),cut?.safeInsetTop ?: 0)
        val left=cut?.safeInsetLeft ?: 0
        val right=w-(cut?.safeInsetRight ?: 0)
        val landscape=w>h
        val fw:Int;val fh:Int;val fx:Int;val fy:Int;val controlsCenter:Int;val controlsY:Int
        if(!landscape){
            val top=insetTop+dp(46)
            val room=(h-top-dp(137)).coerceAtLeast(dp(120))
            val aspect = if (inVideo) 9f/16f else .75f
            fw=min(w,(room*aspect).roundToInt());fh=(fw/aspect).roundToInt();fx=(w-fw)/2;fy=top+(room-fh)/2
            controlsCenter=w/2;controlsY=h-dp(58)
            place(toolbar,dp(10),insetTop,w-dp(20),dp(42))
            place(carousel,0,h-dp(139),w,dp(42))
            place(album,w/2-dp(117),controlsY-dp(25),dp(50),dp(50))
            place(dialKey,w/2+dp(66),controlsY-dp(25),dp(50),dp(50))
        }else{
            val controlsX=right-dp(94)
            val aspect = if(inVideo) 16f/9f else 4f/3f
            fh=min(h,((controlsX-left)/aspect).roundToInt());fw=(fh*aspect).roundToInt();fx=left+(controlsX-left-fw)/2;fy=(h-fh)/2
            controlsCenter=right-dp(52);controlsY=h/2
            place(toolbar,fx+dp(5),max(fy,insetTop),fw-dp(10),dp(38))
            place(carousel,fx,h-dp(39),fw,dp(38))
            place(album,controlsCenter-dp(25),h-dp(75),dp(50),dp(50))
            place(dialKey,controlsCenter-dp(25),dp(23),dp(50),dp(50))
        }
        place(finder,fx,fy,fw,fh)
        place(shutter,controlsCenter-dp(40),controlsY-dp(40),dp(80),dp(80))
        val pauseX=if (landscape) controlsCenter-dp(31) else controlsCenter+dp(61)
        val pauseY=if (landscape) controlsY+dp(45) else controlsY-dp(18)
        place(pauseButton,pauseX,pauseY,dp(62),dp(36))
        val stripY=fy+fh-dp(if(landscape)90 else 54)
        val stripWidth=min(fw-dp(20),dp(270))
        place(presets,fx+(fw-stripWidth)/2,stripY,stripWidth,dp(38))
        place(readout,fx,stripY-dp(25),fw,dp(20))
        place(pro,fx+(fw-min(fw,dp(260)))/2,stripY-dp(69),min(fw,dp(260)),dp(36))
        val wheelHeight=min(dp(116),(stripY-fy-dp(45)).coerceAtLeast(dp(70)))
        place(wheelPanel,fx,stripY-dp(4)-wheelHeight,fw,wheelHeight)
        place(message,fx+dp(12),fy+dp(if(landscape)50 else 10),fw-dp(24),dp(38))
        val navLp=navBox.layoutParams as FrameLayout.LayoutParams
        navLp.width=dp(if(landscape)100 else 78);navLp.height=dp(if(landscape)75 else 104);navLp.topMargin=dp(if(landscape)48 else 12);navBox.layoutParams=navLp
    }
    private fun installGestures(){
        var lastRequest=zoom
        pinch=ZoomGesture(
            { x,y -> modal==null && (contains(dial,x,y) || (contains(marks,x,y) &&
                !contains(presets,x,y) && !contains(pro,x,y) && !contains(toolbar,x,y))) },
            { x,y -> contains(dial,x,y) },
            { lastRequest=zoom; trackWheel(true) },
            { factor, finalSample ->
                // Undo resampling against the uncapped MOVE so releasing at 100×
                // cannot pull the wheel back below the limit.
                lastRequest=(if(finalSample) lastRequest else zoom)*factor
                changeZoom(lastRequest,false)
            },
            { dial.dragBy(it); lastRequest=zoom }, { trackWheel(false) }
        )
        var sx=0f;var sy=0f;var startEv=0;var multi=false;var held=false
        val hold=Runnable {
            held=true
            engine.focus(sx/marks.width,sy/marks.height,true)
            marks.mark(sx,sy)
            marks.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        marks.setOnTouchListener { v,e ->
            when(e.actionMasked){
                MotionEvent.ACTION_DOWN->{
                    sx=e.x;sy=e.y;multi=false;startEv=ev;held=false
                    ui.postDelayed(hold,ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_POINTER_DOWN->{multi=true;ui.removeCallbacks(hold)}
                MotionEvent.ACTION_CANCEL->ui.removeCallbacks(hold)
                MotionEvent.ACTION_MOVE->{
                    if (abs(e.x-sx)+abs(e.y-sy)>dp(12)) ui.removeCallbacks(hold)
                    if (!held && !multi && abs(e.y-sy)>dp(17) && abs(e.y-sy)>abs(e.x-sx)) {
                        val range=engine.exposureRange()
                        val value=(startEv+((sy-e.y)/dp(32)).roundToInt()).coerceIn(range)
                        if(value!=ev)setComp(value)
                    }
                }
                MotionEvent.ACTION_UP->{
                    ui.removeCallbacks(hold)
                    if (!multi && !held) {
                    if(abs(e.x-sx)>dp(65) && abs(e.x-sx)>abs(e.y-sy))selectMode((modes.indexOf(mode)+(if(e.x<sx)1 else -1)).coerceIn(modes.indices))
                    else if(abs(e.x-sx)+abs(e.y-sy)<dp(15)){
                        toggleWheel(false);engine.focus(e.x/v.width,e.y/v.height);marks.mark(e.x,e.y);v.performClick()
                    }
                    }
                }
            };true
        }
        var x=0f
        carousel.setOnTouchListener{_,event ->
            if(event.action==MotionEvent.ACTION_DOWN)x=event.x
            if(event.action==MotionEvent.ACTION_UP && abs(event.x-x)>dp(30))selectMode((modes.indexOf(mode)+(if(event.x<x)1 else -1)).coerceIn(modes.indices))
            true
        }
    }

    private val viewPosition=IntArray(2)
    private fun contains(view:View,x:Float,y:Float):Boolean {
        if (!view.isShown) return false
        view.getLocationInWindow(viewPosition)
        return x>=viewPosition[0] && x<viewPosition[0]+view.width && y>=viewPosition[1] && y<viewPosition[1]+view.height
    }

    override fun dispatchTouchEvent(event:MotionEvent):Boolean {
        if (::pinch.isInitialized && pinch.dispatch(event) {
            val cancel=MotionEvent.obtain(event)
            cancel.action=MotionEvent.ACTION_CANCEL
            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
        }) return true
        return super.dispatchTouchEvent(event)
    }

    private fun selectMode(i:Int){
        if (mode == modes[i] || videoBusy) return
        mode=modes[i]
        showVideoState()
        updateVideoSettings()
        layout()
        engine.resetPreviewEnhancement()
        if(mode!="Pro"){iso=null;exposureNs=null;wb=1;focusDistance=null;engine.setManual(null,null);engine.setWhiteBalance(1);engine.setFocusDistance(null)}
        updateControls()
    }
    internal fun updateControls(){
        applyPreviewSettings()
        applyM43()
        configureAcquisition()
        carousel.removeAllViews()
        for((i,m) in modes.withIndex()){
            val item=label(m,14,if(m==mode) GOLD else 0xffdedee0.toInt())
            item.letterSpacing=.035f
            if(m==mode) {
                val marker=android.graphics.drawable.GradientDrawable().apply {
                    shape=android.graphics.drawable.GradientDrawable.OVAL
                    setColor(GOLD)
                    setSize(dp(4),dp(4))
                }
                item.setCompoundDrawablesWithIntrinsicBounds(null,null,null,marker)
                item.compoundDrawablePadding=dp(3)
                item.setPadding(0,dp(7),0,0)
            }
            item.typeface=Typeface.create(if(m==mode)"sans-serif-medium" else "sans-serif",0)
            item.setOnClickListener{selectMode(i)}
            carousel.addView(item,LinearLayout.LayoutParams(dp(70),-1))
        }
        refreshZoom()
    }
    internal fun applyPreviewSettings() {
        val mode = PreviewMode.valueOf(prefs.getString("localPreview","OFF") ?: "OFF")
        previewConfiguration = PreviewSettings(mode,prefs.getFloat("localPreviewZoom",5f),prefs.getFloat("localPreviewStrength",.65f),splitComparison=prefs.getBoolean("localPreviewSplit",false))
        engine.setPreviewEnhancement(previewConfiguration)
        aiKey.setTextColor(if(mode==PreviewMode.OFF) Color.WHITE else GOLD)
        desktop.stopLive()
        liveImage.visibility = View.GONE
        liveTag.visibility = View.GONE
        previewOverlay.visibility = if(prefs.getBoolean("previewOverlay",false)) View.VISIBLE else View.GONE
    }
    private fun refreshZoom(){
        val minimum=engine.minimumZoom()
        if (minimum!=lastMinimum) {
            lastMinimum=minimum
            dial.minimum=minimum
            val transitions=engine.lensTransitionZooms()
            uiStops=(listOf(minimum)+stops.filter { it>minimum+.05f }+transitions).distinct().sorted().toFloatArray()
            dial.setStops(uiStops)
            presetGroup=-1
        }
        val group = if (zoom >= 15f) 1 else 0
        if (group != presetGroup) {
            presetGroup = group
            presetSelection = -1f
            presetViews.clear()
            presets.removeAllViews()
            val choices = if(group==1) uiStops.filter { it>=10f } else uiStops.filter { it<=10f }
            for(z in choices) {
                val v = label(zoomText(z),13)
                v.contentDescription = "Zoom ${zoomText(z)}x"
                v.setOnClickListener { if(z==zoom) toggleWheel(!showWheel) else changeZoom(z) }
                v.setOnLongClickListener { toggleWheel(true);true }
                presetViews[z] = v
                presets.addView(v,LinearLayout.LayoutParams(0,dp(32),1f))
            }
        }
        val selected = presetViews.keys.minBy { abs(ln(it/zoom)) }
        if (presetSelection != selected) {
            presetViews[presetSelection]?.apply {
                background = null
                setTextColor(Color.WHITE)
                text = zoomText(presetSelection)
            }
            presetViews.getValue(selected).apply { background=presetHighlight;setTextColor(GOLD) }
            presetSelection = selected
        }
        val displayZoom = "${zoomText(zoom)}×"
        presetViews.getValue(selected).apply { if (text.toString()!=displayZoom) text=displayZoom }
        val equivalent=engine.fieldEquivalentMm(zoom)
        val focal=if(equivalent.isFinite() && equivalent>0f) "${equivalent.roundToInt()} mm equiv." else "— mm equiv."
        val lensLabel=lensStatus.substringBefore(" · ID ").takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        if(wheelPanel.visibility==View.VISIBLE) wheelReadout.text="$focal  ·  $displayZoom$lensLabel"
        readout.text="$focal$lensLabel"
        val compact=wheelPanel.visibility!=View.VISIBLE
        readout.visibility=if(compact && (zoom!=1f || mode=="Pro")) View.VISIBLE else View.GONE
        dial.zoom=zoom
        pro.visibility=if(mode=="Pro" && compact) View.VISIBLE else View.GONE
        exposureButton.text="  EV  ${"%.1f".format(ev*engine.exposureStep())}  "
        navBox.visibility=if(zoom>=NAVIGATION_ZOOM)View.VISIBLE else View.GONE
        dialKey.active=showWheel
    }
    private fun changeZoom(value:Float, settle:Boolean=true){
        if (!value.isFinite()) return
        val next=value.coerceIn(engine.minimumZoom(),100f)
        if(showWheel && !touchingZoom) scheduleWheelDismissal()
        if(next!=zoom) {
            zoom=next
            showLensFeedback=true
            refreshZoom()
        }
        zoomSettled=settle
        if(!zoomRequestPending) { zoomRequestPending=true;root.postOnAnimation(submitZoom) }
    }
    private val fade=Runnable {
        texture.setRenderEffect(null)
        texture.animate().cancel()
        texture.animate().scaleX(1f).scaleY(1f).setDuration(95).start()
        stillOverlay.animate().alpha(0f).setDuration(85).withEndAction {
            stillOverlay.visibility=View.GONE
        }.start()
    }
    private fun trackWheel(down:Boolean) {
        touchingZoom=down
        if (down) toggleWheel(true) else {
            changeZoom(zoom)
            if (showWheel) scheduleWheelDismissal()
        }
    }
    private fun scheduleWheelDismissal() {
        ui.removeCallbacks(dismissWheel)
        if (!touchingZoom) ui.postDelayed(dismissWheel,2000)
    }
    private fun toggleWheel(show:Boolean){
        showWheel=show
        ui.removeCallbacks(dismissWheel)
        reveal.show(show)
        if (show) scheduleWheelDismissal()
        refreshZoom()
    }
    internal fun setComp(value:Int){ev=value;engine.setExposure(value);refreshZoom();tell("EV  ${"%.1f".format(value*engine.exposureStep())}")}
    internal fun tell(value:String){
        if(!::message.isInitialized || isDestroyed)return
        message.isClickable=computationActive
        message.text=value;message.visibility=View.VISIBLE
        ui.removeCallbacks(hideMessage);ui.postDelayed(hideMessage,3200)
    }
    private val hideMessage=Runnable{message.visibility=View.GONE}
    private fun cameraStatus(s:String){
        android.util.Log.i("A55Lens",s)
        if (s == "Switching lenses") {
            desktop.stopLive()
            liveImage.visibility = View.GONE; liveTag.visibility = View.GONE
            stillOverlay.animate().cancel()
            texture.animate().cancel()
            texture.setRenderEffect(RenderEffect.createBlurEffect(dp(4).toFloat(),dp(4).toFloat(),Shader.TileMode.CLAMP))
            val scale=if(zoom>=2f) 1.07f else 1.035f
            texture.animate().scaleX(scale).scaleY(scale).setDuration(520).start()
            stillOverlay.alpha = 1f
            stillOverlay.visibility = View.VISIBLE
            ui.removeCallbacks(fade);ui.postDelayed(fade,1200)
            ready=false
            return
        }
        if(s.contains(" · ID ")){
            val physical=s.substringAfter(" · ID ").takeIf { it.isNotBlank() }
            if (physical!=null && displayedPhysicalId!=null && physical!=displayedPhysicalId && showLensFeedback && running)
                dialKey.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            displayedPhysicalId=physical
            showLensFeedback=false
            lensStatus=s;ready=true
            if(stillOverlay.visibility==View.VISIBLE){ui.removeCallbacks(fade);fade.run()}
            if(!engine.hasFlash()){torch=false;torchKey.active=false;engine.setTorch(false)}
            refreshZoom()
        }else tell(s)
    }
    private val timerCapture=Runnable { countdown=false;if(running && modal==null)capture(false) }
    private fun shoot(burst:Boolean=false){
        if(inVideo){videoShutter();return}
        if(countdown){countdown=false;ui.removeCallbacks(timerCapture);tell("Timer cancelled");return}
        val seconds=prefs.getInt("timer",0)
        if(seconds>0 && !burst){countdown=true;tell("Shutter in $seconds s");ui.postDelayed(timerCapture,seconds*1000L)}
        else capture(burst)
    }
    private fun capture(forceBurst:Boolean){
        if(!ready){tell("Waiting for camera");return}
        val recipe=recipe()
        val explicitBurst=forceBurst || mode=="Burst"
        val local=mode=="Photo" && !explicitBurst && recipe.mode!=PhotoMode.INSTANT && !development.busy && !computationPending
        val auto=prefs.getBoolean("autoDevelop",false) && (mode!="Photo" || recipe.mode==PhotoMode.DESKTOP_ULTRA)
        val shotMode=if(auto) prefs.getString("enhance","SIGNATURE") ?: "SIGNATURE" else "OFF"
        val shotModel=if(shotMode=="SIGNATURE") "auto" else prefs.getString("model","auto") ?: "auto"
        val style=prefs.getString("developStyle","signature") ?: "signature"
        val strength=prefs.getInt("developStrength",65)
        val raw=prefs.getBoolean("raw",false) && engine.hasRaw() && !explicitBurst
        val rawDesktop=raw && auto && prefs.getBoolean("sendDng",false)
        val m43=m43Enabled && !explicitBurst && mode!="Burst" && !m43Development.busy
        val shotM43Recipe=if(m43) m43Recipe() else null
        val shotDevelopmentEpoch=developmentEpoch
        val shake=if(gyroAt>0L && SystemClock.elapsedRealtimeNanos()-gyroAt<500_000_000L) gyroMotion else -1f
        val plan=if(local && !raw) ComputationalOptions(recipe.mode.name,recipe.hdr,recipe.night,shake) else null
        if (computationPending) { tell("Acquiring burst · tap to cancel");return }
        if(local) computationPending=true
        if(local || m43) cancelRequested=false
        shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        shutter.animate().scaleX(.88f).scaleY(.88f).setDuration(65).withEndAction{shutter.animate().scaleX(1f).scaleY(1f).setDuration(110).start()}.start()
        val started=SystemClock.elapsedRealtime()
        val count=if(explicitBurst || (auto && shotMode!="OFF" && !raw && prefs.getBoolean("fusion",true))) 3 else 1
        engine.capture(count,raw,prefs.getBoolean("captureSidecars",false),plan=plan,onReferenceSaved={ uri ->
            if(!isDestroyed) { remember(uri);if(plan!=null) tell("Original saved · acquiring burst · tap to cancel") }
        },developRaw=local && raw,onCaptureRejected={ failure ->
            if(local) computationPending=false
            if(!isDestroyed) { lastDevelopment=failure.message;tell(failure.message) }
        }) { bundle ->
            val acquisitionMs=SystemClock.elapsedRealtime()-started
            android.util.Log.i("A55Lens","Saved zoom=${bundle.zoom} id=${bundle.cameraId} crop=${bundle.crop} frames=${bundle.originals.size} elapsedMs=$acquisitionMs")
            if(local) computationPending=false
            remember(bundle.photo)
            val cancelled=bundle.captureCancelled || ((local || m43) &&
                (cancelRequested || developmentEpoch!=shotDevelopmentEpoch))
            if(!cancelled && auto && shotMode!="OFF" && prefs.getBoolean("autoDevelop",false)) {
                val dng=bundle.rawOriginal
                if(rawDesktop && dng!=null)
                    desktop.enqueue(listOf(dng),bundle.crop,"RAW","auto",recipe.profile.lowercase(java.util.Locale.ROOT).replace("luma ",""),
                        (recipe.strength*100).roundToInt(),bundle.captureId,bundle.photo)
                else desktop.enqueue(bundle.originals,bundle.crop,shotMode,shotModel,style,strength,bundle.captureId,bundle.photo)
            }
            val acquisition="Acquisition $acquisitionMs ms · ID ${bundle.cameraId} · ${bundle.zoom}×"
            lastDevelopment="$acquisition\n${bundle.captureDiagnostics}"
            val computationalStarted=local && !cancelled && development.start(bundle,recipe){ uri,report ->
                lastDevelopment="$acquisition\n$report"
                if(uri!=null) {
                    remember(uri,compare=bundle.photo)
                    tell(if(bundle.rawMosaic!=null) "RAW development saved" else "${recipe.profile} photograph saved")
                } else tell(report)
                if(shotM43Recipe!=null && !cancelled && !cancelRequested &&
                    developmentEpoch==shotDevelopmentEpoch && !isDestroyed)
                    startM43(bundle,uri ?: bundle.photo,shotM43Recipe)
            }
            if(computationalStarted) tell(if(m43) "Original saved · computational + M43 developing · tap to cancel"
                else "Original saved · developing · tap to cancel")
            else if(shotM43Recipe!=null && !cancelled && !isDestroyed) {
                startM43(bundle,bundle.photo,shotM43Recipe)
                tell("Original saved · developing M43 · tap to cancel")
            } else tell(when {
                cancelled -> "Development cancelled · original retained"
                raw && bundle.rawOriginal!=null -> "DNG and original JPEG saved"
                plan!=null && bundle.computationalFrames.isEmpty() -> "Original saved · single-frame fallback"
                bundle.originals.size>1 -> "Burst saved · ${bundle.originals.size} frames"
                else -> "Photo saved"
            })
        }
    }

    private fun startM43(bundle:CaptureBundle,source:Uri,recipe:M43Recipe) {
        val started=m43Development.start(bundle,recipe,sourceUri=source){ uri,report ->
            lastDevelopment=report
            if(uri!=null) {
                remember(uri,compare=source)
                tell("M43 ${recipe.style.label} photograph saved")
            } else tell(report)
        }
        if(!started) tell("M43 development busy · original retained")
    }
    private fun remember(uri:Uri,compare:Uri?=null){
        val edit=prefs.edit()
        if(compare!=null) edit.putString("compare:$uri",compare.toString())
        history.remove(uri)
        val index=if(compare==null) 0 else history.indexOf(compare).coerceAtLeast(0)
        history.add(index,uri)
        while(history.size>60) edit.remove("compare:${history.removeAt(history.lastIndex)}")
        edit.putString("history",history.joinToString("\n")).apply()
        latest=history.firstOrNull()
        if(latest==uri) thumbnail(uri)
        panels.historyChanged?.invoke(history.toList(),uri,compare)
    }
    private fun thumbnail(uri:Uri){
        Thread {
            val bm=runCatching{contentResolver.loadThumbnail(uri,Size(120,120),null)}.getOrNull()
            ui.post { if(!isDestroyed && latest==uri && bm!=null){thumb.setImageBitmap(bm);thumb.visibility=View.VISIBLE} }
        }.start()
    }
    private fun loadHistory(){
        prefs.getString("history","").orEmpty().lineSequence().filter{it.isNotBlank()}.forEach{history.add(Uri.parse(it))}
        latest=history.firstOrNull();latest?.let(::thumbnail)
    }
    private val tick=object:Runnable{
        override fun run(){
            if(!running)return
            val now=SystemClock.elapsedRealtime()
            scanFrame(now)
            if(modal==null && zoom>=NAVIGATION_ZOOM && now-navTime>=230){
                val overview = engine.navigationFrame()
                if (overview !== navFrame) { navFrame=overview;nav.setImageBitmap(overview) }
                val scale=engine.navigationCrop()
                if (overview != null) {
                    val fit = min(nav.width.toFloat()/overview.width,nav.height.toFloat()/overview.height)
                    val w=max(dp(3),(overview.width*fit/scale).roundToInt())
                    val h=max(dp(3),(overview.height*fit/scale).roundToInt())
                    if (navReticle.layoutParams.width!=w || navReticle.layoutParams.height!=h)
                        navReticle.layoutParams=FrameLayout.LayoutParams(w,h,Gravity.CENTER)
                }
                navTime=now
            }
            if(!scanning && !inVideo && modal==null && ready && previewConfiguration.mode==PreviewMode.OFF && desktop.paired && prefs.getBoolean("live",false)){
                desktop.live({engine.previewFrame(prefs.getInt("width",384))},prefs.getInt("quality",75),prefs.getInt("width",384)){bm->
                    if(!running || scanning || inVideo || modal!=null || !prefs.getBoolean("live",false))return@live
                    if(bm!=null){
                        val arrived=SystemClock.elapsedRealtime()
                        if(returnTime>0 && arrived>returnTime)returnFps=1000f/(arrived-returnTime)
                        returnTime=arrived
                        liveImage.setImageBitmap(bm);liveImage.visibility=View.VISIBLE;liveTag.visibility=View.VISIBLE
                    }else{liveImage.visibility=View.GONE;liveTag.visibility=View.GONE}
                }
            }
            if(now-returnTime>800 && liveImage.visibility==View.VISIBLE){liveImage.visibility=View.GONE;liveTag.visibility=View.GONE}
            if (recording) {
                val elapsed = ((if (videoPaused) pausedAt else now) - recordingSince - pausedTotal).coerceAtLeast(0L)/1000
                val value = "%02d:%02d".format(java.util.Locale.US,elapsed/60,elapsed%60)
                if (recordClock.text != value) recordClock.text=value
            }
            if (previewOverlay.visibility==View.VISIBLE && now-lastOverlayAt>=500) {
                previewOverlay.text = localPerformance()
                lastOverlayAt = now
            }
            ui.postDelayed(this,85)
        }
    }
    private fun localPerformance():String {
        val ai = engine.previewStats()
        val temperature = listOf("None","Light","Moderate","Severe","Critical","Emergency","Shutdown")
            .getOrElse(thermalStatus) { thermalStatus.toString() }
        return java.lang.String.format(java.util.Locale.US,
            "Camera %.1f FPS  ·  Render %.1f FPS\nAI %.1f FPS  ·  %.1f ms  ·  %d×%d\n%s · %s\nDrops ≈%d preview / %d AI skips\nID %s  ·  %.2f× digital  ·  %s",
            engine.nativeCameraFps(),engine.cameraFps(),ai.inferenceFps,ai.latencyMs,ai.width,ai.height,
            ai.model,ai.backend,engine.droppedPreviewFrames(),ai.skipped,engine.activeCameraId() ?: "—",engine.digitalCrop(),temperature)
    }
    internal fun performance()="$lensStatus\n${localPerformance()}\n${engine.gpuName()}\nCamera  ${"%.1f".format(engine.cameraFps())} fps\nAI preview  ${if(SystemClock.elapsedRealtime()-returnTime<1500)"%.1f".format(returnFps) else "0"} fps\n${desktop.liveStats}\n${desktop.jobStatus}"
    internal fun dismissPanel(){modal?.let{root.removeView(it)};modal=null;desktop.stopDiscovery()}
    internal fun present(v:View){
        dismissPanel();desktop.stopLive();liveImage.visibility=View.GONE;liveTag.visibility=View.GONE
        modal=v;root.addView(v,FrameLayout.LayoutParams(-1,-1));v.alpha=0f;v.animate().alpha(1f).setDuration(140).start()
    }
    override fun onBackPressed(){when{scanning->{scanning=false;tell("QR scan cancelled")};modal!=null->dismissPanel();showWheel->toggleWheel(false);else->super.onBackPressed()}}
    override fun onKeyDown(code:Int,event:KeyEvent):Boolean{
        if(modal==null && code in listOf(KeyEvent.KEYCODE_VOLUME_UP,KeyEvent.KEYCODE_VOLUME_DOWN,KeyEvent.KEYCODE_CAMERA)){
            if(event.repeatCount==0)shoot();return true
        }
        return super.onKeyDown(code,event)
    }
    override fun onResume(){
        super.onResume();running=true;refreshZoom();ui.post(tick)
        updateVideoSettings()
        thermalListener.onThermalStatusChanged(power.currentThermalStatus)
        power.addThermalStatusListener(mainExecutor,thermalListener)
        sensorManager.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(gyroListener,it,android.hardware.SensorManager.SENSOR_DELAY_UI)
        }
        if(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)engine.start()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA),7)
    }
    override fun onRequestPermissionsResult(code:Int,permissions:Array<String>,grants:IntArray){
        super.onRequestPermissionsResult(code,permissions,grants)
        if (code==8) {
            if (grants.firstOrNull()==PackageManager.PERMISSION_GRANTED && running && inVideo) videoShutter()
            else if (grants.firstOrNull()!=PackageManager.PERMISSION_GRANTED) tell("Allow microphone or turn off video sound")
            return
        }
        if(code==7 && grants.firstOrNull()==PackageManager.PERMISSION_GRANTED && running)engine.start()
        else if(code==7)tell("Enable Camera permission in Android Settings to use the viewfinder")
    }
    override fun onSaveInstanceState(out:Bundle){super.onSaveInstanceState(out);out.putFloat("zoom",zoom);out.putString("mode",mode)}
    override fun onPause(){
        ui.removeCallbacks(fade)
        texture.animate().cancel()
        texture.setRenderEffect(null)
        texture.scaleX=1f
        texture.scaleY=1f
        stillOverlay.visibility=View.GONE
        pinch.reset()
        touchingZoom=false
        showWheel=false
        ui.removeCallbacks(dismissWheel)
        root.removeCallbacks(submitZoom)
        zoomRequestPending=false
        reveal.clear()
        displayedPhysicalId=null
        lensStatus=""
        showLensFeedback=false
        scanning = false
        sensorManager.unregisterListener(gravityListener)
        sensorManager.unregisterListener(gyroListener);gyroAt=0L;gyroMotion=-1f
        computationPending=false
        power.removeThermalStatusListener(thermalListener)
        running=false;ready=false;countdown=false;ui.removeCallbacks(timerCapture);ui.removeCallbacks(tick)
        desktop.stopLive();liveImage.visibility=View.GONE;liveTag.visibility=View.GONE;engine.stop();super.onPause()
    }
    override fun onDestroy(){ui.removeCallbacksAndMessages(null);qrWorker.shutdown();development.close();m43Development.close();engine.release();desktop.close();super.onDestroy()}
}
