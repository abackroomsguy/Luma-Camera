package dev.a55.lens

fun main() {
    val tracker=Horizon()
    tracker.sample(1_000_000_000L,0f,1f)
    tracker.sample(1_020_000_000L,1f,0f)
    tracker.timing(4_000_000L,16_000_000L)
    check(kotlin.math.abs(tracker.frameCorrection(1_000_000_000L,0,true)+Math.PI/4)<.001)
    for (speed in listOf(125,250,500)) {
        val exposure=HorizonExposure(speed,40..2500,10_670L..100_000_000L,20_000_000,120)
        check(exposure.ns==1_000_000_000L/speed)
        check(exposure.iso==120*speed/50)
        check(!exposure.adjust(105f,0f))
        repeat(20) { exposure.adjust(0f,0f) }
        check(exposure.iso==2500 && exposure.ns==1_000_000_000L/speed)
        repeat(20) { exposure.adjust(255f,0f) }
        check(exposure.iso==40 && exposure.ns==10_670L)
    }
    println("PASS shutter limits, bright and dark scenes, metering deadband and midpoint timing")
}
