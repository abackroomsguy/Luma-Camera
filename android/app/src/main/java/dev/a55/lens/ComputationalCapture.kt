package dev.a55.lens

import android.media.Image
import android.os.Build
import android.os.PowerManager
import kotlin.math.*

data class ComputationalOptions(
    val mode:String="SMART", val hdr:Boolean=true, val night:Boolean=false, val motion:Float=-1f
)

internal fun copyYuv(image:Image):ComputationalFrame {
    val crop=image.cropRect
    require(crop.width()%2==0 && crop.height()%2==0 && crop.left%2==0 && crop.top%2==0)
    fun plane(index:Int):ByteArray {
        val p=image.planes[index]
        val shift=if (index==0) 0 else 1
        val w=crop.width() shr shift
        val h=crop.height() shr shift
        val stride=p.pixelStride
        val buf=p.buffer.duplicate()
        val offset=buf.position()+(crop.top shr shift)*p.rowStride+(crop.left shr shift)*stride
        val out=ByteArray(w*h)
        if (stride==1 && w==p.rowStride) {
            buf.position(offset)
            buf.get(out)
            return out
        }
        val scratch=if (stride!=1) ByteArray((w-1)*stride+1) else null
        for (row in 0 until h) {
            buf.position(offset+row*p.rowStride)
            if (scratch==null) buf.get(out,row*w,w) else {
                buf.get(scratch)
                val to=row*w
                for (col in 0 until w) out[to+col]=scratch[col*stride]
            }
        }
        return out
    }
    return ComputationalFrame(crop.width(),crop.height(),plane(0),plane(1),plane(2),image.timestamp,
        0L,0,0,if (Build.VERSION.SDK_INT>=33) image.dataSpace else 0)
}

/** The first exposure is always the user's normal reference. All values below are relative EV. */
internal fun exposureSchedule(frame:ComputationalFrame,options:ComputationalOptions,thermal:Int,canBracket:Boolean): List<Float> {
    if (thermal>=PowerManager.THERMAL_STATUS_SEVERE || options.motion>.68f) return listOf(0f)
    var shadows=0
    var highlights=0
    var samples=0
    // Include both legal-range and full-range luma in the conservative percentile thresholds.
    val stride=(frame.y.size/8192).coerceAtLeast(1)
    for (i in frame.y.indices step stride) {
        val y=frame.y[i].toInt() and 255
        if(y<48) shadows++
        if(y>=223) highlights++
        samples++
    }
    val dark=shadows>.48*samples || frame.iso>=600 || frame.exposureNs>=35_000_000L
    val highRange=shadows>.055*samples && highlights>.004*samples
    val maximum=options.mode.equals("MAXIMUM",true) || options.mode.equals("DESKTOP_ULTRA",true)
    val motion=options.motion.coerceAtLeast(0f)
    val count=when {
        thermal>=PowerManager.THERMAL_STATUS_MODERATE || motion>.38f -> 2
        options.night -> if (motion>.18f) 3 else 5
        maximum && (dark || highRange) -> 5
        maximum || dark || highRange -> 3
        else -> 2
    }
    val steps=MutableList(count){0f}
    if (options.hdr && canBracket && motion<.38f && highRange && count>=3) {
        steps[count-2]=-1.5f
        if(!options.night) steps[count-1]=1f else steps[count-1]=-1.5f
    } else if (options.night && canBracket && motion>=0f && options.motion in 0f..0.12f && dark && count>=3) {
        // Keep base-exposure references for moving subjects; supplement with a longer measurement.
        steps[count-1]=.67f
    }
    return steps
}
