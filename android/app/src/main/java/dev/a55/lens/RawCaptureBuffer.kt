package dev.a55.lens

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Copy all sensor samples, including margins, omitting row padding. Never change the reader's view. */
internal fun packRaw16(source:ByteBuffer,width:Int,height:Int,rowStride:Int,pixelStride:Int):ByteBuffer {
    require(width>0 && height>0 && pixelStride==2)
    val pixels=width.toLong()*height
    require(pixels<=16_777_216L)
    val rowBytes=width*2
    require(rowStride>=rowBytes && rowStride.toLong()*(height-1)+rowBytes<=source.remaining())
    val input=source.duplicate()
    val start=input.position()
    val output=ByteBuffer.allocateDirect((pixels*2).toInt()).order(ByteOrder.nativeOrder())
    if(rowBytes==rowStride) {
        input.limit(start+output.capacity())
        output.put(input)
    } else for(row in 0 until height) {
        val position=start+row*rowStride
        input.limit(position+rowBytes)
        input.position(position)
        output.put(input)
    }
    output.flip()
    return output
}
