package dev.a55.lens

import java.util.Locale
import kotlin.math.*

internal data class DevelopedBurst(val width: Int, val height: Int, val argb: IntArray, val diagnostics: String)

private const val BLOCK=20

private class YuvColor(val dataSpace: Int) {
    // Camera2's default YUV is full-range Rec.601 YCbCr transformed into sRGB.
    private val standard=(dataSpace ushr 16) and 63
    private val tf=(dataSpace ushr 22) and 31
    private val range=(dataSpace ushr 27) and 7
    init {
        require(standard in setOf(0,1,2,4) && tf in 0..3 && range in 0..2) {
            "Unsupported YUV color space 0x${dataSpace.toString(16)}"
        }
    }
    val lumaOffset=if(range==2) 16f else 0f
    val lumaScale=if(range==2) 255f/219f else 1f
    private val chromaScale=if(range==2) 255f/224f else 1f
    val rv=(if(standard==1) 1.5748f else 1.402f)*chromaScale
    val gu=(if(standard==1) .18732f else .344136f)*chromaScale
    val gv=(if(standard==1) .46812f else .714136f)*chromaScale
    val bu=(if(standard==1) 1.8556f else 1.772f)*chromaScale
    val decode=FloatArray(1021) { i ->
        val v=i/1020.0
        when {
            tf==1 -> v
            tf==3 && (range==2 || standard==1) -> if(v<.081) v/4.5 else ((v+.099)/1.099).pow(1/.45)
            v<.04045 -> v/12.92
            else -> ((v+.055)/1.055).pow(2.4)
        }.toFloat()
    }
    fun linear(v:Float)=decode[(v*4f+.5f).toInt().coerceIn(0,1020)]
    fun gray(v:Float)=linear((v-lumaOffset)*lumaScale)
}

private data class Observation(val frame:ComputationalFrame,val shift:Registration,val gain:Float,
                               val expected:FloatArray,val confidence:FloatArray)

private class Scene(frame:ComputationalFrame) {
    val shadows:Float
    val clipped:Float
    val texture:Float
    init {
        var dark=0
        var white=0
        var gradients=0L
        var count=0
        val step=(min(frame.width,frame.height)/110).coerceAtLeast(1)
        for(y in 1 until frame.height step step) for(x in 1 until frame.width step step) {
            val i=y*frame.width+x
            val v=byteValue(frame.y,i)
            if(v<60) dark++
            if(v>242) white++
            gradients+=abs(v-byteValue(frame.y,i-1))
            count++
        }
        shadows=dark/count.toFloat()
        clipped=white/count.toFloat()
        texture=gradients/count.toFloat()
    }
}

internal object BurstFusion {
    private val encode=IntArray(4097) { i ->
        val v=i/4096.0
        ((if(v<=.0031308) v*12.92 else 1.055*v.pow(1/2.4)-.055)*255+.5).toInt().coerceIn(0,255)
    }
    private fun encoded(x:Float)=encode[(x*4096f+.5f).toInt().coerceIn(0,4096)]
    private fun String.lower()=lowercase(Locale.ROOT).replace("luma ","")

    /** Use middle tones to account for the per-frame ISP curve before applying exposure fusion. */
    private fun gain(ref:ComputationalFrame,f:ComputationalFrame,s:Registration,color:YuvColor):Float? {
        val exposureKnown=ref.exposureNs>0 && f.exposureNs>0 && ref.iso>0 && f.iso>0
        val nominal=if(exposureKnown) (ref.exposureNs.toDouble()*ref.iso/(f.exposureNs.toDouble()*f.iso)).toFloat() else 1f
        if(nominal !in .07f..15f) return null
        val ratios=ArrayList<Float>()
        val dx=s.dx.roundToInt()
        val dy=s.dy.roundToInt()
        val stride=(min(f.width,f.height)/28).coerceAtLeast(2)
        for(y in abs(dy)+2 until f.height-abs(dy)-2 step stride) for(x in abs(dx)+2 until f.width-abs(dx)-2 step stride) {
            val a=byteValue(ref.y,y*f.width+x)
            val b=byteValue(f.y,(y+dy)*f.width+x+dx)
            if(a in 30..225 && b in 30..225) ratios.add(color.gray(a.toFloat())/color.gray(b.toFloat()).coerceAtLeast(.001f))
        }
        if(ratios.size<20) return if(nominal in .90f..1.1f) 1f else null
        ratios.sort()
        val median=ratios[ratios.size/2]
        if(!exposureKnown && median !in .85f..1.18f) return null
        if(exposureKnown && median/nominal !in .45f..2.2f) return null
        return median.coerceIn(.08f,12f)
    }

