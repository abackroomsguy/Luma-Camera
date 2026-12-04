package dev.a55.lens

import java.util.Locale
import kotlin.math.*

private val cfas=listOf(intArrayOf(0,1,2,3),intArrayOf(1,0,3,2),intArrayOf(1,3,0,2),intArrayOf(3,1,2,0))
private val gains=floatArrayOf(1.7f,1.05f,.97f,1.4f)
private val black=floatArrayOf(53f,129f,82f,196f)
private const val white=3970

private fun scene(x:Int,y:Int,c:Int):Float {
    if(y<90) {
        val edge=x>y*.35+68
        return (if(edge) .61f else .084f)*floatArrayOf(.94f,.99f,1.025f)[c]
    }
    return (.27+.077*sin(.053*x+.006*y+c)+.05*cos(.035*y-c)).toFloat()
}

private fun known(x:Int,y:Int,c:Int,shading:Boolean):Float =
    if(shading) 1f+.24f*(x/319f)+.20f*(y/239f)+.11f*(x/319f)*(y/239f)+.02f*c else 1f

private fun fixture(pattern:IntArray,w:Int=320,h:Int=240,shading:Boolean=true):RawMosaic {
    val data=ShortArray(w*h)
    for(y in 0 until h) for(x in 0 until w) {
        val p=(y%2)*2+x%2
        val ch=pattern[p]
        val component=if(ch==0)0 else if(ch==3)2 else 1
        val signal=scene(x,y,component)/gains[ch]/known(x,y,ch,shading)
        data[y*w+x]=(black[p]+(white-black[p])*signal).roundToInt().toShort()
    }
    val map=if(shading) FloatArray(16){ j -> known((j/4%2)*(w-1),(j/8)*(h-1),j%4,true) } else FloatArray(0)
    return RawMosaic(w,h,data,pattern,black,white,gains,floatArrayOf(1f,0f,0f,0f,1f,0f,0f,0f,1f),
        if(shading) 2 else 0,if(shading) 2 else 0,map)
}

private fun srgb(v:Float)=255*(if(v<.0031308f) 12.92*v else 1.055*v.toDouble().pow(1/2.4)-.055)
private fun psnr(image:RawDeveloped):Double {
    var error=0.0
    var count=0
    for(y in 3 until image.height-3)for(x in 3 until image.width-3) {
        if(y+2 in 87..93) continue
        val rgb=image.argb[y*image.width+x]
        for(c in 0..2) {
            val value=(rgb ushr (8*(2-c))) and 255
            error+=(value-srgb(scene(x+2,y+2,c))).pow(2)
            count++
        }
    }
    return 10*log10(255.0*255.0/(error/count))
}

private fun meanDifference(a:IntArray,b:IntArray):Double {
    var sum=0L
    for(i in a.indices)for(shift in 0..16 step 8) sum+=abs(((a[i] ushr shift) and 255)-((b[i] ushr shift) and 255))
    return sum/(a.size*3.0)
}

private fun profiles(raw:RawMosaic) {
    val original=raw.samples.copyOf()
    val base=CameraRawDevelopment.develop(raw).argb
    val known=mutableSetOf<Int>()
    for(style in listOf("Neutral","Natural","Vivid","Luma Signature")) {
        val zero=CameraRawDevelopment.develop(raw,1f,style,0f)
        check(zero.argb.contentEquals(base)) { "Zero-strength $style shifted calibrated colors" }
        val half=CameraRawDevelopment.develop(raw,1f,style,.5f)
        val full=CameraRawDevelopment.develop(raw,1f,style,1f)
        check(full.diagnostics.contains("$style 100%"))
        check(known.add(full.argb.contentHashCode())) { "Profile had identical output to another profile" }
        val delta=meanDifference(base,full.argb)
        val halfDelta=meanDifference(base,half.argb)
        if(style=="Neutral") check(delta==0.0 && halfDelta==0.0)
        else {
            check(delta>.12 && halfDelta in delta*.35..delta*.65) { "Strength did not scale $style consistently" }
            check(full.diagnostics.contains("linear scene P05/50/95"))
            check(full.argb.all { (it and 255) in 1..254 && ((it ushr 8) and 255) in 1..254 && ((it ushr 16) and 255) in 1..254 })
        }
        println("Calibrated chart $style mean RGB change half=%.3f full=%.3f codes (8-bit)".format(halfDelta,delta))
    }
    check(original.contentEquals(raw.samples))
    val repeatA=CameraRawDevelopment.develop(raw,1f,"Luma Signature",.83f)
    val repeatB=CameraRawDevelopment.develop(raw,1f,"Signature",.83f)
    check(repeatA.argb.contentEquals(repeatB.argb))
    check(runCatching{CameraRawDevelopment.develop(raw,1f,"Surreal",1f)}.isFailure)
    check(runCatching{CameraRawDevelopment.develop(raw,1f,"Natural",Float.NaN)}.isFailure)
    check(runCatching{CameraRawDevelopment.develop(raw,1f,"Signature",1f){true}}.exceptionOrNull() is java.util.concurrent.CancellationException)
    check(CameraRawDevelopment.develop(raw,raw.width.toFloat(),"Signature",1f).argb.size==4)
    println("PASS calibrated Neutral, zero strength for all profiles, graded strength, determinism and source identity")
}

