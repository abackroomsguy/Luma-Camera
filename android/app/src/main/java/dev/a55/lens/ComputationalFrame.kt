package dev.a55.lens

/** Compact 4:2:0 planes in the sensor buffer's orientation. Unknown sensor measurements are zero. */
data class ComputationalFrame(
    val width:Int, val height:Int, val y:ByteArray, val u:ByteArray, val v:ByteArray,
    val timestampNs:Long, val exposureNs:Long, val iso:Int, val compensation:Int, val dataSpace:Int
)