    /** Reject a low-detail auxiliary even if its broad outlines still correlate. */
    private fun detailSurvives(ref:ComputationalFrame,f:ComputationalFrame,s:Registration,expected:FloatArray):Boolean {
        var energyRef=0.0
        var energyFrame=0.0
        var seen=0
        val step=(min(f.width,f.height)/64).coerceAtLeast(2)
        val dx=s.dx.roundToInt()
        val dy=s.dy.roundToInt()
        for(y in abs(dy)+2 until f.height-abs(dy)-2 step step) for(x in abs(dx)+2 until f.width-abs(dx)-2 step step) {
            val p=y*f.width+x
            val q=p+dy*f.width+dx
            val r=byteValue(ref.y,p)
            val v=byteValue(f.y,q)
            if(r !in 18..236 || v !in 18..236) continue
            val ax=byteValue(ref.y,p-1)+byteValue(ref.y,p+1)-2*r
            val ay=byteValue(ref.y,p-f.width)+byteValue(ref.y,p+f.width)-2*r
            val bx=expected[byteValue(f.y,q-1)]+expected[byteValue(f.y,q+1)]-2*expected[v]
            val by=expected[byteValue(f.y,q-f.width)]+expected[byteValue(f.y,q+f.width)]-2*expected[v]
            energyRef+=min(70,abs(ax))+min(70,abs(ay))
            energyFrame+=min(70f,abs(bx))+min(70f,abs(by))
            seen++
        }
        return seen<40 || energyRef<seen*5.0 || energyFrame>=energyRef*.38
    }

    private fun confidence(ref:ComputationalFrame,f:ComputationalFrame,s:Registration,expected:FloatArray,
                           noise:Float):FloatArray {
        val columns=(f.width+BLOCK-1)/BLOCK
        val rows=(f.height+BLOCK-1)/BLOCK
        return FloatArray(columns*rows) { cell ->
            val x=(cell%columns)*BLOCK
            val y=(cell/columns)*BLOCK
            var bad=0f
            var count=0
            for(sy in y+1 until min(y+BLOCK,ref.height-1) step 3)
                for(sx in x+1 until min(x+BLOCK,ref.width-1) step 3) {
                    val tx=sx+s.dx
                    val ty=sy+s.dy
                    if(tx<0 || tx>=f.width-1 || ty<0 || ty>=f.height-1) continue
                    val a=byteValue(ref.y,sy*ref.width+sx).toFloat()
                    val b=samplePlane(f.y,f.width,tx,ty)
                    if(a<8 || a>247 || b<8 || b>247) continue
                    val error=abs(a-expected[b.roundToInt()])
                    bad+=((error-noise)/(noise+8f)).coerceIn(0f,1f)
                    count++
                }
            if(count==0) .5f else (1f-2.7f*bad/count).coerceIn(0f,1f)
        }
    }

    private fun hasDiversity(obs:List<Observation>):Boolean {
        // At least three distinct sampling phases spanning both spatial dimensions.
        // Collinear shifts along a diagonal cannot resolve a two-dimensional grid.
        val points=mutableListOf<Pair<Float,Float>>()
        for(o in obs) if(o.shift.correlation>=.68f && o.gain in .77f..1.3f) {
            val x=o.shift.dx-round(o.shift.dx)
            val y=o.shift.dy-round(o.shift.dy)
            val px=if(x<-.30f) x+1f else x
            val py=if(y<-.30f) y+1f else y
            if(points.none { abs(it.first-px)<.22f && abs(it.second-py)<.22f }) points.add(px to py)
        }
        for(i in 1 until points.size) for(j in i+1 until points.size)
            if(abs(points[i].first*points[j].second-points[i].second*points[j].first)>=.10f) return true
        return false
    }

