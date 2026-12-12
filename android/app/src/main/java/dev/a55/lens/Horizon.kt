package dev.a55.lens

import kotlin.math.*

/** Gravity in natural device coordinates, sampled at the camera frame time. */
internal class Horizon {
    private val times = LongArray(96)
    private val angles = FloatArray(times.size)
    private var head = 0
    private var count = 0

    @Synchronized fun reset() { count = 0 }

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
