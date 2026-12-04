package dev.a55.lens
import java.nio.ByteBuffer
fun main() {
 for(stride in listOf(8,10,16)) {
     val b=ByteBuffer.allocate(4+stride*3+8)
     b.position(4)
     for(y in 0..3) for(x in 0..7) b.put(4+y*stride+x,(y*8+x).toByte())
     val out=packRaw16(b,4,4,stride,2)
     check(b.position()==4 && (0 until 32).all { out.get(it)==it.toByte() })
     check(out.isDirect)
 }
 val small=ByteBuffer.allocate(7)
 check(runCatching { packRaw16(small,2,2,4,2) }.isFailure)
 check(runCatching { packRaw16(small,1,1,1,1) }.isFailure)
 println("PASS RAW16 row padding, tight rows, source position, truncated data and pixel-stride rejection")
}
