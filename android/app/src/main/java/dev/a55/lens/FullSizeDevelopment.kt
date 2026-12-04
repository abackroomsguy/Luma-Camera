package dev.a55.lens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import kotlin.math.*

internal data class FullSizeResult(
    val bitmap: Bitmap,
    val confidence: Float,
    val rotation: Int,
    val dx: Float,
    val dy: Float,
    val elapsedMs: Long
)

/** Upright ISP JPEG detail with low-frequency color and exposure from the sensor-order development. */
internal object FullSizeDevelopment {
    internal class Registration(val score: Double, val rotation: Int, val dx: Int, val dy: Int, val scale: Float)
    private const val GRID = 72
    private const val MAX_PIXELS = 52_000_000L
    private fun luma(p: Int) = (((p shr 16 and 255)*54 + (p shr 8 and 255)*183 + (p and 255)*19) shr 8)
    private val toLinear = IntArray(256) {
        val x=it/255.0
        ((if (x<.04045) x/12.92 else ((x+.055)/1.055).pow(2.4))*65535).roundToInt()
    }
    private val toSrgb = IntArray(65536) {
        val x=it/65535.0
        ((if (x<.0031308) x*12.92 else 1.055*x.pow(1/2.4)-.055)*255).roundToInt().coerceIn(0,255)
    }

    private fun grid(input: Bitmap, crop: Float): IntArray {
        val w=(input.width/crop).roundToInt().coerceIn(1,input.width)
        val h=(input.height/crop).roundToInt().coerceIn(1,input.height)
        val left=(input.width-w)/2
        val top=(input.height-h)/2
        // A single bilinear downscale takes a handful of point samples per grid
        // cell. Multiple half-size low-pass steps avoid aliasing native JPEG detail
        // into the registration signal. The largest scratch image is 288² ARGB.
        val size=min(GRID*4,min(w,h)).coerceAtLeast(GRID)
        var scaled=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        return try {
            Canvas(scaled).drawBitmap(input,Rect(left,top,left+w,top+h),Rect(0,0,size,size),
                Paint(Paint.FILTER_BITMAP_FLAG))
            while (scaled.width>GRID) {
                val next=max(GRID,scaled.width/2)
                val smaller=Bitmap.createScaledBitmap(scaled,next,next,true)
                scaled.recycle()
                scaled=smaller
            }
            IntArray(GRID*GRID).also { scaled.getPixels(it,0,GRID,0,0,GRID,GRID) }
        } finally { scaled.recycle() }
    }

    private fun orient(original: IntArray,degrees: Int): IntArray {
        if (degrees==0) return original
        return IntArray(GRID*GRID) { k ->
            val x=k%GRID
            val y=k/GRID
            val end=GRID-1
            original[when(degrees) {
                90 -> (end-x)*GRID+y
                180 -> (end-y)*GRID+end-x
                else -> x*GRID+end-y
            }]
        }
    }

    private class Fingerprint(pixels: IntArray) {
        val light=IntArray(pixels.size) { luma(pixels[it]) }
        val gx=FloatArray(pixels.size)
        val gy=FloatArray(pixels.size)
        init {
            for(y in 2 until GRID-2) for(x in 2 until GRID-2) {
                val k=y*GRID+x
                gx[k]=(light[k+2]-light[k-2]).toFloat()
                gy[k]=(light[k+2*GRID]-light[k-2*GRID]).toFloat()
            }
        }
    }

    private fun score(a: Fingerprint,b: Fingerprint,dx: Int,dy: Int,scale: Float,strict: Boolean): Double {
        val mid=(GRID-1)*.5f
        var energyA=0.0
        var energyB=0.0
        var agreement=0.0
        val strength=if(strict) DoubleArray(4) else null
        val energy=if(strict) DoubleArray(4) else null
        val stride=if(strict) 1 else 3
        for (y in 7 until GRID-7 step stride) {
            val yy=((y-mid)*scale+mid+dy).roundToInt()
            for(x in 7 until GRID-7 step stride) {
                val xx=((x-mid)*scale+mid+dx).roundToInt()
                val i=y*GRID+x
                val j=yy*GRID+xx
                val ax=a.gx[i];val ay=a.gy[i]
                val bx=b.gx[j];val by=b.gy[j]
                val aa=(ax*ax+ay*ay).toDouble()
                val bb=(bx*bx+by*by).toDouble()
                val ab=(ax*bx+ay*by).toDouble()
                energyA+=aa;energyB+=bb;agreement+=ab
                if (strength!=null && energy!=null) {
                    val section=(if(y>=mid) 2 else 0)+(if(x>=mid) 1 else 0)
                    strength[section]+=ab
                    energy[section]+=sqrt(aa*bb)
                }
            }
        }
        val count=(GRID-14)*(GRID-14)/(stride*stride)
        if(min(energyA,energyB)<count*20) return 0.0
        if(energy!=null && strength!=null &&
            energy.indices.count { energy[it]>count*3 && strength[it]>.66*energy[it] }<3) return 0.0
        return agreement/sqrt(energyA*energyB)
    }