    fun develop(frames:List<ComputationalFrame>, profile:String="Natural", strength:Float=.65f,
                digitalCrop:Float=1f, reconstruct:Boolean=false, cancelled:()->Boolean={false}):DevelopedBurst {
        require(frames.size in 1..8 && digitalCrop.isFinite() && digitalCrop>=1f && strength.isFinite())
        val ref=frames.first()
        val w=ref.width
        val h=ref.height
        require(w>=16 && h>=16 && w%2==0 && h%2==0 && w.toLong()*h<=4_194_304)
        require(frames.all { it.width==w && it.height==h && it.y.size==w*h && it.u.size==w*h/4 &&
            it.v.size==w*h/4 && it.dataSpace==ref.dataSpace })
        val started=System.nanoTime()
        val color=YuvColor(ref.dataSpace)
        val scene=Scene(ref)
        val noise=(5.0+sqrt(ref.iso.coerceIn(50,12800)/100.0)*2.1).toFloat().coerceAtMost(22f)
        val reference=BurstAlignment.pyramid(ref)
        val inputs=mutableListOf(Observation(ref,Registration(0f,0f,1f),1f,FloatArray(0),FloatArray(0)))
        val columns=(w+BLOCK-1)/BLOCK
        for(f in frames.drop(1)) {
            ensureActive(cancelled)
            val shift=BurstAlignment.register(reference,BurstAlignment.pyramid(f),cancelled) ?: continue
            val scale=gain(ref,f,shift,color) ?: continue
            // Map the normalized sample back into reference code values for motion tests in the same transfer function.
            val sameGray=FloatArray(256) { i -> color.gray(i.toFloat()) }
            val expected=FloatArray(256) { i ->
                val linear=sameGray[i]*scale
                val idx=sameGray.binarySearch(linear)
                if(idx>=0) idx.toFloat() else (-idx-1).coerceIn(0,255).toFloat()
            }
            if(!detailSurvives(ref,f,shift,expected)) continue
            inputs.add(Observation(f,shift,scale,expected,confidence(ref,f,shift,expected,noise)))
        }
        val alignmentMs=(System.nanoTime()-started)/1e6
        val sr=reconstruct && hasDiversity(inputs)
        val bracket=inputs.any { it.gain !in .78f..1.28f }
        val scale=if(sr) min(2f/digitalCrop,sqrt(4_194_304f/(w*h))).coerceAtLeast(1f) else 1f
        val ow=(w*scale).roundToInt()
        val oh=(h*scale).roundToInt()
        val image=IntArray(ow*oh)
        val sx=w/digitalCrop/ow
        val sy=h/digitalCrop/oh
        val left=w*.5f*(1-1f/digitalCrop)
        val top=h*.5f*(1-1f/digitalCrop)
        val style=profile.lower()
        require(style in setOf("natural","signature","neutral","vivid","night"))
        val power=strength.coerceIn(0f,1f)
        val field=if(style=="signature" && power>0f) SignatureField(ref,power) else null
        val tone=FloatArray(8193) { i ->
            val lum=i/4096f
            val lift=when(style) {
                "signature" -> .17f
                "night" -> .055f
                "natural" -> .055f
                "vivid" -> -.05f
                else -> 0f
            }*scene.shadows*power
            val contrast=when(style) { "vivid" -> .17f; "signature" -> .075f; else -> 0f }*power
            val edited=lum*(1f+(lift+contrast*(lum-.21f))*(1f-lum).coerceAtLeast(0f))
            val knee=if(bracket) .72f else 1f
            val rolled=if(edited<=knee) edited else knee+(1f-knee)*(1f-exp(-(edited-knee)/max(.001f,1f-knee)))
            if(lum<.0001f) 1f else rolled/lum
        }
        val saturation=when(style) { "vivid" -> .18f; "signature" -> .065f; "night" -> -.055f; else -> 0f }*power
        val halfW=w/2
        val maxX=Math.nextDown((w-1).toFloat())
        val maxY=Math.nextDown((h-1).toFloat())
        val maxU=Math.nextDown((halfW-1).toFloat())
        val maxV=Math.nextDown((h/2-1).toFloat())
        val inspectHot=style=="night" || (ref.iso>=600 && scene.shadows>.42f)
        var correctedHot=0L
        var rejectedPixels=0L
        var considered=0L
        for(row in 0 until oh) {
            if(row%12==0) ensureActive(cancelled)
            val y=(top+(row+.5f)*sy-.5f).coerceIn(0f,maxY)
            for(col in 0 until ow) {
                val x=(left+(col+.5f)*sx-.5f).coerceIn(0f,maxX)
                var baseY=samplePlane(ref.y,w,x,y)
                var defective=false
                if(inspectHot && baseY>218f && inputs.size>=3 && x>1f && y>1f && x<maxX-1 && y<maxY-1) {
                    // Keep compact genuine light sources unless two independently aligned observations contradict the reference.
                    val ix=x.roundToInt()
                    val iy=y.roundToInt()
                    val i=iy*w+ix
                    val neighbors=max(max(byteValue(ref.y,i-1),byteValue(ref.y,i+1)),max(byteValue(ref.y,i-w),byteValue(ref.y,i+w)))
                    if(baseY>neighbors+70) {
                        var seenDark=0
                        var sum=0f
                        for(k in 1 until inputs.size) {
                            val o=inputs[k]
                            val tx=ix+o.shift.dx
                            val ty=iy+o.shift.dy
                            if(o.gain !in .85f..1.15f || tx<1 || tx>=maxX-1 || ty<1 || ty>=maxY-1) continue
                            val at=ty.roundToInt()*w+tx.roundToInt()
                            val plane=o.frame.y
                            var peak=0
                            for(vv in -1..1) for(uu in -1..1) peak=max(peak,byteValue(plane,at+vv*w+uu))
                            if(peak<=neighbors+15) { seenDark++;sum+=samplePlane(plane,w,tx,ty) }
                        }
                        if(seenDark>=2) {baseY=sum/seenDark;defective=true;correctedHot++}
                    }
                }
                val cell=(y.toInt()/BLOCK)*columns+x.toInt()/BLOCK
                val baseU=samplePlane(ref.u,halfW,(x*.5f-.25f).coerceIn(0f,maxU),(y*.5f-.25f).coerceIn(0f,maxV))
                val baseV=samplePlane(ref.v,halfW,(x*.5f-.25f).coerceIn(0f,maxU),(y*.5f-.25f).coerceIn(0f,maxV))
                var red=0f
                var green=0f
                var blue=0f
                var total=0f
                var hasLocalSupport=false
                var r0=0f
                var g0=0f
                var b0=0f
                for(k in inputs.indices) {
                    val o=inputs[k]
                    val tx=x+o.shift.dx
                    val ty=y+o.shift.dy
                    if(tx<0f || ty<0f || tx>maxX || ty>maxY) continue
                    if(k>0) considered++
                    val f=o.frame
                    val refFrame=k==0
                    val measured=if(refFrame) baseY else samplePlane(f.y,w,tx,ty)
                    val bracketSample=o.gain !in .78f..1.28f
                    val du=(tx*.5f-.25f).coerceIn(0f,maxU)
                    val dv=(ty*.5f-.25f).coerceIn(0f,maxV)
                    val u=if(refFrame) baseU else samplePlane(f.u,halfW,du,dv)
                    val v=if(refFrame) baseV else samplePlane(f.v,halfW,du,dv)
                    var weight=1f
                    if(!refFrame) {
                        val diff=abs(baseY-o.expected[measured.roundToInt()])
                        val residual=if(bracketSample && baseY>246 && o.gain>1.3f && measured>70) .93f else
                            (1f-(diff-noise).coerceAtLeast(0f)/(noise+10f)).coerceIn(0f,1f)
                        val chromaDelta=(abs(u-baseU)+abs(v-baseV))*(if(bracketSample) .55f else 1f)
                        val chromaWeight=(1f-(chromaDelta-14f).coerceAtLeast(0f)/20f).coerceIn(0f,1f)
                        weight=o.confidence[cell]*residual*chromaWeight
                        if(weight<.035f) { rejectedPixels++;continue }
                        // A clipped auxiliary frame cannot contribute highlight or shadow detail.
                        if (measured>248f && baseY<243f || measured<6f && baseY>12f) continue
                    }
                    val hdrWeight=if(bracket && refFrame && baseY>232f)
                        (1f-(baseY-232f)/23f).coerceAtLeast(.035f) else 1f
                    var code=measured
                    if(sr) {
                        val nx=tx.roundToInt()
                        val ny=ty.roundToInt()
                        val wx=(1f-abs(tx-nx)/.68f).coerceIn(0f,1f)
                        val wy=(1f-abs(ty-ny)/.68f).coerceIn(0f,1f)
                        val closeness=wx*wy
                        if(!(refFrame && defective)) code=byteValue(f.y,ny*w+nx).toFloat()
                        weight*=closeness*closeness
                    }
                    val yy=(code-color.lumaOffset)*color.lumaScale
                    val cb=u-128f
                    val cr=v-128f
                    val rr=color.linear(yy+color.rv*cr)*o.gain
                    val gg=color.linear(yy-color.gu*cb-color.gv*cr)*o.gain
                    val bb=color.linear(yy+color.bu*cb)*o.gain
                    weight*=hdrWeight
                    if(!refFrame && weight>.015f) hasLocalSupport=true
                    if(refFrame && sr) {
                        val original=(baseY-color.lumaOffset)*color.lumaScale
                        r0=color.linear(original+color.rv*cr)
                        g0=color.linear(original-color.gu*cb-color.gv*cr)
                        b0=color.linear(original+color.bu*cb)
                    }
                    red+=weight*rr;green+=weight*gg;blue+=weight*bb;total+=weight
                }
                if(sr) { // Stabilize uncovered phases and moving features with bilinear reference pixels.
                    if(!hasLocalSupport) { red=0f;green=0f;blue=0f;total=0f }
                    val baseWeight=(.55f-total).coerceIn(.045f,.55f)
                    red+=baseWeight*r0;green+=baseWeight*g0;blue+=baseWeight*b0;total+=baseWeight
                }
                red/=total;green/=total;blue/=total
                if(field!=null) {
                    red*=field.redGain
                    blue*=field.blueGain
                }
                val lum=.2126f*red+.7152f*green+.0722f*blue
                val factor=tone[(lum*4096).toInt().coerceIn(0,tone.lastIndex)]*(field?.exposure(x,y,baseY/255f) ?: 1f)
                val likelySkin=baseV in 136f..173f && baseU in 82f..126f
                val sat=1f+saturation*(if(likelySkin) .25f else 1f)
                val peak=max(red,max(green,blue))*factor
                // Compress colored highlights toward neutral to stay in the output gamut.
                val room=if(peak>1 && peak>lum*factor) ((1f-lum*factor)/(peak-lum*factor)).coerceIn(0f,1f) else 1f
                val s=sat*room
                val r=encoded((lum+s*(red-lum))*factor)
                val g=encoded((lum+s*(green-lum))*factor)
                val b=encoded((lum+s*(blue-lum))*factor)
                image[row*ow+col]=(-0x1000000) or (r shl 16) or (g shl 8) or b
            }
        }
        val totalMs=(System.nanoTime()-started)/1e6
        val model=if(sr) "phase-diverse shift-and-add" else if(inputs.size>1) "registered temporal fusion" else "single YUV reference"
        val offsets=inputs.joinToString { String.format(Locale.US,"(%.2f,%.2f; r=%.2f; gain=%.2f)",it.shift.dx,it.shift.dy,it.shift.correlation,it.gain) }
        val diagnostics=String.format(Locale.US,
            "YUV420 SDR · %s · %s · %d/%d frames · %dx%d → %dx%d · crop %.3fx · bracket %s · motion/occlusion rejected %.1f%% · hot outliers %d · dark %.1f%% · clipped %.1f%% · gradient %.1f · align %.1f ms · render %.1f ms · CPU · %s",
            style,model,inputs.size,frames.size,w,h,ow,oh,digitalCrop,bracket,100.0*rejectedPixels/max(1L,considered),correctedHot,
            100f*scene.shadows,100f*scene.clipped,scene.texture,alignmentMs,totalMs-alignmentMs,offsets)
        return DevelopedBurst(ow,oh,image,if(field==null) diagnostics else "$diagnostics\n${field.description}")
    }
}
