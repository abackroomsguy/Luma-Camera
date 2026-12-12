package dev.a55.lens

import kotlin.math.*

fun main() {
    val tracker = Horizon()
    for (display in listOf(0,90,180,270)) {
        tracker.reset()
        var t = 1_000_000_000L
        for (degree in -360..360) {
            val a = Math.toRadians(degree.toDouble()).toFloat()
            tracker.sample(t,sin(a),cos(a))
            if (degree > -360) {
                val roll = tracker.correction(t-5_000_000,display)
                val target = Math.toRadians(display-degree+.5).toFloat()
                check(abs(sin(roll-target))<.0001f && cos(roll-target)>.999f)
                for (aspect in listOf(.75f,4f/3,9f/16,16f/9)) {
                    for (view in listOf(9f/16,16f/9)) {
                        val scale=Horizon.inset(aspect,view)
                        check((abs(cos(roll))+abs(sin(roll))/view)*min(1f,view/aspect)/scale<=1f)
                        check((abs(cos(roll))+abs(sin(roll))*view)*min(1f,aspect/view)/scale<=1f)
                    }
                }
            }
            t+=10_000_000
        }
        val held=tracker.correction(Long.MAX_VALUE,display)
        tracker.sample(t,0f,0f)
        check(tracker.correction(Long.MAX_VALUE,display)==held)
    }
    println("PASS 4 display rotations, timestamp interpolation across turns, crop coverage, vertical hold")
}
