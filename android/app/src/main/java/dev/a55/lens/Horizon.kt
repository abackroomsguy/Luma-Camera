package dev.a55.lens

import kotlin.math.*

/** Gravity in natural device coordinates, sampled at the camera frame time. */
internal class Horizon {
    private val times = LongArray(96)
    private val angles = FloatArray(times.size)
    private var head = 0
    private var count = 0

    @Volatile private var midpointNs = 0L

    @Synchronized fun reset() { count = 0; midpointNs = 0L }

    // Camera2 timestamps mark exposure start of the first row. Estimate the
    // middle row's exposure midpoint from the latest completed capture.
    fun timing(exposure:Long, skew:Long) {
        midpointNs = (exposure.coerceIn(0L,50_000_000L)+skew.coerceIn(0L,50_000_000L))/2
    }

    fun frameCorrection(timestamp:Long, displayDegrees:Int, realtime:Boolean) =
        correction(if(realtime) timestamp+midpointNs else Long.MAX_VALUE,displayDegrees)

    @Synchronized fun sample(time:Long, x:Float, y:Float, accelerometer:Boolean=false) {
        // Looking straight up or down gives no observable horizon. Hold the last good roll.
        if (x*x+y*y < .025f || !x.isFinite() || !y.isFinite()) return
        val dt = time - times[head]
        if (count > 0 && dt <= 0) return
        val raw = atan2(x,y)
        val angle = if (count == 0 || dt > 250_000_000L) raw else {
            val delta = raw - angles[head]
            val alpha = if (accelerometer) 1f-exp(-dt/65_000_000f) else 1f
            angles[head] + atan2(sin(delta),cos(delta))*alpha
        }
        head = (head+1)%times.size
        count = min(count+1,times.size)
        times[head] = time
        angles[head] = angle
    }

    @Synchronized fun correction(time:Long, displayDegrees:Int):Float {
        if (count == 0) return 0f
        var i = head
        var angle = angles[i]
        if (time < times[i] && time >= times[head]-500_000_000L) {
            for (k in 1 until count) {
                val prev = (i+times.size-1)%times.size
                if (time >= times[prev]) {
                    val f = (time-times[prev]).toFloat()/(times[i]-times[prev])
                    angle = angles[prev]+f*(angles[i]-angles[prev])
                    break
                }
                i = prev
                angle = angles[i]
            }
        }
        return Math.toRadians(displayDegrees.toDouble()).toFloat()-angle
    }

    companion object {
        // Fit the output diagonal inside the short source edge at every roll angle.
        // Includes a small texture sampling margin. The zoom stays constant across turns.
        fun inset(sourceAspect:Float, viewAspect:Float):Float =
            1.002f * hypot(viewAspect,1f) / min(1f,sourceAspect) *
                min(1f,sourceAspect/viewAspect)
    }
}

/** Shutter priority. Seed exposure from Camera2 AE, then meter ungraded RGB. */
internal class HorizonExposure(
    denominator:Int,
    private val isoRange:IntRange,
    private val timeRange:LongRange,
    initialNs:Long,
    initialIso:Int
) {
    private val cap = (1_000_000_000L/denominator).coerceIn(timeRange)
    var ns = cap
        private set
    var iso = isoRange.first
        private set

    init { expose(initialNs.toDouble()*initialIso) }

    private fun expose(product:Double) {
        // At minimum ISO use an even shorter exposure to protect bright scenes.
        ns = (product/isoRange.first).roundToLong().coerceIn(timeRange.first,cap)
        iso = (product/ns).roundToInt().coerceIn(isoRange)
    }

    fun adjust(luma:Float, ev:Float):Boolean {
        if (!luma.isFinite() || luma<0f) return false
        val error = (2.1*log2(105.0/max(4.0,luma.toDouble()))+ev).coerceIn(-2.0,2.0)
        if (abs(error)<.16) return false
        val beforeNs=ns
        val beforeIso=iso
        expose(ns.toDouble()*iso*2.0.pow(error*.55))
        return beforeNs!=ns || beforeIso!=iso
    }
}
