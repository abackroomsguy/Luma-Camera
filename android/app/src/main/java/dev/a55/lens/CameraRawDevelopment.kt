package dev.a55.lens

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureResult as R
import android.media.Image
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.*

/** Owned cropped native RAW16 samples; black levels and noise are in local CFA-site order. */
data class RawMosaic(
    val width:Int, val height:Int, val samples:ShortArray, val channels:IntArray,
    val black:FloatArray, val white:Int, val whiteBalance:FloatArray, val sensorToSrgb:FloatArray,
    val shadeWidth:Int=0, val shadeHeight:Int=0, val shade:FloatArray=FloatArray(0),
    val badSites:IntArray=IntArray(0), val shot:FloatArray=FloatArray(0), val read:FloatArray=FloatArray(0)
)

internal data class RawDeveloped(val width:Int,val height:Int,val argb:IntArray,val diagnostics:String)

internal object CameraRawDevelopment {
    private const val INPUT_BUDGET=16_777_216
    private const val OUTPUT_BUDGET=4_194_304
    private val cfa=arrayOf(intArrayOf(0,1,2,3),intArrayOf(1,0,3,2),intArrayOf(1,3,0,2),intArrayOf(3,1,2,0))

    fun copy(image:Image,characteristics:C,result:R):RawMosaic {
        require(image.format==ImageFormat.RAW_SENSOR && image.planes.size==1) { "Local development requires RAW_SENSOR" }
        require(image.timestamp==result.get(R.SENSOR_TIMESTAMP)) { "RAW sensor timestamp mismatch" }
        val plane=image.planes.first()
        require(plane.pixelStride==2) { "Unsupported RAW16 pixel stride" }
        return read(plane.buffer,image.width,image.height,plane.rowStride,characteristics,result)
    }

    /** The caller owns a tight, native-endian, timestamp-matched RAW16 snapshot. */
    fun copy(buffer:ByteBuffer,width:Int,height:Int,characteristics:C,result:R)=
        read(buffer,width,height,width*2,characteristics,result)