    internal fun register(jpeg: IntArray, ref: IntArray, jpegAspect: Double, refAspect: Double,
                          preferredRotation: Int=0): Registration? {
        val base=Fingerprint(jpeg)
        val matches=mutableListOf<Registration>()
        val first=((preferredRotation%360)+360)%360
        for(rotation in listOf(first,0,90,180,270).distinct().filter { it%90==0 }) {
            val ratio=if(rotation%180==0) refAspect else 1/refAspect
            if (abs(ln(jpegAspect/ratio))>.09) continue
            val src=Fingerprint(orient(ref,rotation))
            for(scale in floatArrayOf(.96f,1f,1.04f)) {
                for (dy in -3..3) for(dx in -3..3) {
                    val s=score(base,src,dx,dy,scale,false)
                    matches.add(Registration(s,rotation,dx,dy,scale))
                }
            }
        }
        val best=matches.maxByOrNull { it.score } ?: return null
        if (best.score<.72) return null
        if (matches.any { (it.rotation!=best.rotation || abs(it.dx-best.dx)+abs(it.dy-best.dy)>3) &&
                it.score>best.score-.045 }) return null
        val confidence=score(base,Fingerprint(orient(ref,best.rotation)),best.dx,best.dy,best.scale,true)
        return if(confidence>=.70) Registration(confidence,best.rotation,best.dx,best.dy,best.scale) else null
    }

    private fun sample(array: IntArray,x: Float,y: Float,shift: Int): Float {
        val px=x.coerceIn(0f,(GRID-1).toFloat())
        val py=y.coerceIn(0f,(GRID-1).toFloat())
        val ix=px.toInt();val iy=py.toInt()
        val ex=min(ix+1,GRID-1);val ey=min(iy+1,GRID-1)
        val sx=px-ix;val sy=py-iy
        val tl=array[iy*GRID+ix] shr shift and 255
        val tr=array[iy*GRID+ex] shr shift and 255
        val bl=array[ey*GRID+ix] shr shift and 255
        val br=array[ey*GRID+ex] shr shift and 255
        return (tl+(tr-tl)*sx)*(1-sy)+(bl+(br-bl)*sx)*sy
    }

    /** Log-scale changes are estimated on corresponding low-pass pixels. Fine detail comes from JPEG. */
    private fun gains(jpeg: IntArray,src: IntArray,dev: IntArray,match: Registration): Array<IntArray> {
        val ref=orient(src,match.rotation)
        val developed=orient(dev,match.rotation)
        val mid=(GRID-1)*.5f
        val gain=Array(3){ IntArray(GRID*GRID) }
        for(y in 0 until GRID) for(x in 0 until GRID) {
            val k=y*GRID+x
            val xx=(x-mid)*match.scale+mid+match.dx
            val yy=(y-mid)*match.scale+mid+match.dy
            val valid=xx>=0 && yy>=0 && xx<GRID && yy<GRID
            var refLuma=0f
            for(c in 0..2) refLuma+=sample(ref,xx,yy,16-8*c)*when(c){0->.2126f;1->.7152f;else->.0722f}
            val gate=if(valid) ((70f-abs(luma(jpeg[k])-refLuma))/42f).coerceIn(0f,1f) else 0f
            for(c in 0..2) {
                val shift=16-8*c
                val a=toLinear[sample(ref,xx,yy,shift).roundToInt()]
                val b=toLinear[sample(developed,xx,yy,shift).roundToInt()]
                val ratio=((b+512f)/(a+512f)).coerceIn(.63f,1.58f)
                gain[c][k]=((1+(ratio-1)*gate)*4096).roundToInt()
            }
        }
        return gain
    }

