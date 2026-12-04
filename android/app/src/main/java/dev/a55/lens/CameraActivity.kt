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
    internal lateinit var panels: Panels
    private val ui = Handler(Looper.getMainLooper())
    private var running = false
    private var ready = false
    private var captureTime = 0L
    private var showWheel = false
    private var lensStatus = ""
    internal var zoom = 1f
        private set
    private var mode = "Photo"
    private val modes = listOf("Pro","Photo","Burst")
    private var torch = false
    internal var ev = 0
    internal var iso: Int? = null
    internal var exposureNs: Long? = null
    internal var focusDistance: Float? = null
    internal var wb = 1
    private var countdown = false
    private var shotMode = "OFF"
    private var shotModel = "auto"
    internal var latest: Uri? = null
    private val history = mutableListOf<Uri>()
    private var lastHaptic = 1f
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
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes=window.attributes.apply { layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        root=FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior=WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        finder=FrameLayout(this)
        root.addView(finder)
        texture=TextureView(this);finder.addView(texture)
        liveImage=imageLayer();finder.addView(liveImage)
        stillOverlay=imageLayer();finder.addView(stillOverlay)
        marks=FinderOverlay(this);finder.addView(marks)
        navBox=FrameLayout(this).apply { background=shape(0x99000000.toInt(),4,0x88ffffff.toInt());setPadding(dp(2),dp(2),dp(2),dp(2));visibility=View.GONE }
        nav=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER }
        navBox.addView(nav)
        navReticle=View(this).apply { background=shape(Color.TRANSPARENT,0,GOLD) }
        navBox.addView(navReticle,FrameLayout.LayoutParams(dp(12),dp(12),Gravity.CENTER))
        finder.addView(navBox,FrameLayout.LayoutParams(dp(82),dp(108),Gravity.TOP or Gravity.END).apply { rightMargin=dp(12);topMargin=dp(12) })
        liveTag=label("AI preview",11,GOLD).apply { background=shape(0xb51b1b1b.toInt(),12);visibility=View.GONE }
        finder.addView(liveTag,FrameLayout.LayoutParams(dp(90),dp(24),Gravity.TOP or Gravity.START).apply { leftMargin=dp(12);topMargin=dp(12) })
        readout=label("",11).apply { setShadowLayer(dp(2).toFloat(),0f,1f,Color.BLACK) }
        root.addView(readout)
        message=label("",12).apply {setPadding(dp(10),0,dp(10),0);background=shape(0xbe151515.toInt(),15);visibility=View.GONE;maxLines=2}
        root.addView(message)
        engine=CameraEngine(this,texture,::cameraStatus,::captured)
        desktop=Desktop(this,{ tell(it) },::remember)
        panels=Panels(this)
        toolbar=LinearLayout(this).apply { gravity=Gravity.CENTER }
        root.addView(toolbar)
        fun top(v:View){toolbar.addView(v,LinearLayout.LayoutParams(0,-1,1f))}
        torchKey=icon("Torch") {
            if(engine.hasFlash()){torch=!torch;engine.setTorch(torch);torchKey.active=torch}
            else tell("Torch unavailable on this lens")
        };top(torchKey)
        timerKey=icon("Timer") {
            val t=when(prefs.getInt("timer",0)){0->3;3->10;else->0}
            prefs.edit().putInt("timer",t).apply();timerKey.active=t!=0;tell(if(t==0)"Timer off" else "$t s timer")
        };top(timerKey)
        gridKey=icon("Grid") {marks.grid=!marks.grid;gridKey.active=marks.grid;prefs.edit().putBoolean("grid",marks.grid).apply()};top(gridKey)
        aiKey=label("AI",16).apply { contentDescription="Enhancement mode";setOnClickListener{panels.enhancement()} };top(aiKey)
        top(icon("Settings"){panels.settings()})
        presets=LinearLayout(this).apply {gravity=Gravity.CENTER;background=shape(0x90101113.toInt(),24)}
        root.addView(presets)
        dial=Wheel(this,::changeZoom).apply {visibility=View.GONE;contentDescription="Radial zoom wheel"};root.addView(dial)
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
        zoom=state?.getFloat("zoom",1f) ?: 1f;engine.setZoom(zoom)
        mode=state?.getString("mode") ?: "Photo"
        loadHistory(); installGestures()
        marks.grid=prefs.getBoolean("grid",false);gridKey.active=marks.grid
        timerKey.active=prefs.getInt("timer",0)!=0
        updateControls()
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
            fw=min(w,(room*.75f).roundToInt());fh=fw*4/3;fx=(w-fw)/2;fy=top+(room-fh)/2
            controlsCenter=w/2;controlsY=h-dp(58)
            place(toolbar,dp(10),insetTop,w-dp(20),dp(42))
            place(carousel,0,h-dp(139),w,dp(42))
            place(album,w/2-dp(117),controlsY-dp(25),dp(50),dp(50))
            place(dialKey,w/2+dp(66),controlsY-dp(25),dp(50),dp(50))
        }else{
            val controlsX=right-dp(94)
            fh=min(h,(controlsX-left)*3/4);fw=fh*4/3;fx=left+(controlsX-left-fw)/2;fy=(h-fh)/2
            controlsCenter=right-dp(52);controlsY=h/2
            place(toolbar,fx+dp(5),max(fy,insetTop),fw-dp(10),dp(38))
            place(carousel,fx,h-dp(39),fw,dp(38))
            place(album,controlsCenter-dp(25),h-dp(75),dp(50),dp(50))
            place(dialKey,controlsCenter-dp(25),dp(23),dp(50),dp(50))
        }
        place(finder,fx,fy,fw,fh)
        place(shutter,controlsCenter-dp(40),controlsY-dp(40),dp(80),dp(80))
        val stripY=fy+fh-dp(if(landscape)90 else 54)
        val stripWidth=min(fw-dp(20),dp(245))
        place(presets,fx+(fw-stripWidth)/2,stripY,stripWidth,dp(38))
        place(readout,fx,stripY-dp(25),fw,dp(20))
        place(pro,fx+(fw-min(fw,dp(260)))/2,stripY-dp(69),min(fw,dp(260)),dp(36))
        place(dial,fx,stripY-dp(84),fw,dp(84))
        place(message,fx+dp(12),fy+dp(if(landscape)50 else 10),fw-dp(24),dp(38))
        val navLp=navBox.layoutParams as FrameLayout.LayoutParams
        navLp.width=dp(if(landscape)100 else 78);navLp.height=dp(if(landscape)75 else 104);navLp.topMargin=dp(if(landscape)48 else 12);navBox.layoutParams=navLp
    }
    private fun installGestures(){
        val scale=ScaleGestureDetector(this,object:ScaleGestureDetector.SimpleOnScaleGestureListener(){
            override fun onScale(d:ScaleGestureDetector):Boolean{changeZoom(zoom*d.scaleFactor);return true}
        })
        var sx=0f;var sy=0f;var startEv=0;var multi=false
        marks.setOnTouchListener { v,e ->
            scale.onTouchEvent(e)
            when(e.actionMasked){
                MotionEvent.ACTION_DOWN->{sx=e.x;sy=e.y;multi=false;startEv=ev}
                MotionEvent.ACTION_POINTER_DOWN->multi=true
                MotionEvent.ACTION_MOVE->if(!multi && abs(e.y-sy)>dp(17) && abs(e.y-sy)>abs(e.x-sx)){
                    val range=engine.exposureRange();val value=(startEv+((sy-e.y)/dp(32)).roundToInt()).coerceIn(range)
                    if(value!=ev)setComp(value)
                }
                MotionEvent.ACTION_UP->if(!multi){
                    if(abs(e.x-sx)>dp(65) && abs(e.x-sx)>abs(e.y-sy))selectMode((modes.indexOf(mode)+(if(e.x<sx)1 else -1)).coerceIn(modes.indices))
                    else if(abs(e.x-sx)+abs(e.y-sy)<dp(15)){
                        toggleWheel(false);engine.focus(e.x/v.width,e.y/v.height);marks.mark(e.x,e.y);v.performClick()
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

    private fun selectMode(i:Int){
        mode=modes[i]
        if(mode!="Pro"){iso=null;exposureNs=null;wb=1;focusDistance=null;engine.setManual(null,null);engine.setWhiteBalance(1);engine.setFocusDistance(null)}
        updateControls()
    }
    internal fun updateControls(){
        aiKey.setTextColor(if(prefs.getString("enhance","OFF")=="OFF") Color.WHITE else GOLD)
        carousel.removeAllViews()
        for((i,m) in modes.withIndex()){
            val item=label(m,15,if(m==mode) GOLD else 0xffd0d0d0.toInt())
            item.typeface=Typeface.create(if(m==mode)"sans-serif-medium" else "sans-serif",0)
            item.setOnClickListener{selectMode(i)}
            carousel.addView(item,LinearLayout.LayoutParams(dp(70),-1))
        }
        refreshZoom()
    }
    private fun refreshZoom(){
        val selected=stops.minBy{abs(ln(it/zoom))}
        val choices=if(zoom>=15f)stops.sliceArray(4..8) else stops.sliceArray(0..4)
        presets.removeAllViews()
        for(z in choices){
            val current=z==selected
            val v=label(if(current)"${zoomText(zoom)}×" else zoomText(z),if(current)15 else 13,if(current)GOLD else Color.WHITE)
            v.contentDescription="Zoom ${zoomText(z)}x";v.background=if(current)shape(0xb6454546.toInt(),20) else null
            v.setOnClickListener{if(z==zoom)toggleWheel(!showWheel) else changeZoom(z)}
            v.setOnLongClickListener{toggleWheel(true);true}
            presets.addView(v,LinearLayout.LayoutParams(0,dp(32),if(current)1.3f else 1f))
        }
        readout.text="${engine.fieldEquivalentMm().roundToInt()} mm equiv."
        readout.visibility=if(zoom==1f && !showWheel && mode!="Pro")View.GONE else View.VISIBLE
        dial.zoom=zoom;pro.visibility=if(mode=="Pro" && !showWheel)View.VISIBLE else View.GONE
        exposureButton.text="  EV  ${"%.1f".format(ev*engine.exposureStep())}  "
        navBox.visibility=if(zoom>=10f)View.VISIBLE else View.GONE
        dialKey.active=showWheel
    }
    private fun changeZoom(value:Float){
        val next=value.coerceIn(.6f,100f)
        if(usesUltrawide(zoom)!=usesUltrawide(next)){
            desktop.stopLive();liveImage.visibility=View.GONE;liveTag.visibility=View.GONE
            stillOverlay.animate().cancel();stillOverlay.setImageBitmap(engine.previewFrame(384))
            stillOverlay.alpha=1f;stillOverlay.visibility=View.VISIBLE
            ui.removeCallbacks(fade);ui.postDelayed(fade,1200);ready=false
        }
        val closest=stops.minBy{abs(ln(it/next))}
        if(closest!=lastHaptic && (abs(ln(closest/next))<.035 || (closest-zoom)*(closest-next)<=0)){
            presets.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);lastHaptic=closest
        }
        zoom=next;engine.setZoom(zoom);refreshZoom()
    }
    private val fade=Runnable { stillOverlay.animate().alpha(0f).setDuration(180).withEndAction{stillOverlay.visibility=View.GONE;stillOverlay.setImageDrawable(null)}.start() }
    private fun toggleWheel(show:Boolean){showWheel=show;dial.visibility=if(show)View.VISIBLE else View.GONE;refreshZoom()}
    internal fun setComp(value:Int){ev=value;engine.setExposure(value);refreshZoom();tell("EV  ${"%.1f".format(value*engine.exposureStep())}")}
    internal fun tell(value:String){
        if(!::message.isInitialized || isDestroyed)return
        message.text=value;message.visibility=View.VISIBLE
        ui.removeCallbacks(hideMessage);ui.postDelayed(hideMessage,3200)
    }
    private val hideMessage=Runnable{message.visibility=View.GONE}
    private fun cameraStatus(s:String){
        android.util.Log.i("A55Lens",s)
        if(s.contains(" · ID ")){
            lensStatus=s;ready=true
            if(stillOverlay.visibility==View.VISIBLE){ui.removeCallbacks(fade);ui.postDelayed(fade,100)}
            if(!engine.hasFlash()){torch=false;torchKey.active=false}
            refreshZoom()
        }else tell(s)
    }
    private val timerCapture=Runnable { countdown=false;if(running && modal==null)capture(false) }
    private fun shoot(burst:Boolean=false){
        if(countdown){countdown=false;ui.removeCallbacks(timerCapture);tell("Timer cancelled");return}
        val seconds=prefs.getInt("timer",0)
        if(seconds>0 && !burst){countdown=true;tell("Shutter in $seconds s");ui.postDelayed(timerCapture,seconds*1000L)}
        else capture(burst)
    }
    private fun capture(forceBurst:Boolean){
        if(!ready){tell("Waiting for camera");return}
        shotMode=prefs.getString("enhance","OFF")!!;shotModel=prefs.getString("model","auto")!!
        captureTime=SystemClock.elapsedRealtime()
        val wantBurst=forceBurst || mode=="Burst" || (desktop.paired && shotMode!="OFF" && prefs.getBoolean("fusion",true))
        val raw=prefs.getBoolean("raw",false) && engine.hasRaw() && !wantBurst
        shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        shutter.animate().scaleX(.88f).scaleY(.88f).setDuration(65).withEndAction{shutter.animate().scaleX(1f).scaleY(1f).setDuration(110).start()}.start()
        engine.capture(if(wantBurst)3 else 1,raw)
    }
    private fun captured(bundle:CaptureBundle){
        val ms=SystemClock.elapsedRealtime()-captureTime
        android.util.Log.i("A55Lens","Saved zoom=${bundle.zoom} id=${bundle.cameraId} crop=${bundle.crop} frames=${bundle.originals.size} elapsedMs=$ms")
        remember(bundle.photo)
        if(shotMode!="OFF")desktop.enqueue(bundle.originals,bundle.crop,shotMode,shotModel)
        else tell(if(bundle.originals.size>1)"Burst saved · ${bundle.originals.size} frames" else "Photo saved")
    }
    private fun remember(uri:Uri){
        history.remove(uri);history.add(0,uri);while(history.size>60)history.removeAt(history.lastIndex)
        prefs.edit().putString("history",history.joinToString("\n")).apply();latest=uri;thumbnail(uri)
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
            if(modal==null && zoom>=10f && now-navTime>=230){
                engine.navigationFrame()?.let{nav.setImageBitmap(it)}
                // Reticle follows the center crop within the native lens image.
                val scale=max(1f,zoom)
                navReticle.layoutParams=FrameLayout.LayoutParams(max(dp(3),(nav.width/scale).toInt()),max(dp(3),(nav.height/scale).toInt()),Gravity.CENTER)
                navTime=now
            }
            if(modal==null && ready && desktop.paired && prefs.getBoolean("live",false)){
                desktop.live({engine.previewFrame(prefs.getInt("width",384))},prefs.getInt("quality",75),prefs.getInt("width",384)){bm->
                    if(!running || modal!=null || !prefs.getBoolean("live",false))return@live
                    if(bm!=null){
                        val arrived=SystemClock.elapsedRealtime()
                        if(returnTime>0 && arrived>returnTime)returnFps=1000f/(arrived-returnTime)
                        returnTime=arrived
                        liveImage.setImageBitmap(bm);liveImage.visibility=View.VISIBLE;liveTag.visibility=View.VISIBLE
                    }else{liveImage.visibility=View.GONE;liveTag.visibility=View.GONE}
                }
            }
            if(now-returnTime>800 && liveImage.visibility==View.VISIBLE){liveImage.visibility=View.GONE;liveTag.visibility=View.GONE}
            ui.postDelayed(this,85)
        }
    }
    internal fun performance()="$lensStatus\nCamera  ${"%.1f".format(engine.cameraFps())} fps\nAI preview  ${if(SystemClock.elapsedRealtime()-returnTime<1500)"%.1f".format(returnFps) else "0"} fps\n${desktop.liveStats}\n${desktop.jobStatus}"
    internal fun dismissPanel(){modal?.let{root.removeView(it)};modal=null;desktop.stopDiscovery()}
    internal fun present(v:View){
        dismissPanel();desktop.stopLive();liveImage.visibility=View.GONE;liveTag.visibility=View.GONE
        modal=v;root.addView(v,FrameLayout.LayoutParams(-1,-1));v.alpha=0f;v.animate().alpha(1f).setDuration(140).start()
    }
    override fun onBackPressed(){when{modal!=null->dismissPanel();showWheel->toggleWheel(false);else->super.onBackPressed()}}
    override fun onKeyDown(code:Int,event:KeyEvent):Boolean{
        if(modal==null && code in listOf(KeyEvent.KEYCODE_VOLUME_UP,KeyEvent.KEYCODE_VOLUME_DOWN,KeyEvent.KEYCODE_CAMERA)){
            if(event.repeatCount==0)shoot();return true
        }
        return super.onKeyDown(code,event)
    }
    override fun onResume(){
        super.onResume();running=true;ui.post(tick)
        if(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)engine.start()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA),7)
    }
    override fun onRequestPermissionsResult(code:Int,permissions:Array<String>,grants:IntArray){
        super.onRequestPermissionsResult(code,permissions,grants)
        if(code==7 && grants.firstOrNull()==PackageManager.PERMISSION_GRANTED && running)engine.start()
        else if(code==7)tell("Enable Camera permission in Android Settings to use the viewfinder")
    }
    override fun onSaveInstanceState(out:Bundle){super.onSaveInstanceState(out);out.putFloat("zoom",zoom);out.putString("mode",mode)}
    override fun onPause(){
        running=false;ready=false;countdown=false;ui.removeCallbacks(timerCapture);ui.removeCallbacks(tick)
        desktop.stopLive();liveImage.visibility=View.GONE;liveTag.visibility=View.GONE;engine.stop();super.onPause()
    }
    override fun onDestroy(){ui.removeCallbacksAndMessages(null);engine.release();desktop.close();super.onDestroy()}
}
