package dev.a55.lens

import android.content.Intent
import android.graphics.Color
import android.hardware.camera2.CaptureRequest as R
import android.net.Uri
import android.text.InputType
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.*
import luma.m43.M43Adjustments
import luma.m43.M43ProfileRegistry
import luma.m43.M43Style
import kotlin.math.*

internal class Panels(private val a:CameraActivity) {
    var historyChanged:((List<Uri>,Uri,Uri?)->Unit)?=null
        private set
    private val sub=0xffaaaaad.toInt()
    private val bg=0xff111113.toInt()
    private val prefs get()=a.prefs
    private fun d(n:Int)=a.dp(n)
    private fun page(title:String, parent:(()->Unit)?=null, build:(LinearLayout)->Unit):LinearLayout {
        val frame=LinearLayout(a).apply {
            orientation=LinearLayout.VERTICAL;setBackgroundColor(bg);isClickable=true;isFocusable=true
            val cut=a.root.rootWindowInsets?.displayCutout
            setPadding(max(d(8),cut?.safeInsetLeft ?: 0),max(d(12),cut?.safeInsetTop ?: 0),max(d(8),cut?.safeInsetRight ?: 0),d(12))
        }
        val head=LinearLayout(a).apply{gravity=Gravity.CENTER_VERTICAL}
        head.addView(Icon(a,"Back").apply{contentDescription="Back";setOnClickListener{if(parent==null)a.dismissPanel() else parent()}},d(48),d(48))
        head.addView(a.label(title,23).apply {gravity=Gravity.START or Gravity.CENTER_VERTICAL},-2,d(48))
        frame.addView(head,-1,d(58))
        val scroll=ScrollView(a).apply { isVerticalScrollBarEnabled=false }
        val body=LinearLayout(a).apply {orientation=LinearLayout.VERTICAL;setPadding(d(12),d(4),d(12),d(22))}
        scroll.addView(body);frame.addView(scroll,-1,-1)
        build(body);a.present(frame)
        return frame
    }
    private fun section(body:LinearLayout,text:String){
        body.addView(a.label(text,12,sub).apply {gravity=Gravity.START or Gravity.BOTTOM;setPadding(d(8),0,0,d(7))},-1,d(39))
    }
    private fun row(body:LinearLayout,title:String,value:String="",action:(()->Unit)?=null):TextView{
        val line=LinearLayout(a).apply{
            setPadding(d(15),d(9),d(13),d(9));gravity=Gravity.CENTER_VERTICAL
            background=a.shape(0xff202023.toInt(),12)
            if(action!=null){isFocusable=true;setOnClickListener{action()}}
        }
        line.addView(a.label(title,15).apply {gravity=Gravity.START or Gravity.CENTER_VERTICAL},LinearLayout.LayoutParams(0,-2,1f))
        val detail=a.label(value,13,if(value=="On")GOLD else sub).apply {gravity=Gravity.END or Gravity.CENTER_VERTICAL;maxWidth=d(160)}
        line.addView(detail,-2,-2)
        body.addView(line,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=d(3)});line.minimumHeight=d(49)
        return detail
    }
    private fun paragraph(body:LinearLayout,text:String){
        body.addView(a.label(text,13,sub).apply {gravity=Gravity.START;setPadding(d(8),d(9),d(8),d(12));setLineSpacing(d(2).toFloat(),1f)},-1,-2)
    }
    fun settings(){page("Camera settings"){body->
        section(body,"Capture")
        row(body,"M43 Photo Style",if(a.m43Enabled) a.m43Style.label else "Off"){m43Settings()}
        row(body,"Computational photography",a.recipe().mode.title){photoSettings()}
        row(body,"Enhancement",prefs.getString("enhance","OFF")!!){enhancement()}
        row(body,"Multi-frame enhancement",onOff(prefs.getBoolean("fusion",true))){toggle("fusion",true);settings()}
        val raw=a.engine.hasRaw()
        row(body,"RAW + JPEG",if(raw)onOff(prefs.getBoolean("raw",false)) else "Unavailable on this lens"){
            if(raw){toggle("raw",false);a.configureAcquisition();settings()}else Toast.makeText(a,"Camera2 does not advertise RAW_SENSOR on this lens",Toast.LENGTH_SHORT).show()
        }
        section(body,"Viewfinder")
        row(body,"On-device AI preview",prefs.getString("localPreview","OFF")!!){localPreview(::settings)}
        row(body,"Performance overlay",onOff(prefs.getBoolean("previewOverlay",false))){
            toggle("previewOverlay",false);a.applyPreviewSettings();settings()
        }
        row(body,"Capture metadata sidecars",onOff(prefs.getBoolean("captureSidecars",false))){
            toggle("captureSidecars",false);settings()
        }
        row(body,"Video settings","›"){videoSettings(::settings)}
        section(body,"Desktop processing")
        row(body,"Paired desktop",if(a.desktop.paired)a.desktop.address else "Pair device"){pairing()}
        if (a.desktop.paired) row(body,"Away address",a.desktop.awayAddress.ifBlank { "Set address" }){awayAddress()}
        row(body,"Processing queue","${a.desktop.queued}"){queue()}
        row(body,"Desktop live preview",onOff(prefs.getBoolean("live",false))){if(!a.desktop.paired)pairing() else {toggle("live",false);settings()}}
        row(body,"Preview resolution","${prefs.getInt("width",384)} px"){choice("Preview width",listOf(256,384,512,640).map{"$it px"},listOf(256,384,512,640).indexOf(prefs.getInt("width",384)),::settings){i->prefs.edit().putInt("width",listOf(256,384,512,640)[i]).apply();settings()}}
        row(body,"Preview JPEG quality","${prefs.getInt("quality",75)}"){choice("Preview JPEG quality",listOf("55","75","90"),listOf(55,75,90).indexOf(prefs.getInt("quality",75)),::settings){i->prefs.edit().putInt("quality",listOf(55,75,90)[i]).apply();settings()}}
        section(body,"Camera information")
        row(body,"Camera diagnostics","›"){diagnostics()}
    }}
    private fun onOff(value:Boolean)=if(value)"On" else "Off"

    private fun m43Settings() {
        page("M43 Photo Style",::settings){body->
            row(body,"M43 rendering",onOff(a.m43Enabled)){a.setM43Enabled(!a.m43Enabled);m43Settings()}
            paragraph(body,"G7-inspired profiles for the viewfinder and full-resolution stills. The camera's JPEG/YUV output is adapted in display-referred space; this is not a Panasonic RAW conversion.")
            section(body,"Still styles")
            for(style in M43Style.entries.filter { it.stillAvailableOnG7 }) {
                row(body,style.label,if(a.m43Style==style)"●" else "") {
                    a.setM43Style(style);m43Settings()
                }
            }
            section(body,"Video-only on G7")
            for(style in M43Style.entries.filter { it.videoOnlyOnG7 }) {
                row(body,style.label,if(a.m43Style==style)"●" else "Video") {
                    a.setM43Style(style);m43Settings()
                }
            }
            section(body,"Strength")
            val level=row(body,"Profile strength","${(a.m43Strength*100).roundToInt()}%")
            body.addView(SeekBar(a).apply {
                max=100;progress=(a.m43Strength*100).roundToInt();contentDescription="M43 profile strength"
                progressTintList=android.content.res.ColorStateList.valueOf(GOLD)
                thumbTintList=android.content.res.ColorStateList.valueOf(GOLD)
                setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(bar:SeekBar){}
                    override fun onProgressChanged(bar:SeekBar,n:Int,user:Boolean){
                        level.text="$n%"
                        if(user)a.setM43Strength(n/100f)
                    }
                    override fun onStopTrackingTouch(bar:SeekBar){a.setM43Strength(bar.progress/100f)}
                })
            },-1,d(42))
            row(body,"Adjustments","›"){m43Adjustments(::m43Settings)}
            row(body,"Reset adjustments"){a.resetM43Adjustments();m43Settings()}
            paragraph(body,"Profile ${M43ProfileRegistry.VERSION}. ${M43ProfileRegistry.APPROXIMATION_PROVENANCE}. Originals are always retained; M43 renders are saved separately and tagged to prevent double development.")
        }
    }

    private fun m43Adjustments(back:()->Unit) {
        page("M43 adjustments",back){body->
            val start=a.m43Adjustments
            fun update(value:M43Adjustments){a.setM43Adjustments(value)}
            adjustmentRow(body,"Contrast",start.contrast){update(a.m43Adjustments.copy(contrast=it))}
            adjustmentRow(body,"Saturation",start.saturation){update(a.m43Adjustments.copy(saturation=it))}
            adjustmentRow(body,"Sharpness",start.sharpness){update(a.m43Adjustments.copy(sharpness=it))}
            adjustmentRow(body,"Noise reduction",start.noiseReduction){update(a.m43Adjustments.copy(noiseReduction=it))}
            adjustmentRow(body,"Highlights",start.highlights){update(a.m43Adjustments.copy(highlights=it))}
            adjustmentRow(body,"Shadows",start.shadows){update(a.m43Adjustments.copy(shadows=it))}
            adjustmentRow(body,"Temperature",start.temperature){update(a.m43Adjustments.copy(temperature=it))}
            adjustmentRow(body,"Tint",start.tint){update(a.m43Adjustments.copy(tint=it))}
            paragraph(body,"Negative values lower the control, positive values raise it. Strength and adjustments are non-destructive recipe metadata.")
        }
    }

    private fun adjustmentRow(body:LinearLayout,title:String,value:Float,changed:(Float)->Unit) {
        val detail=row(body,title,"${(value*100).roundToInt()}")
        body.addView(SeekBar(a).apply {
            max=200;progress=((value+1f)*100).roundToInt();contentDescription="M43 $title"
            progressTintList=android.content.res.ColorStateList.valueOf(GOLD)
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar:SeekBar){}
                override fun onProgressChanged(bar:SeekBar,n:Int,user:Boolean){
                    detail.text="${n-100}"
                }
                override fun onStopTrackingTouch(bar:SeekBar){changed((bar.progress-100)/100f)}
            })
        },-1,d(42))
    }
    private fun toggle(key:String,default:Boolean){prefs.edit().putBoolean(key,!prefs.getBoolean(key,default)).apply()}
    private fun choice(title:String,names:List<String>,selected:Int,back:(()->Unit)?,action:(Int)->Unit){
        page(title,back){body->names.forEachIndexed{i,name->row(body,name,if(i==selected)"●" else "",{action(i)})}}
    }
    private fun photoSettings() {
        page("Computational photography",::settings){body->
            val recipe=a.recipe()
            row(body,"Processing mode",recipe.mode.title) {
                val modes=PhotoMode.entries
                choice("Processing mode",modes.map { it.title },modes.indexOf(recipe.mode),::photoSettings){ i ->
                    prefs.edit().putString("photoMode",modes[i].name).apply()
                    a.configureAcquisition()
                    photoSettings()
                }
            }
            paragraph(body,when(recipe.mode) {
                PhotoMode.INSTANT -> "One full-resolution capture. Use Instant for fast action."
                PhotoMode.SMART -> "Adapts the burst to movement, available light and camera support."
                PhotoMode.MAXIMUM -> "Allows a longer burst when the camera and subject are steady."
                PhotoMode.DESKTOP_ULTRA -> "Keeps a local photograph. Enable desktop development to send originals to your paired computer."
            })
            if(recipe.mode!=PhotoMode.INSTANT) {
                val profiles=listOf("Neutral","Natural","Luma Signature","Vivid")
                row(body,"Local rendering",recipe.profile){
                    choice("Local rendering",profiles,profiles.indexOf(recipe.profile),::photoSettings){i->
                        prefs.edit().putString("photoProfile",profiles[i]).apply();photoSettings()
                    }
                }
                val level=row(body,"Rendering strength","${(100*recipe.strength).roundToInt()}%")
                body.addView(SeekBar(a).apply {
                    max=100;progress=(100*recipe.strength).roundToInt();contentDescription="Local rendering strength"
                    progressTintList=android.content.res.ColorStateList.valueOf(GOLD)
                    setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar:SeekBar,n:Int,user:Boolean){level.text="$n%"}
                        override fun onStartTrackingTouch(bar:SeekBar){}
                        override fun onStopTrackingTouch(bar:SeekBar){prefs.edit().putInt("photoStrength",bar.progress).apply()}
                    })
                },-1,d(42))
                row(body,"Adaptive HDR",onOff(recipe.hdr)){toggle("photoHdr",true);photoSettings()}
                row(body,"Handheld night capture",onOff(recipe.night)){toggle("photoNight",false);photoSettings()}
                if(recipe.mode!=PhotoMode.SMART) row(body,"Experimental multi-frame resolution",onOff(recipe.reconstruction)){
                    toggle("photoReconstruct",false);photoSettings()
                }
            }
            if(recipe.mode==PhotoMode.DESKTOP_ULTRA) {
                row(body,"Automatically send originals",onOff(prefs.getBoolean("autoDevelop",false))){
                    val enable=!prefs.getBoolean("autoDevelop",false)
                    val edit=prefs.edit().putBoolean("autoDevelop",enable)
                    if(enable && prefs.getString("enhance","OFF")=="OFF") edit.putString("enhance","SIGNATURE")
                    edit.apply();photoSettings()
                }
                row(body,"Desktop development",prefs.getString("enhance","OFF") ?: "OFF"){enhancement()}
                if(a.engine.hasRaw()) row(body,"Send DNG when RAW is enabled",onOff(prefs.getBoolean("sendDng",false))){
                    toggle("sendDng",false);photoSettings()
                }
            }
            if(a.computationActive) row(body,"Cancel current development"){a.cancelDevelopment();a.dismissPanel()}
        }
    }

    fun videoSettings(back:(()->Unit)?=null): LinearLayout = page("Video settings",back) { body ->
        val options = a.videoOptions()
        val editing = !a.videoBusy
        section(body,"Recording")
        row(body,"Resolution","${options.resolution}p",if (editing) ({
            val resolutions=listOf(720,1080)
            choice("Video resolution",resolutions.map{"${it}p"},resolutions.indexOf(options.resolution),
                {videoSettings(back)}) { index ->
                prefs.edit().putInt("videoResolution",resolutions[index]).apply()
                a.updateVideoSettings()
                videoSettings(back)
            }
        }) else null)
        row(body,"Frame rate","${options.fps} fps",if (editing) ({
            val rates=listOf(24,30)
            choice("Video frame rate",rates.map{"$it fps"},rates.indexOf(options.fps),{videoSettings(back)}) { index ->
                prefs.edit().putInt("videoFps",rates[index]).apply()
                a.updateVideoSettings()
                videoSettings(back)
            }
        }) else null)
        row(body,"Microphone",onOff(options.sound),if (editing) ({
            toggle("videoMic",true)
            videoSettings(back)
        }) else null)
        section(body,"Monitoring")
        row(body,"Zebras",if(options.zebra==0) "Off" else "${options.zebra}%"){
            val levels=listOf(0,70,80,90,95,100)
            choice("Zebra threshold",levels.map{if(it==0)"Off" else "$it%"},levels.indexOf(options.zebra),
                {videoSettings(back)}) { index ->
                prefs.edit().putInt("videoZebra",levels[index]).apply()
                a.updateVideoSettings()
                videoSettings(back)
            }
        }
        row(body,"False color",onOff(options.falseColor)){
            toggle("videoFalseColor",false);a.updateVideoSettings();videoSettings(back)
        }
        row(body,"Horizon lock",onOff(options.horizon)){
            toggle("videoHorizon",false);a.updateVideoSettings();videoSettings(back)
        }
        if (options.horizon && a.engine.supportsHorizonShutter()) {
            val speeds=listOf(0,125,250,500)
            val labels=speeds.map { if(it==0) "Auto" else "1/$it s" }
            val index=speeds.indexOf(options.shutterDenominator).coerceAtLeast(0)
            row(body,"Horizon shutter",labels[index]) {
                choice("Longest exposure",labels,index,{videoSettings(back)}) { selected ->
                    prefs.edit().putInt("horizonShutter",speeds[selected]).apply()
                    a.updateVideoSettings()
                    videoSettings(back)
                }
            }
            paragraph(body,"ISO adjusts automatically. Try 1/500 s in sunlight, 1/250 s for action or 1/125 s indoors. Use Auto in low light or if lights flicker.")
        }
        row(body,"Landscape lock",onOff(options.landscape),if (editing) ({
            toggle("videoLandscape",false);a.updateVideoSettings();videoSettings(back)
        }) else null)
        paragraph(body,"Zebras and false color appear in the finder only. Horizon lock uses a fixed tighter crop to keep recorded video level through a full 360° roll. Hold the phone upright or sideways when starting.")
    }

    fun localPreview(back:(()->Unit)?=null): LinearLayout = page("AI preview",back) { body ->
        val active = prefs.getString("localPreview","OFF")
        for (mode in PreviewMode.entries) {
            val label = mode.name.lowercase().replaceFirstChar { it.uppercase() }
            row(body,label,if (mode.name==active) "●" else "") {
                prefs.edit().putString("localPreview",mode.name).apply()
                a.applyPreviewSettings()
                a.dismissPanel()
            }
        }
        paragraph(body,"Runs on this phone. Automatic mode increases strength above the selected zoom.")
        row(body,"Auto starts at","${zoomText(prefs.getFloat("localPreviewZoom",5f))}×") {
            val presets = listOf(2f,3f,5f,10f,20f)
            choice("Automatic activation",presets.map{"${zoomText(it)}×"},presets.indexOf(prefs.getFloat("localPreviewZoom",5f)),
                { localPreview(back) }) { index ->
                prefs.edit().putFloat("localPreviewZoom",presets[index]).apply()
                a.applyPreviewSettings()
                localPreview(back)
            }
        }
        row(body,"Compare · original left / enhanced right",onOff(prefs.getBoolean("localPreviewSplit",false))){
            toggle("localPreviewSplit",false);a.applyPreviewSettings();localPreview(back)
        }
        section(body,"Strength")
        val slider = SeekBar(a).apply {
            max=80;progress=((prefs.getFloat("localPreviewStrength",.65f)-.2f)*100).roundToInt()
            progressTintList=android.content.res.ColorStateList.valueOf(GOLD)
            thumbTintList=android.content.res.ColorStateList.valueOf(GOLD)
            contentDescription="Preview enhancement strength"
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar:SeekBar) {}
                override fun onProgressChanged(bar:SeekBar, value:Int, user:Boolean) {
                    if (user) {
                        prefs.edit().putFloat("localPreviewStrength", .2f+value*.01f).apply()
                        a.applyPreviewSettings()
                    }
                }
                override fun onStopTrackingTouch(bar:SeekBar) {}
            })
        }
        body.addView(slider,-1,d(42))
    }

    fun enhancement(){page("Enhancement"){body->
        row(body,"Automatically send new photos to desktop",onOff(prefs.getBoolean("autoDevelop",false))){
            toggle("autoDevelop",false);enhancement()
        }
        paragraph(body,"When enabled, new captures are queued for your paired desktop using the selected development mode.")
        val options=listOf("SIGNATURE" to "Luma Signature develops color, light and texture using a photographic style.","OFF" to "Digital crop and interpolation on the phone.","NATURAL" to "Align and fuse captured frames for conservative restoration.","EXTREME" to "AI restoration can synthesize plausible details, especially at high zoom.")
        for((name,description) in options){
            row(body,if(name=="SIGNATURE") "Luma Signature" else name,if(prefs.getString("enhance","OFF")==name)"●" else ""){
                val edit=prefs.edit().putString("enhance",name)
                if (name=="NATURAL" && prefs.getString("model","auto")=="realesrgan") edit.putString("model","auto")
                edit.apply();a.updateControls();if(name=="SIGNATURE")enhancement() else a.dismissPanel()
                a.tell(if(name=="OFF")"Enhancement off" else if(a.desktop.paired)"$name enhancement" else "$name · pair a desktop in Settings")
            };paragraph(body,description)
        }
        if (prefs.getString("enhance","OFF")=="SIGNATURE") {
            val styles=listOf("Authentic","Signature","Vivid","Cinematic","Portrait","Night","Aviation","Film")
            val index=styles.indexOfFirst { it.equals(prefs.getString("developStyle","signature"),true) }.coerceAtLeast(0)
            row(body,"Photographic style",styles[index]){
                choice("Photographic style",styles,index,::enhancement){ i ->
                    prefs.edit().putString("developStyle",styles[i].lowercase(java.util.Locale.ROOT)).apply();enhancement()
                }
            }
            val value=prefs.getInt("developStrength",65)
            val level=row(body,"Development strength","$value%")
            body.addView(SeekBar(a).apply {
                max=100;progress=value;contentDescription="Development strength"
                progressTintList=android.content.res.ColorStateList.valueOf(GOLD)
                setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar:SeekBar,n:Int,user:Boolean){ level.text="$n%" }
                    override fun onStartTrackingTouch(bar:SeekBar){}
                    override fun onStopTrackingTouch(bar:SeekBar){prefs.edit().putInt("developStrength",bar.progress).apply()}
                })
            },-1,d(42))
        } else row(body,"Restoration model",prefs.getString("model","auto")!!){
            val models=if (prefs.getString("enhance","OFF")=="NATURAL") listOf("auto","swinir") else listOf("auto","swinir","realesrgan")
            choice("Restoration model",models,models.indexOf(prefs.getString("model","auto")),::enhancement){i->prefs.edit().putString("model",models[i]).apply();enhancement()}
        }
        paragraph(body,"Original frames are saved with every capture. Enhanced photos appear separately in the gallery.")
    }}
    private fun field(body:LinearLayout,hintText:String,value:String="",numeric:Boolean=false):EditText{
        val edit=EditText(a).apply{
            hint=hintText;setText(value);setSingleLine();setTextColor(Color.WHITE);setHintTextColor(sub)
            inputType=if(numeric)InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(d(12),0,d(12),0);textSize=15f;background=a.shape(0xff252528.toInt(),10)
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
        }
        body.addView(edit,LinearLayout.LayoutParams(-1,d(47)).apply{bottomMargin=d(7)});return edit
    }
    private fun pairing(){
        lateinit var host:EditText
        lateinit var found:TextView
        lateinit var result:TextView
        page("Pair desktop",::settings){body->
            section(body,"Local network")
            found=row(body,"Discovered desktop","Searching…"){if(found.tag!=null)host.setText(found.tag.toString())}
            host=field(body,"IP address or host:port",a.desktop.address)
            row(body,"Scan pairing QR","›"){a.scanPairingCode()}
            section(body,"Manual pairing")
            paragraph(body,"Copy the SHA-256 certificate fingerprint and enter the pairing code displayed by the server.")
            val fingerprint=field(body,"Certificate fingerprint",a.desktop.fingerprint)
            val code=field(body,"Pairing code")
            result=a.label("",13,GOLD).apply {gravity=Gravity.START};body.addView(result,-1,-2)
            row(body,"Pair securely","›"){
                (a.getSystemService(android.view.inputmethod.InputMethodManager::class.java)).hideSoftInputFromWindow(code.windowToken,0)
                result.text="Connecting…"
                a.desktop.pair(host.text.toString(),fingerprint.text.toString(),code.text.toString()){s->result.text=s;if(s=="Desktop paired"){code.text.clear();settings()}}
            }
        }
        a.desktop.discover{addr->found.tag=addr;found.text=addr;if(host.text.isEmpty())host.setText(addr)}
    }
    private fun awayAddress() = page("Away address",::settings) { body ->
        paragraph(body,"Enter your desktop’s public hostname or IP and the forwarded TCP port.")
        val address = field(body,"Host or IP:port",a.desktop.awayAddress)
        val result = a.label("",13,GOLD).apply { gravity=Gravity.START }
        body.addView(result,-1,-2)
        row(body,"Save address") {
            a.desktop.setAwayAddress(address.text.toString()) { message, saved ->
                if (saved) {
                    a.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        .hideSoftInputFromWindow(address.windowToken,0)
                    result.text = message
                } else result.text=message
            }
        }
        row(body,"Test saved address"){
            result.text = "Connecting…"
            a.desktop.testAwayAddress { result.text = it }
        }
    }

    private fun queue(){
        page("Processing queue",::settings){body->
            row(body,"Queued captures",a.desktop.queued.toString())
            paragraph(body,a.desktop.jobStatus)
            if(a.desktop.queued>0)row(body,"Cancel oldest job"){a.desktop.cancel();queue()}
            row(body,"Refresh"){queue()}
        }
    }
    private fun diagnostics(){
        page("Camera diagnostics",::settings){body->
            section(body,"Last photograph")
            paragraph(body,a.lastDevelopment)
            section(body,"Viewfinder and hardware")
            paragraph(body,a.performance());val copy=a.engine.diagnostics()
            body.addView(a.label(copy,12).apply{gravity=Gravity.START;typeface=android.graphics.Typeface.MONOSPACE;setTextIsSelectable(true);setPadding(d(6),0,d(6),0)},-1,-2)
        }
    }
    fun exposure(){
        val step=a.engine.exposureStep()
        val range=a.engine.exposureRange().toList()
        choice("Exposure compensation",range.map{"%+.2f EV".format(it*step)},range.indexOf(a.ev),null){i->a.setComp(range[i]);a.dismissPanel()}
    }
    fun manual(){
        val iso=a.engine.isoRange();val times=a.engine.timeRange()
        if(iso==null || times==null){a.tell("Manual sensor exposure unavailable on this lens");return}
        page("Manual exposure"){body->
            section(body,"Sensor gain · ISO ${iso.first}–${iso.last}")
            val gain=field(body,"ISO",(a.iso ?: max(100,iso.first)).toString(),true)
            section(body,"Shutter time · microseconds")
            val us=field(body,"Exposure µs",((a.exposureNs ?: 8_000_000L)/1000).toString(),true)
            row(body,"Apply"){
                val g=gain.text.toString().toIntOrNull();val t=us.text.toString().toLongOrNull()
                if(g==null || t==null || g !in iso || t !in ((times.first+999)/1000)..(times.last/1000)){
                    Toast.makeText(a,"Choose a supported ISO and exposure",Toast.LENGTH_SHORT).show()
                }else{a.iso=g;a.exposureNs=t*1000;a.engine.setManual(g,t*1000);a.dismissPanel()}
            }
            row(body,"Automatic exposure"){a.iso=null;a.exposureNs=null;a.engine.setManual(null,null);a.dismissPanel()}
        }
    }
    fun whiteBalance(){
        val names=mapOf(R.CONTROL_AWB_MODE_AUTO to "Auto",R.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy",R.CONTROL_AWB_MODE_DAYLIGHT to "Daylight",R.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescent",R.CONTROL_AWB_MODE_INCANDESCENT to "Incandescent",R.CONTROL_AWB_MODE_SHADE to "Shade",R.CONTROL_AWB_MODE_TWILIGHT to "Twilight",R.CONTROL_AWB_MODE_WARM_FLUORESCENT to "Warm fluorescent")
        val values=a.engine.wbModes().filter{it in names}
        choice("White balance",values.map{names.getValue(it)},values.indexOf(a.wb),null){i->a.wb=values[i];a.engine.setWhiteBalance(a.wb);a.dismissPanel()}
    }
    fun focus(){
        val max=a.engine.maxFocusDiopters()
        if(max<=0f){a.tell("Fixed-focus lens");return}
        val values=listOf<Float?>(null,0f,.5f,1f,2f,4f,max).distinct().filter{it==null || it<=max}
        choice("Focus distance",values.map{if(it==null)"Autofocus" else if(it==0f)"Infinity" else "%.2f m".format(1/it)},values.indexOf(a.focusDistance),null){i->a.focusDistance=values[i];a.engine.setFocusDistance(values[i]);a.dismissPanel()}
    }
    private fun enhanceExisting(uri:Uri, filename:String, guided:Boolean=false) {
        if(!a.desktop.paired){pairing();return}
        val mode = prefs.getString("enhance","OFF") ?: "OFF"
        if(!guided && mode=="OFF"){enhancement();return}
        val capture = Regex("""^(Lens-[0-9]+-[a-zA-Z0-9]+)-""").find(filename)?.groupValues?.get(1) ?: return
        val model = prefs.getString("model","auto") ?: "auto"
        val startingPanel=a.modal
        val source=prefs.getString("compare:$uri",null)?.let(Uri::parse) ?: uri
        Thread {
            val result = runCatching {
                val collection = android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val resolver = a.contentResolver
                val originals = mutableListOf<Uri>()
                resolver.query(collection,arrayOf("_id"), "_display_name LIKE ? AND relative_path=?",
                    arrayOf("$capture-original-%.jpg","DCIM/A55 Lens/"),"_display_name ASC")?.use { cursor ->
                    while(cursor.moveToNext()) originals.add(android.content.ContentUris.withAppendedId(collection,cursor.getLong(0)))
                }
                check(originals.isNotEmpty()) { "Original frames unavailable" }
                val crop = if(source!=uri || filename.endsWith("-digital.jpg") || filename.endsWith("-developed.jpg")) {
                    resolver.openInputStream(source)!!.use { input ->
                        val exif=androidx.exifinterface.media.ExifInterface(input)
                        val ratio=exif.getAttributeDouble(androidx.exifinterface.media.ExifInterface.TAG_DIGITAL_ZOOM_RATIO,0.0)
                        if(ratio>=1.0)ratio.toFloat() else
                            Regex("""digital crop ([0-9.]+)x""").find(exif.getAttribute("ImageDescription").orEmpty())
                                ?.groupValues?.get(1)?.toFloat() ?: if(source in originals) 1f else error("Capture has no recorded zoom ratio")
                    }
                } else 1f
                if(guided) {
                    val description=resolver.openInputStream(source)!!.use {
                        androidx.exifinterface.media.ExifInterface(it).getAttribute("ImageDescription").orEmpty()
                    }
                    check(description.startsWith("Camera2 ID 0;") && crop>1f) {
                        "Select a main-camera zoom photo taken at 2× or above"
                    }
                }
                originals to crop
            }
            a.runOnUiThread {
                if(!a.isDestroyed && a.modal===startingPanel) result.onSuccess { (frames,crop) ->
                    if(guided) {
                        zoomGuide(frames,crop,capture.removePrefix("Lens-"),source)
                        return@onSuccess
                    }
                    a.desktop.enqueue(frames,crop,mode,if(mode=="SIGNATURE") "auto" else model,
                        prefs.getString("developStyle","signature") ?: "signature",prefs.getInt("developStrength",65),capture.removePrefix("Lens-"),source);a.dismissPanel();a.tell("Queued ${frames.size} original frame(s)")
                }.onFailure { Toast.makeText(a,it.message ?: "Cannot read capture",Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    private fun zoomGuide(frames:List<Uri>,crop:Float,capture:String,source:Uri) {
        page("Zoom studio") { body ->
            section(body,"MAIN CAMERA   /   HALF ZOOM   /   FULL ZOOM")
            paragraph(body,"Send the uncropped original to your paired computer. The vision model examines three crops of the same moment.")
            val analyze=row(body,"Describe subject","›")
            val button=analyze.parent as View
            button.setOnClickListener {
                button.isEnabled=false
                analyze.text="Analyzing…"
                a.desktop.describeZoom(frames.first(),crop) { result ->
                    if(!button.isAttachedToWindow)return@describeZoom
                    result.onFailure {
                        button.isEnabled=true
                        analyze.text="Retry"
                        Toast.makeText(a,it.message ?: "Desktop unavailable",Toast.LENGTH_LONG).show()
                    }.onSuccess { caption ->
                        page("Zoom studio") { panel ->
                            section(panel,"AI DESCRIPTION")
                            paragraph(panel,caption)
                            section(panel,"What did you photograph?")
                            val context=field(panel,"Correct the subject or add a style")
                            context.filters=arrayOf(android.text.InputFilter.LengthFilter(320))
                            paragraph(panel,"Your note goes to your paired desktop with the original frames. Try “aircraft at sunset” or “natural skin tones”.")
                            val selected=row(panel,"Suggested profile","")
                            fun profile():String {
                                val words=context.text.toString().ifBlank { caption }.lowercase().split(Regex("[^a-z0-9]+"))
                                return when {
                                    words.any { it in listOf("natural","authentic","neutral") } -> "authentic"
                                    words.any { it in listOf("cinematic","vivid","film","portrait","night") } ->
                                        words.first { it in listOf("cinematic","vivid","film","portrait","night") }
                                    words.any { it in listOf("aircraft","plane","airplane","jet","boeing","airbus","helicopter","aviation","airliner") } -> "aviation"
                                    words.any { it in listOf("moon","stars","dark","skyline") } -> "night"
                                    words.any { it in listOf("person","face","people","man","woman") } -> "portrait"
                                    else -> "signature"
                                }
                            }
                            selected.text=profile()
                            context.addTextChangedListener(object:android.text.TextWatcher {
                                override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int) {}
                                override fun afterTextChanged(s:android.text.Editable?) { selected.text=profile() }
                                override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {}
                            })
                            row(panel,"Restore with SwinIR","Save copy") {
                                a.desktop.enqueue(frames,crop,"GUIDED","swinir",profile(),85,capture,source,context.text.toString().trim())
                                a.dismissPanel()
                            }
                        }
                    }
                }
            }
        }
    }

    fun gallery(initialHistory:List<Uri>){
        var history=initialHistory
        if(history.isEmpty()){a.tell("Take a photo to open the gallery");return}
        val frame=FrameLayout(a).apply{setBackgroundColor(Color.BLACK);isClickable=true}
        val image=ImageView(a).apply {scaleType=ImageView.ScaleType.FIT_CENTER};frame.addView(image)
        val top=max(d(8),a.root.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0)
        val back=Icon(a,"Back").apply{contentDescription="Back to camera";setOnClickListener{a.dismissPanel()}}
        frame.addView(back,FrameLayout.LayoutParams(d(52),d(48),Gravity.TOP or Gravity.START).apply{topMargin=top})
        val name=a.label("",14).apply{setShadowLayer(3f,1f,1f,Color.BLACK)}
        frame.addView(name,FrameLayout.LayoutParams(-1,d(48),Gravity.BOTTOM))
        var ix=0
        val decoder=java.util.concurrent.Executors.newSingleThreadExecutor()
        var pending:java.util.concurrent.Future<*>?=null
        var signal:android.os.CancellationSignal?=null
        var generation=0L
        var derivativeThumb:android.graphics.Bitmap?=null
        var sourceThumb:android.graphics.Bitmap?=null
        val compare=a.label("Hold for original",13).apply {
            background=a.shape(0xbf202023.toInt(),18);visibility=View.GONE
            setOnTouchListener { _,event->
                when(event.actionMasked) {
                    MotionEvent.ACTION_DOWN->sourceThumb?.let {image.setImageBitmap(it);text="Original"}
                    MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->{image.setImageBitmap(derivativeThumb);text="Hold for original"}
                }
                true
            }
        }
        frame.addView(compare,FrameLayout.LayoutParams(d(140),d(38),Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin=d(50) })
        var currentFile=""
        var currentMime="image/jpeg"
        val enhance=a.label("Enhance",14,GOLD).apply {
            background=a.shape(0xbf202023.toInt(),18);visibility=View.GONE
            setOnClickListener{
                val uri=history[ix]
                val filename=currentFile
                if(!android.os.Build.MODEL.startsWith("SM-A556")) enhanceExisting(uri,filename)
                else page("Enhance") { body ->
                    row(body,"Zoom studio","Three views") { enhanceExisting(uri,filename,true) }
                    row(body,"Desktop enhancement","›") { enhanceExisting(uri,filename) }
                }
            }
        }
        frame.addView(enhance,FrameLayout.LayoutParams(d(84),d(36),Gravity.TOP or Gravity.END).apply{topMargin=top+d(6);rightMargin=d(12)})
        fun player(uri:Uri, mime:String) =
            Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        fun galleryIntent(uri:Uri) = player(uri,currentMime).setPackage("studio.luma.gallery")
        val galleryButton = a.label("Open in AI Gallery",13).apply {
            background=a.shape(0xbf202023.toInt(),18)
            visibility=View.GONE
            setOnClickListener {
                try { a.startActivity(galleryIntent(history[ix])) }
                catch (_:android.content.ActivityNotFoundException) { a.tell("AI Gallery unavailable") }
            }
        }
        frame.addView(galleryButton,FrameLayout.LayoutParams(d(144),d(36),Gravity.TOP or Gravity.END)
            .apply { topMargin=top+d(6);rightMargin=d(106) })
        val play = a.label("Play video",15).apply {
            background = a.shape(0xcc202023.toInt(),22)
            visibility=View.GONE
            setOnClickListener {
                try { a.startActivity(player(history[ix],currentMime)) }
                catch (_:android.content.ActivityNotFoundException) { a.tell("No video player available") }
            }
        }
        frame.addView(play,FrameLayout.LayoutParams(d(110),d(44),Gravity.CENTER))
        fun load(index:Int){
            ix=index.coerceIn(history.indices)
            enhance.visibility=View.GONE
            galleryButton.visibility=View.GONE
            play.visibility=View.GONE
            compare.visibility=View.GONE
            compare.text="Hold for original"
            generation++
            val requested=generation;val uri=history[ix]
            val original=prefs.getString("compare:$uri",null)?.let { Uri.parse(it) }
            name.text="${ix+1} / ${history.size}"
            signal?.cancel()
            pending?.cancel(false)
            val request=android.os.CancellationSignal()
            signal=request
            pending=decoder.submit {
                val mime = runCatching { a.contentResolver.getType(uri) }.getOrNull() ?: "image/jpeg"
                val bmp=runCatching{a.contentResolver.loadThumbnail(uri,Size(1440,1440),request)}.getOrNull()
                if(request.isCanceled)return@submit
                val source=original?.let { runCatching { a.contentResolver.loadThumbnail(it,Size(1440,1440),request) }.getOrNull() }
                if(request.isCanceled)return@submit
                val filename=runCatching{a.contentResolver.query(uri,arrayOf("_display_name"),null,null,null)?.use{if(it.moveToFirst())it.getString(0)else ""}}.getOrNull().orEmpty()
                a.runOnUiThread{
                    if(a.modal===frame && requested==generation){image.alpha=.3f;image.setImageBitmap(bmp);image.animate().alpha(1f).setDuration(160).start()
                        derivativeThumb=bmp;sourceThumb=source
                        compare.visibility=if(bmp!=null && source!=null) View.VISIBLE else View.GONE
                        currentFile=filename
                        currentMime=mime
                        val video = mime.startsWith("video/")
                        play.visibility=if(video)View.VISIBLE else View.GONE
                        galleryButton.visibility=if(bmp!=null && galleryIntent(uri).resolveActivity(a.packageManager)!=null)
                            View.VISIBLE else View.GONE
                        enhance.visibility=if(!video && filename.startsWith("Lens-") && bmp!=null)View.VISIBLE else View.GONE
                        val kind=when{video->"Video";filename.endsWith("-developed.jpg")->"Developed";filename.contains("EXTREME")->"Extreme · AI restored";filename.contains("NATURAL")->"Natural · enhanced";else->"Capture"}
                        name.text=if(bmp==null)"Image unavailable" else "$kind     ${ix+1} / ${history.size}"}
                }
            }
        }
        var x=0f
        image.setOnTouchListener{_,e->when(e.action){MotionEvent.ACTION_DOWN->x=e.x;MotionEvent.ACTION_UP->if(abs(e.x-x)>d(35))load(ix+if(e.x<x)1 else -1)};true}
        a.present(frame)
        historyChanged={ entries,added,reference ->
            val viewing=history[ix]
            val follow=if(viewing==reference || (ix==0 && entries.first()==added)) added else viewing
            history=entries
            load(history.indexOf(follow).coerceAtLeast(0))
        }
        frame.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view:View) {}
            override fun onViewDetachedFromWindow(view:View) {
                historyChanged=null
                signal?.cancel()
                decoder.shutdownNow()
            }
        })
        load(0)
    }
}