fun main() {
    Locale.setDefault(Locale.US)
    for((n,cfa) in cfas.withIndex()) {
        val raw=fixture(cfa)
        val index=raw.width*161+165
        val bad=raw.samples.copyOf().apply { set(index,white.toShort()) }
        val mapped=raw.copy(samples=bad,badSites=intArrayOf(index))
        val before=mapped.samples.copyOf()
        val bilinear=CameraRawDevelopment.render(mapped,1f,{false},false)
        val edge=CameraRawDevelopment.develop(mapped)
        check(mapped.samples.contentEquals(before)) { "Original sensor sample modified" }
        val base=psnr(bilinear)
        val measured=psnr(edge)
        println("CFA $n PSNR bilinear %.3f dB; edge-directed %.3f dB".format(base,measured))
        check(measured>base+.15 && measured>44) { "Insufficient match on calibrated chart" }
        val crop=CameraRawDevelopment.develop(mapped,2f)
        check(crop.width==edge.width/2 && crop.height==edge.height/2)
        val xx=edge.width/4
        val yy=edge.height/4
        check(crop.argb[0]==edge.argb[yy*edge.width+xx])
        val broken=mapped.copy(sensorToSrgb=FloatArray(9))
        check(runCatching {CameraRawDevelopment.develop(broken)}.isFailure)
        check(edge.diagnostics.contains("mapped defects 1") && edge.diagnostics.contains("shading 2x2"))
    }
    // Known CCM with red and blue rows exchanged checks channel matrix order.
    val raw=fixture(cfas[0])
    profiles(raw)
    val swap=raw.copy(sensorToSrgb=floatArrayOf(0f,0f,1f,0f,1f,0f,1f,0f,0f))
    val a=CameraRawDevelopment.develop(raw).argb
    val b=CameraRawDevelopment.develop(swap).argb
    check(a.indices.all { i -> ((a[i] ushr 16) and 255)==(b[i] and 255) && (a[i] and 255)==((b[i] ushr 16) and 255) })
    val out=CameraRawDevelopment.develop(raw.copy(shot=FloatArray(4){.0002f},read=FloatArray(4){.00002f}))
    check(out.diagnostics.contains("calibrated noise true"))
    check(runCatching {CameraRawDevelopment.develop(raw,cancelled={true})}.exceptionOrNull() is java.util.concurrent.CancellationException)
    val standard=fixture(cfas[0],1536,1024,false)
    repeat(2) {
        val first=System.nanoTime()
        CameraRawDevelopment.render(standard,1f,{false},false)
        val second=System.nanoTime()
        val developed=CameraRawDevelopment.develop(standard)
        val third=System.nanoTime()
        println("1536x1024 synthetic CPU bilinear %.1f ms; edge-directed %.1f ms".format((second-first)/1e6,(third-second)/1e6))
        println(developed.diagnostics)
    }
    println("PASS 4 CFAs, shading grid, uneven black levels and WB gains, hot map, CCM, source identity, crop, cancellation and singular calibration refusal")
}
