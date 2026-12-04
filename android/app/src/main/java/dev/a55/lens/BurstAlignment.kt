package dev.a55.lens

import java.util.concurrent.CancellationException
import kotlin.math.*

internal fun ensureActive(cancelled: () -> Boolean) {
    if (cancelled()) throw CancellationException("Photographic development cancelled")
}

internal fun byteValue(bytes: ByteArray, index: Int) = bytes[index].toInt() and 255

internal fun samplePlane(bytes: ByteArray, width: Int, x: Float, y: Float): Float {
    // All callers clip to [0, width-1-epsilon] and [0, height-1-epsilon].
    val ix=x.toInt()
    val iy=y.toInt()
    val i=iy*width+ix
    val fx=x-ix
    val fy=y-iy
    val a=byteValue(bytes,i)
    val b=byteValue(bytes,i+1)
    val c=byteValue(bytes,i+width)
    val d=byteValue(bytes,i+width+1)
    return (a+(b-a)*fx)*(1f-fy)+(c+(d-c)*fx)*fy
}

internal data class LumaLevel(val width: Int, val height: Int, val y: ByteArray) {
    fun smaller(): LumaLevel {
        val w=width/2
        val h=height/2
        val reduced=ByteArray(w*h)
        for (row in 0 until h) for (col in 0 until w) {
            val i=row*2*width+col*2
            reduced[row*w+col]=((byteValue(y,i)+byteValue(y,i+1)+byteValue(y,i+width)+byteValue(y,i+width+1)+2)/4).toByte()
        }
        return LumaLevel(w,h,reduced)
    }
}

internal data class Registration(val dx: Float, val dy: Float, val correlation: Float)

internal object BurstAlignment {
    fun pyramid(frame: ComputationalFrame): List<LumaLevel> {
        val levels=mutableListOf(LumaLevel(frame.width,frame.height,frame.y))
        while (levels.size<4 && min(levels.last().width,levels.last().height)>=96) {
            levels.add(levels.last().smaller())
        }
        return levels
    }

    /** Correlate image gradients. Constant exposure offsets cancel, so brackets can register before fusion. */
    private fun score(ref: LumaLevel, other: LumaLevel, dx: Float, dy: Float, stride: Int): Float {
        val border=ceil(max(abs(dx),abs(dy))).toInt()+3
        var energyA=0.0
        var energyB=0.0
        var product=0.0
        var n=0
        val integer=dx==dx.toInt().toFloat() && dy==dy.toInt().toFloat()
        for (y in border until ref.height-border step stride) for (x in border until ref.width-border step stride) {
            val j=y*ref.width+x
            val v=byteValue(ref.y,j)
            if(v<7 || v>248) continue
            val ax=(byteValue(ref.y,j+1)-byteValue(ref.y,j-1)).coerceIn(-36,36)
            val ay=(byteValue(ref.y,j+ref.width)-byteValue(ref.y,j-ref.width)).coerceIn(-36,36)
            val bx: Float
            val by: Float
            if (integer) {
                val k=j+dy.toInt()*ref.width+dx.toInt()
                bx=(byteValue(other.y,k+1)-byteValue(other.y,k-1)).toFloat()
                by=(byteValue(other.y,k+ref.width)-byteValue(other.y,k-ref.width)).toFloat()
            } else {
                val sx=x+dx
                val sy=y+dy
                bx=samplePlane(other.y,other.width,sx+1,sy)-samplePlane(other.y,other.width,sx-1,sy)
                by=samplePlane(other.y,other.width,sx,sy+1)-samplePlane(other.y,other.width,sx,sy-1)
            }
            val gx=bx.coerceIn(-36f,36f)
            val gy=by.coerceIn(-36f,36f)
            energyA+=(ax*ax+ay*ay)
            energyB+=(gx*gx+gy*gy).toDouble()
            product+=(ax*gx+ay*gy).toDouble()
            n++
        }
        if (n<40 || min(energyA,energyB)<n*4.0) return -1f
        return (product/sqrt(energyA*energyB)).toFloat()
    }

    fun register(ref: List<LumaLevel>, other: List<LumaLevel>, cancelled: () -> Boolean): Registration? {
        var dx=0f
        var dy=0f
        var best=-1f
        for (level in ref.indices.reversed()) {
            ensureActive(cancelled)
            dx*=2f
            dy*=2f
            val centerX=dx
            val centerY=dy
            val reach=if(level==ref.lastIndex) 5 else 2
            val step=(min(ref[level].width,ref[level].height)/52).coerceIn(1,28)
            best=-1f
            for (oy in -reach..reach) for(ox in -reach..reach) {
                val x=centerX+ox
                val y=centerY+oy
                val ncc=score(ref[level],other[level],x,y,step)
                if (ncc>best) { best=ncc; dx=x;dy=y }
            }
        }
        if(best<.37f) return null
        // At quarter-pixel precision sample both axes together to resolve diagonal shifts.
        val centerX=dx
        val centerY=dy
        val step=(min(ref.first().width,ref.first().height)/80).coerceAtLeast(1)
        best=-1f
        for (j in -3..3) for (i in -3..3) {
            val x=centerX+i*.25f
            val y=centerY+j*.25f
            val ncc=score(ref.first(),other.first(),x,y,step)
            if (ncc>best) { best=ncc;dx=x;dy=y }
        }
        return if(best>=.43f) Registration(dx,dy,best) else null
    }
}