    private fun read(buffer:ByteBuffer,width:Int,height:Int,stride:Int,characteristics:C,result:R):RawMosaic {
        val n=width.toLong()*height
        require(width>=10 && height>=10 && n<=INPUT_BUDGET && stride>=width*2 && stride%2==0) { "RAW dimensions exceed local budget or packing is unsupported" }
        val pattern=characteristics.get(C.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        require(pattern!=null && pattern in 0..3) { "Local RAW requires standard Bayer CFA" }
        require(result.get(R.SENSOR_PIXEL_MODE)!=R.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION) { "Maximum-resolution CFA requires separate calibration" }
        val active=requireNotNull(characteristics.get(C.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)) { "Missing RAW active bounds" }
        val pixel=requireNotNull(characteristics.get(C.SENSOR_INFO_PIXEL_ARRAY_SIZE)) { "Missing RAW sensor geometry" }
        val full=width==pixel.width && height==pixel.height
        require(full || width==active.width() && height==active.height()) { "RAW active-array mapping unavailable" }
        require(active.left>=0 && active.top>=0 && active.right<=pixel.width && active.bottom<=pixel.height && active.width()>=10 && active.height()>=10)
        val w=active.width()
        val h=active.height()
        val gains=requireNotNull(result.get(R.COLOR_CORRECTION_GAINS)) { "Missing per-capture RAW white balance" }
        val transform=requireNotNull(result.get(R.COLOR_CORRECTION_TRANSFORM)) { "Missing sensor-to-linear-sRGB transform" }
        val wb=FloatArray(4){gains.getComponent(it)}
        val matrix=FloatArray(9){transform.getElement(it%3,it/3).toFloat()}
        val dynamicBlack=result.get(R.SENSOR_DYNAMIC_BLACK_LEVEL)
        val fixed=characteristics.get(C.SENSOR_BLACK_LEVEL_PATTERN)
        val phase=IntArray(4){p -> (((active.top+(p/2)) and 1)*2)+((active.left+(p%2)) and 1)}
        val blacks=FloatArray(4){p ->
            val idx=phase[p]
            dynamicBlack?.getOrNull(idx) ?: requireNotNull(fixed) { "Missing sensor black level" }.getOffsetForIndex(idx%2,idx/2).toFloat()
        }
        val white=requireNotNull(result.get(R.SENSOR_DYNAMIC_WHITE_LEVEL) ?: characteristics.get(C.SENSOR_INFO_WHITE_LEVEL)) { "Missing sensor white level" }
        val channels=IntArray(4){ cfa[pattern][phase[it]] }
        val sm=result.get(R.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        require(sm==null || sm.rowCount.toLong()*sm.columnCount<=65536) { "Unsupported lens shading grid" }
        val shading=if(sm==null) FloatArray(0) else FloatArray(sm.gainFactorCount).also { sm.copyGainFactors(it,0) }
        val hot=result.get(R.STATISTICS_HOT_PIXEL_MAP)
        val bad=hot.orEmpty().asSequence().filter { active.contains(it.x,it.y) }
            .map { (it.y-active.top)*w+(it.x-active.left) }.distinct().sorted().toList().toIntArray()
        val profile=result.get(R.SENSOR_NOISE_PROFILE)
        val shot=if(profile?.size==4) FloatArray(4){profile[phase[it]].first.toFloat()} else FloatArray(0)
        val read=if(profile?.size==4) FloatArray(4){profile[phase[it]].second.toFloat()} else FloatArray(0)
        val source=buffer.slice().order(ByteOrder.nativeOrder()).asShortBuffer()
        val x0=if(full) active.left else 0
        val y0=if(full) active.top else 0
        require((y0+h-1).toLong()*(stride/2)+x0+w<=source.limit()) { "Incomplete RAW buffer" }
        val values=ShortArray(w*h)
        for(y in 0 until h) {
            source.position((y+y0)*(stride/2)+x0)
            source.get(values,y*w,w)
        }
        return RawMosaic(w,h,values,channels,blacks,white,wb,matrix,sm?.columnCount ?: 0,sm?.rowCount ?: 0,shading,bad,shot,read)
            .also(::validate)
    }

    private fun validate(m:RawMosaic) {
        require(m.width>=10 && m.height>=10 && m.width.toLong()*m.height<=INPUT_BUDGET && m.samples.size==m.width*m.height)
        require(m.channels.size==4 && m.channels.toSet()==setOf(0,1,2,3))
        require(m.white in 2..65535 && m.black.size==4 && m.black.all{it.isFinite() && it>=0 && it<m.white-1})
        require(m.whiteBalance.size==4 && m.whiteBalance.all{it.isFinite() && it in .05f..32f})
        val a=m.sensorToSrgb
        require(a.size==9 && a.all{it.isFinite() && abs(it)<32})
        val det=a[0]*(a[4]*a[8]-a[5]*a[7])-a[1]*(a[3]*a[8]-a[5]*a[6])+a[2]*(a[3]*a[7]-a[4]*a[6])
        require(abs(det)>.0001f) { "Singular RAW color matrix" }
        require(m.badSites.size<=m.samples.size && m.badSites.all { it in m.samples.indices })
        require(m.shade.size.toLong()==4L*m.shadeWidth*m.shadeHeight && m.shade.all{it.isFinite() && it in .5f..32f})
        require(m.shot.size==m.read.size && m.shot.size in setOf(0,4))
        require(m.shot.all{it.isFinite() && it>=0} && m.read.all{it.isFinite() && it>=0})
    }

    private val srgb=IntArray(8193){ i ->
        val v=i/8192.0
        ((if(v<.0031308) 12.92*v else 1.055*v.pow(1/2.4)-.055)*255+.5).toInt().coerceIn(0,255)
    }
    private fun encode(v:Float)=srgb[(v*8192+.5f).toInt().coerceIn(0,8192)]

    private class Rows(val m:RawMosaic) {
        private val data=Array(7){FloatArray(m.width)}
        private val filled=IntArray(7){-1}
        private val patched=HashMap<Int,Int>()
        private fun count(i:Int)=m.samples[i].toInt() and 65535
        init {
            val invalid=m.badSites.toHashSet()
            for(i in m.badSites) {
                val x=i%m.width
                val y=i/m.width
                val neighbors=ArrayList<Int>(8)
                for(dy in -2..2 step 2) for(dx in -2..2 step 2) {
                    if((dx!=0 || dy!=0) && x+dx in 0 until m.width && y+dy in 0 until m.height) {
                        val j=i+dy*m.width+dx
                        if(j !in invalid) neighbors.add(count(j))
                    }
                }
                if(neighbors.size>=2) {
                    neighbors.sort()
                    patched[i]=(neighbors[(neighbors.size-1)/2]+neighbors[neighbors.size/2])/2
                }
            }
        }
        fun load(row:Int):FloatArray {
            val slot=row%data.size
            val out=data[slot]
            if(filled[slot]==row) return out
            filled[slot]=row
            val sy=row.toFloat()*(m.shadeHeight-1)/(m.height-1)
            val iy=max(0,sy.toInt())
            val jy=min(iy+1,m.shadeHeight-1)
            val fy=sy-iy
            for(x in 0 until m.width) {
                val i=row*m.width+x
                val site=(row and 1)*2+(x and 1)
                val ch=m.channels[site]
                val measurement=if(patched.isEmpty()) count(i) else patched[i] ?: count(i)
                var normalized=((measurement-m.black[site])/(m.white-m.black[site])).coerceAtLeast(0f)
                if(m.shade.isNotEmpty()){
                    val sx=x.toFloat()*(m.shadeWidth-1)/(m.width-1)
                    val ix=sx.toInt()
                    val jx=min(ix+1,m.shadeWidth-1)
                    val fx=sx-ix
                    val a=m.shade[(iy*m.shadeWidth+ix)*4+ch]
                    val b=m.shade[(iy*m.shadeWidth+jx)*4+ch]
                    val c=m.shade[(jy*m.shadeWidth+ix)*4+ch]
                    val d=m.shade[(jy*m.shadeWidth+jx)*4+ch]
                    normalized*= (a+(b-a)*fx)*(1-fy)+(c+(d-c)*fx)*fy
                }
                out[x]=normalized*m.whiteBalance[ch]
            }
            return out
        }
        val corrected get()=patched.size
    }

    private enum class Profile(val title:String) {
        NEUTRAL("Neutral"), NATURAL("Natural"), SIGNATURE("Luma Signature"), VIVID("Vivid");

        companion object {
            fun parse(name:String):Profile = entries.firstOrNull { it.title.equals(name.trim(),true) ||
                it.name.equals(name.trim(),true) } ?: throw IllegalArgumentException("Unsupported RAW profile $name")
        }
    }

    /** Measure calibrated linear sRGB over Bayer quads within the actual crop. */
    private class RawGrade(raw:RawMosaic, rows:Rows, left:Int, top:Int, w:Int, h:Int,
                           private val style:Profile, private val strength:Float, cancelled:()->Boolean) {
        private val tone=FloatArray(1025)
        private val saturation:Float
        val description:String
        init {
            val hist=IntArray(256)
            val channels=FloatArray(4)
            val cc=raw.sensorToSrgb
            val stepX=max(2,(w/70)/2*2)
            val stepY=max(2,(h/50)/2*2)
            var count=0
            for(y in top until top+h-1 step stepY) {
                if(cancelled()) throw CancellationException("RAW development cancelled")
                val a=rows.load(y)
                val b=rows.load(y+1)
                for(x in left until left+w-1 step stepX) {
                    val site=(y and 1)*2+(x and 1)
                    channels[raw.channels[site]]=a[x]
                    channels[raw.channels[site xor 1]]=a[x+1]
                    channels[raw.channels[site xor 2]]=b[x]
                    channels[raw.channels[site xor 3]]=b[x+1]
                    val r=channels[0]
                    val g=(channels[1]+channels[2])*.5f
                    val blue=channels[3]
                    val lum=.2126f*(cc[0]*r+cc[1]*g+cc[2]*blue)+.7152f*(cc[3]*r+cc[4]*g+cc[5]*blue)+
                        .0722f*(cc[6]*r+cc[7]*g+cc[8]*blue)
                    hist[(lum*255+.5f).toInt().coerceIn(0,255)]++
                    count++
                }
            }
            fun percentile(fraction:Float):Float {
                val rank=max(1,(count*fraction).roundToInt())
                var n=0
                for(i in hist.indices) {
                    n+=hist[i]
                    if(n>=rank)return i/255f
                }
                return 1f
            }
            val dark=percentile(.05f)
            val mid=percentile(.5f)
            val bright=percentile(.95f)
            val range=(bright-dark).coerceIn(0f,1f)
            val contrast=when(style) {
                Profile.NATURAL -> .045f
                Profile.VIVID -> .235f
                Profile.SIGNATURE -> .09f+.10f*(1f-range)
                else -> 0f
            }
            val lift=when(style){
                Profile.SIGNATURE -> .07f + .24f*range*(1f-dark/.16f).coerceIn(0f,1f)
                Profile.NATURAL -> .09f
                else -> .025f
            }*(.30f+mid*6f).coerceIn(.30f,1f)
            val highlight=when(style){
                Profile.SIGNATURE -> .025f+.065f*bright
                Profile.NATURAL -> .02f
                else -> 0f
            }
            for(i in tone.indices) {
                val l=i/(tone.size-1f)
                val shadows=(1f-l/.27f).coerceIn(0f,1f)
                val highs=((l-.58f)/.42f).coerceIn(0f,1f)
                tone[i]=1f+strength*(lift*shadows*shadows+contrast*(l-.20f)*(1-l)-highlight*highs*highs)
            }
            saturation=strength*when(style) {
                Profile.SIGNATURE -> .06f+.05f*(1f-range)
                Profile.VIVID -> .22f
                Profile.NATURAL -> .012f
                else -> 0f
            }
            description=String.format(Locale.US,"linear scene P05/50/95 %.3f/%.3f/%.3f",dark,mid,bright)
        }

        /** Write one float-domain edit; the caller applies the SDR shoulder and sRGB encoding once. */
        fun apply(r:Float,g:Float,b:Float,out:FloatArray) {
            val lum=.2126f*r+.7152f*g+.0722f*b
            val pos=lum.coerceIn(0f,1f)*(tone.size-1)
            val i=pos.toInt().coerceAtMost(tone.lastIndex-1)
            val multiplier=tone[i]+(tone[i+1]-tone[i])*(pos-i)
            val high=max(r,max(g,b))
            val low=min(r,min(g,b))
            val chroma=((high-low)/max(.02f,high)).coerceIn(0f,1f)
            val skin=if(r>g && g>b && g>.025f) {
                val rg=(r-g)/max(.04f,lum)
                val gb=(g-b)/max(.04f,lum)
                (.72f*(1f-abs(rg-.30f)/.35f).coerceIn(0f,1f)*(1f-abs(gb-.20f)/.30f).coerceIn(0f,1f))
            } else 0f
            val extra=saturation*(1f-chroma*.75f)*(1f-skin)
            // Bound added chroma before it can push the weakest channel past zero.
            val safeExtra=if(lum>low) min(extra,low.coerceAtLeast(0f)/(lum-low)) else extra
            out[0]=(r+safeExtra*(r-lum))*multiplier
            out[1]=(g+safeExtra*(g-lum))*multiplier
            out[2]=(b+safeExtra*(b-lum))*multiplier
        }
    }

    /** Demosaic in overlapping scanlines, retaining floating-point headroom through white balance and the CCM. */
    fun develop(raw:RawMosaic,digitalCrop:Float=1f,cancelled:()->Boolean={false}):RawDeveloped =
        render(raw,digitalCrop,cancelled,true)

    /** [strength] runs from zero to one. The legacy overload keeps the neutral calibration. */
    fun develop(raw:RawMosaic,digitalCrop:Float,profile:String,strength:Float,cancelled:()->Boolean={false}):RawDeveloped =
        render(raw,digitalCrop,cancelled,true,profile,strength)

    internal fun render(raw:RawMosaic,digitalCrop:Float,cancelled:()->Boolean,edgeAware:Boolean,
                        profile:String="Neutral",strength:Float=0f):RawDeveloped {
        validate(raw)
        require(digitalCrop.isFinite() && digitalCrop>=1f)
        require(strength.isFinite() && strength in 0f..1f) { "RAW profile strength must be between zero and one" }
        val style=Profile.parse(profile)
        val begin=System.nanoTime()
        val rows=Rows(raw)
        val availW=raw.width-4
        val availH=raw.height-4
        val cw=(availW/digitalCrop).roundToInt().coerceIn(2,availW)
        val ch=(availH/digitalCrop).roundToInt().coerceIn(2,availH)
        val left=2+(availW-cw)/2
        val top=2+(availH-ch)/2
        val grade=if(style!=Profile.NEUTRAL && strength>0f) RawGrade(raw,rows,left,top,cw,ch,style,strength,cancelled) else null
        val graded=FloatArray(3)
        // At high native resolution combine developed 2×2 tiles before sRGB encoding; never skip Bayer sites.
        val reduce=ceil(sqrt(cw.toDouble()*ch/OUTPUT_BUDGET)).toInt().coerceAtLeast(1)
        val ow=(cw+reduce-1)/reduce
        val oh=(ch+reduce-1)/reduce
        val result=IntArray(ow*oh)
        val outR=FloatArray(ow)
        val outG=FloatArray(ow)
        val outB=FloatArray(ow)
        val cc=raw.sensorToSrgb
        val noiseEnabled=raw.shot.size==4
        val greenCache=Array(3){FloatArray(raw.width)}
        val greenRow=IntArray(3){-1}
        fun greenAtRow(yy:Int):FloatArray {
            val slot=yy%3
            val out=greenCache[slot]
            if(greenRow[slot]==yy) return out
            greenRow[slot]=yy
            val aa=rows.load(max(0,yy-2))
            val a=rows.load(yy-1)
            val b=rows.load(yy)
            val c=rows.load(yy+1)
            val dd=rows.load(min(raw.height-1,yy+2))
            for(x in left-1..left+cw) {
                val channel=raw.channels[(yy and 1)*2+(x and 1)]
                if(channel==1 || channel==2) { out[x]=b[x];continue }
                val xx=max(0,x-2)
                val zz=min(raw.width-1,x+2)
                val curvatureH=2*b[x]-b[xx]-b[zz]
                val curvatureV=2*b[x]-aa[x]-dd[x]
                val diffH=abs(b[x-1]-b[x+1])+abs(curvatureH)+.001f
                val diffV=abs(a[x]-c[x])+abs(curvatureV)+.001f
                val hh=((b[x-1]+b[x+1])*.5f+curvatureH*.25f).coerceIn(min(b[x-1],b[x+1]),max(b[x-1],b[x+1]))
                val vv=((a[x]+c[x])*.5f+curvatureV*.25f).coerceIn(min(a[x],c[x]),max(a[x],c[x]))
                out[x]=(hh*diffV+vv*diffH)/(diffV+diffH)
            }
            return out
        }
        var nearClip=0L
        for(y in top until top+ch) {
            if(y%8==0 && cancelled()) throw CancellationException("RAW development cancelled")
            val aa=rows.load(y-2)
            val a=rows.load(y-1)
            val b=rows.load(y)
            val c=rows.load(y+1)
            val dd=rows.load(y+2)
            val gAbove=if(edgeAware) greenAtRow(y-1) else a
            val gHere=if(edgeAware) greenAtRow(y) else b
            val gBelow=if(edgeAware) greenAtRow(y+1) else c
            for(x in left until left+cw) {
                val site=(y and 1)*2+(x and 1)
                val which=raw.channels[site]
                var center=b[x]
                if(noiseEnabled) {
                    val average=(aa[x]+dd[x]+b[x-2]+b[x+2])*.25f
                    val threshold=2.2f*sqrt(raw.shot[site]*max(0f,center/raw.whiteBalance[which])+raw.read[site])*raw.whiteBalance[which]
                    val flat=max(max(aa[x],dd[x]),max(b[x-2],b[x+2]))-min(min(aa[x],dd[x]),min(b[x-2],b[x+2]))
                    if(flat<threshold*2 && abs(center-average)<threshold) center+=(average-center)*.40f
                }
                val horizontal=(b[x-1]+b[x+1])*.5f
                val vertical=(a[x]+c[x])*.5f
                var red:Float
                var green:Float
                var blue:Float
                if(which==0 || which==3) {
                    green=if(edgeAware) gHere[x] else (horizontal+vertical)*.5f
                    val diag1=(a[x-1]+c[x+1])*.5f
                    val diag2=(a[x+1]+c[x-1])*.5f
                    val cross=if(edgeAware) {
                        val d1=diag1-(gAbove[x-1]+gBelow[x+1])*.5f
                        val d2=diag2-(gAbove[x+1]+gBelow[x-1])*.5f
                        val wt1=abs(a[x-1]-c[x+1])+.001f
                        val wt2=abs(a[x+1]-c[x-1])+.001f
                        green+(d1*wt2+d2*wt1)/(wt1+wt2)
                    } else (diag1+diag2)*.5f
                    red=if(which==0) center else cross
                    blue=if(which==3) center else cross
                } else {
                    green=center
                    val redHorizontal=raw.channels[site xor 1]==0
                    val hColor=if(edgeAware) green+horizontal-(gHere[x-1]+gHere[x+1])*.5f else horizontal
                    val vColor=if(edgeAware) green+vertical-(gAbove[x]+gBelow[x])*.5f else vertical
                    red=if(redHorizontal) hColor else vColor
                    blue=if(redHorizontal) vColor else hColor
                }
                val out=(x-left)/reduce
                outR[out]+=cc[0]*red+cc[1]*green+cc[2]*blue
                outG[out]+=cc[3]*red+cc[4]*green+cc[5]*blue
                outB[out]+=cc[6]*red+cc[7]*green+cc[8]*blue
                if(center>=.995f*raw.whiteBalance[which]) nearClip++
            }
            val group=(y-top)/reduce
            if((y-top+1)%reduce==0 || y==top+ch-1) {
                val ny=min(reduce,ch-group*reduce)
                for(x in 0 until ow) {
                    val n=(ny*min(reduce,cw-x*reduce)).toFloat()
                    var r=outR[x]/n
                    var g=outG[x]/n
                    var bValue=outB[x]/n
                    if(grade!=null) {
                        grade.apply(r,g,bValue,graded)
                        r=graded[0];g=graded[1];bValue=graded[2]
                    }
                    val peak=max(r,max(g,bValue))
                    // Compress only the highlight shoulder and preserve chromaticity.
                    val factor=if(peak>.83f) (.83f+.17f*(1-exp(-((peak-.83f)/.17f))))/peak else 1f
                    result[group*ow+x]=(-0x1000000) or (encode(r*factor) shl 16) or (encode(g*factor) shl 8) or encode(bValue*factor)
                }
                outR.fill(0f);outG.fill(0f);outB.fill(0f)
            }
        }
        val detail=String.format(Locale.US,"RAW_SENSOR · cropped %dx%d Bayer → %dx%d · %s · mapped defects %d · shading %dx%d · calibrated noise %s · near-white WB samples %.2f%% · CPU %.1f ms",
            raw.width,raw.height,ow,oh,if(edgeAware) "edge-directed" else "bilinear",rows.corrected,raw.shadeWidth,
            raw.shadeHeight,noiseEnabled,100.0*nearClip/(cw.toLong()*ch),(System.nanoTime()-begin)/1e6)
        val profileDetail="${style.title} ${(strength*100).roundToInt()}% · ${grade?.description ?: "calibrated baseline"}"
        return RawDeveloped(ow,oh,result,"$detail · $profileDetail")
    }
}