    private fun layoutAxis(length:Int): Pair<IntArray,IntArray> {
        val indices=IntArray(length)
        val fractions=IntArray(length)
        for(i in 0 until length) {
            val pos=((i+.5f)*GRID/length-.5f).coerceIn(0f,(GRID-1).toFloat())
            indices[i]=min(pos.toInt(),GRID-2)
            fractions[i]=((pos-indices[i])*256).roundToInt()
        }
        return indices to fractions
    }

    private fun adjust(value:Int,gain:Int): Int {
        val linear=toLinear[value]
        val target=(linear*gain+2048) shr 12
        // Ease positive gains into the output white point to protect highlight texture.
        val headroom=65535-linear
        val change=target-linear
        val safe=if(change>0) linear+(change.toLong()*headroom/(headroom+change)).toInt() else target
        return toSrgb[safe.coerceIn(0,65535)]
    }

    fun compose(context:Context,source:Uri,reference:Bitmap,developed:Bitmap,crop:Float,
                sensorToUpright:Int,cancelled:()->Boolean={false}):FullSizeResult? {
        val start=System.nanoTime()
        if (!crop.isFinite() || crop<1 || cancelled() ||
            min(reference.width,reference.height)/crop<GRID ||
            abs(ln((reference.width.toDouble()/reference.height)/(developed.width.toDouble()/developed.height)))>.02)
            return null
        val decoder=ImageDecoder.createSource(context.contentResolver,source)
        var width=0
        var height=0
        val approx=ImageDecoder.decodeBitmap(decoder) { d,info,_ ->
            width=info.size.width;height=info.size.height
            d.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetSampleSize((max(width,height)/256).coerceAtLeast(1))
        }
        val jpeg=try {grid(approx,1f)} finally {approx.recycle()}
        val n=width.toLong()*height
        val runtime=Runtime.getRuntime()
        if(n<=0 || n>MAX_PIXELS || n*4+32L*1024*1024>runtime.maxMemory()-(runtime.totalMemory()-runtime.freeMemory()))
            return null
        val ref=grid(reference,crop)
        val match=register(jpeg,ref,width.toDouble()/height,reference.width.toDouble()/reference.height,sensorToUpright) ?: return null
        val gain=gains(jpeg,ref,grid(developed,crop),match)
        if(cancelled()) return null
        val bitmap=ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver,source)) { d,_,_ ->
            d.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired=true
            d.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
        }
        var keep=false
        try {
            val w=bitmap.width;val h=bitmap.height
            val (xi,xf)=layoutAxis(w)
            val (yi,yf)=layoutAxis(h)
            val strip=IntArray(w*min(h,24))
            val lineGains=Array(3){ IntArray(GRID) }
            for(top in 0 until h step 24) {
                if(cancelled()) return null
                val rows=min(24,h-top)
                bitmap.getPixels(strip,0,w,0,top,w,rows)
                for(row in 0 until rows) {
                    val y=top+row
                    val base=yi[y]*GRID
                    for(c in 0..2) for(i in 0 until GRID) {
                        val a=gain[c][base+i]
                        lineGains[c][i]=a+((gain[c][base+GRID+i]-a)*yf[y] shr 8)
                    }
                    val end=(row+1)*w
                    var x=0
                    for(k in row*w until end) {
                        val p=strip[k]
                        var out=-0x1000000
                        for(c in 0..2) {
                            val shift=16-8*c
                            val g=lineGains[c]
                            val i=xi[x]
                            val blended=g[i]+((g[i+1]-g[i])*xf[x] shr 8)
                            out=out or (adjust(p shr shift and 255,blended) shl shift)
                        }
                        strip[k]=out
                        x++
                    }
                }
                bitmap.setPixels(strip,0,w,0,top,w,rows)
            }
            keep=true
            return FullSizeResult(bitmap,match.score.toFloat(),match.rotation,match.dx.toFloat()/GRID,
                match.dy.toFloat()/GRID,(System.nanoTime()-start)/1_000_000)
        } finally { if(!keep) bitmap.recycle() }
    }
}
