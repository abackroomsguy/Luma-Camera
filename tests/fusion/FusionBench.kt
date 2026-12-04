package dev.a55.lens

import java.io.File
import java.util.Locale
import java.util.Random
import kotlin.math.*

private const val W=256
private const val H=192
private val phases=listOf(0.0 to 0.0,.50 to .0,.0 to .50,.50 to .50,-1.25 to .25)
private val hdrExposures=listOf(1.0,1.0,.40,1.0,1.8)

private fun srgb(v:Double)=(if(v<=.0031308) 12.92*v else 1.055*v.pow(1/2.4)-.055)*255
private fun linear(v:Double)=(if(v/255<=.04045) v/255/12.92 else ((v/255+.055)/1.055).pow(2.4))

/** Continuous target so the high-resolution reference is independent of every generated exposure. */
private fun chart(x:Double,y:Double,frame:Int=0):Double {
    val lx=x.coerceIn(0.0,W-1.0)
    val ly=y.coerceIn(0.0,H-1.0)
    if(ly in 102.0..132.0 && lx in 12.0..111.0) {
        val bx=18+frame*10
        return if (lx>bx && lx<bx+16 && ly>110 && ly<125) 207.0 else 64.0
    }
    if(lx in 16.0..111.0 && ly in 142.0..178.0) return 94.0
    if(lx in 118.0..233.0 && ly in 142.0..178.0) return 235.0+(lx-118)*.36
    val dx=lx-63
    val dy=ly-55
    if(dx*dx+dy*dy<41*41) return 130+67*sin(atan2(dy,dx)*22)
    if(lx>130 && ly<92) return 125+42*sin(2*PI*(.29*lx+.08*ly))+15*cos(2*PI*.11*ly)
    return 102+22*cos(lx*.11)+21*sin(ly*.17)+
        (if((floor(lx/10).toInt()+floor(ly/13).toInt())%2==0) 32 else 0)+17*sin((lx+ly)*.48)
}

private fun frames(noise:Double,bracket:Boolean=false,move:Boolean=false,w:Int=W,h:Int=H,
                   offsets:List<Pair<Double,Double>> = phases):List<ComputationalFrame> {
    return offsets.mapIndexed { i,(dx,dy) ->
        val rng=Random(90210L+i)
        val exp=if(bracket) hdrExposures[i%hdrExposures.size] else 1.0
        val samples=ByteArray(w*h) { k ->
            val px=(k%w-dx)*W/w
            val py=(k/w-dy)*H/h
            val signal=linear(chart(px,py,if(move)i else 0))*exp
            (srgb(signal)+rng.nextGaussian()*noise).roundToInt().coerceIn(0,255).toByte()
        }
        val uv=ByteArray(w*h/4){128.toByte()}
        ComputationalFrame(w,h,samples,uv,uv,1000000000L+i*50000000L,(exp*10000000).toLong(),400,0,0)
    }
}

private fun psnr(region:Iterable<Int>, sample:(Int)->Double, truth:(Int)->Double):Double {
    var count=0
    var error=0.0
    for(i in region) {
        val delta=sample(i)-truth(i)
        error+=delta*delta
        count++
    }
    return 10*log10(255.0*255.0/(error/count).coerceAtLeast(.0001))
}

private fun region(x1:Int,y1:Int,x2:Int,y2:Int,w:Int=W)=
    (y1 until y2).flatMap { row -> (x1 until x2).map { col -> row*w+col } }

private fun ppm(file:File,w:Int,h:Int,pixel:(Int)->Int) {
    file.outputStream().buffered().use { out ->
        out.write("P6\n$w $h\n255\n".toByteArray())
        for(i in 0 until w*h) {
            val p=pixel(i)
            out.write((p ushr 16) and 255);out.write((p ushr 8) and 255);out.write(p and 255)
        }
    }
}

private fun gray(v:Double)=(v.roundToInt().coerceIn(0,255)*0x10101) or -0x1000000

fun main(args:Array<String>) {
    Locale.setDefault(Locale.US)
    val dest=args.firstOrNull()?.let { File(it).also { f -> f.mkdirs() } }
    val raw=frames(7.0,move=true)
    val base=raw[0]
    val result=BurstFusion.develop(raw,profile="neutral",strength=0f)
    val px:(Int)->Double={ (result.argb[it] and 255).toDouble() }
    val orig:(Int)->Double={ byteValue(base.y,it).toDouble() }
    val truth:(Int)->Double={ chart((it%W).toDouble(),(it/W).toDouble()).coerceIn(0.0,255.0) }
    val static=region(21,147,105,173)
    val action=region(15,107,81,128)
    val naive:(Int)->Double={ idx ->
        val x=(idx%W).toFloat()
        val y=(idx/W).toFloat()
        raw.indices.map { i ->
            samplePlane(raw[i].y,W,x+phases[i].first.toFloat(),y+phases[i].second.toFloat()).toDouble()
        }.average()
    }
    val baseStatic=psnr(static,orig,truth)
    val fusedStatic=psnr(static,px,truth)
    val naiveAction=psnr(action,naive,truth)
    val protectedAction=psnr(action,px,truth)
    println(result.diagnostics)
    println("Static flat patch PSNR base=%.3f dB fusion=%.3f dB".format(baseStatic,fusedStatic))
    println("Moving patch PSNR base=%.3f dB aligned-average=%.3f dB fusion=%.3f dB".format(psnr(action,orig,truth),naiveAction,protectedAction))
    check(fusedStatic>baseStatic+1) { "No static denoising gain" }
    check(protectedAction>naiveAction+3) { "Moving subject ghosting" }
    // Bracketed highlight ramp exceeds the reference exposure's clipping point.
    val hdr=BurstFusion.develop(frames(1.5,bracket=true),profile="neutral",strength=0f)
    val hi1=region(183,148,190,170)
    val hi2=region(218,148,225,170)
    fun mean(p:List<Int>)=p.map { hdr.argb[it] and 255 }.average()
    check(hdr.diagnostics.contains("bracket true"))
    println("Clipped reference ramp 255→255; fused two patch means %.2f→%.2f".format(mean(hi1),mean(hi2)))
    check(mean(hi2)>mean(hi1)+.7)

    val detail=frames(.6)
    val sr=BurstFusion.develop(detail,profile="neutral",strength=0f,reconstruct=true)
    check(sr.width==2*W && sr.height==2*H && sr.diagnostics.contains("phase-diverse"))
    val hiRes=region(270,12,454,166,sr.width)
    fun x(i:Int)=((i%sr.width)+.5)/2-.5
    fun y(i:Int)=((i/sr.width)+.5)/2-.5
    val independentTruth:(Int)->Double={chart(x(it),y(it))}
    val interpolation:(Int)->Double={samplePlane(detail[0].y,W,x(it).toFloat(),y(it).toFloat()).toDouble()}
    val interpolated=psnr(hiRes,interpolation,independentTruth)
    val reconstructed=psnr(hiRes,{(sr.argb[it] and 255).toDouble()},independentTruth)
    println(sr.diagnostics)
    println("Subpixel chart 2x PSNR bilinear=%.3f dB reconstruction=%.3f dB".format(interpolated,reconstructed))
    check(reconstructed>interpolated+.1) { "No measured gain on known sampling phases" }
    // Validate a real failure mode: broad edges can still align on a heavily defocused frame.
    val blur=ByteArray(W*H){ i ->
        val x=(i%W).coerceIn(3,W-4)
        val y=(i/W).coerceIn(3,H-4)
        var sum=0
        for(ky in -3..3)for(kx in -3..3)sum+=byteValue(base.y,(y+ky)*W+x+kx)
        (sum/49).toByte()
    }
    val rejectedBlur=BurstFusion.develop(listOf(base,base.copy(y=blur)),profile="neutral")
    check(rejectedBlur.diagnostics.contains("1/2 frames")) { "Severely defocused input accepted" }
    val repeated=List(3){base}
    val stuck=(156*W+59)
    val damaged=base.y.copyOf().also { it[stuck]=(-1).toByte() }
    val repaired=BurstFusion.develop(listOf(base.copy(y=damaged),base,base),profile="night",strength=0f)
    check(abs((repaired.argb[stuck] and 255)-94)<20)
    val star=BurstFusion.develop(List(3){ base.copy(y=damaged) },profile="night",strength=0f)
    check((star.argb[stuck] and 255)>245)
    // Full-range Rec.601 chart from eight known sRGB samples. Use constant blocks to avoid chroma-edge ambiguity.
    val palette=listOf(0x356692,0x92725a,0x4f823e,0xc84825,0x635387,0x858585,0xe2c24b,0x236b6c)
    val yc=ByteArray(W*H)
    val cb=ByteArray(W*H/4)
    val cr=ByteArray(W*H/4)
    for(ycRow in 0 until H)for(xc in 0 until W){
        val rgb=palette[xc/(W/8)]
        val r=(rgb ushr 16) and 255
        val g=(rgb ushr 8) and 255
        val b=rgb and 255
        val l=.299*r+.587*g+.114*b
        yc[ycRow*W+xc]=l.roundToInt().toByte()
        cb[(ycRow/2)*(W/2)+xc/2]=((b-l)/1.772+128).roundToInt().toByte()
        cr[(ycRow/2)*(W/2)+xc/2]=((r-l)/1.402+128).roundToInt().toByte()
    }
    val colors=BurstFusion.develop(listOf(base.copy(y=yc,u=cb,v=cr)),profile="Neutral",strength=0f)
    var colorError=0
    for(i in palette.indices){
        val out=colors.argb[H/2*W+i*(W/8)+W/16]
        for(shift in listOf(16,8,0)) colorError=max(colorError,abs(((out ushr shift) and 255)-((palette[i] ushr shift) and 255)))
    }
    println("Neutral sRGB color patches max channel error $colorError code values (8-bit)")
    check(colorError<=2)
    val still=BurstFusion.develop(repeated,profile="natural",reconstruct=true)
    check(still.width==W && !still.diagnostics.contains("phase-diverse"))
    val flat=base.copy(y=ByteArray(W*H){127})
    val fallback=BurstFusion.develop(listOf(base,flat),profile="neutral")
    check(fallback.diagnostics.contains("1/2 frames"))
    try { BurstFusion.develop(raw,cancelled={true});error("No cancellation") }
    catch(_:java.util.concurrent.CancellationException) { }
    dest?.let {
        ppm(File(it,"fusion-reference.ppm"),W,H){ i -> gray(orig(i)) }
        ppm(File(it,"fusion-result.ppm"),W,H){ i -> result.argb[i] }
        ppm(File(it,"fusion-naive.ppm"),W,H){ i ->
            val idx=(i/W).coerceIn(2,H-3)*W+(i%W).coerceIn(3,W-3)
            gray(naive(idx))
        }
        ppm(File(it,"fusion-truth.ppm"),W,H){ i -> gray(truth(i)) }
        ppm(File(it,"sr-interpolation.ppm"),sr.width,sr.height){ i ->
            gray(samplePlane(detail[0].y,W,x(i).toFloat().coerceIn(0f,W-1.001f),y(i).toFloat().coerceIn(0f,H-1.001f)).toDouble()) }
        ppm(File(it,"sr-result.ppm"),sr.width,sr.height){ i -> sr.argb[i] }
        ppm(File(it,"sr-truth.ppm"),sr.width,sr.height){ i -> gray(independentTruth(i)) }
    }
    if(args.contains("--timing")) {
        val s=frames(4.0,move=true,w=1920,h=1440,offsets=phases.take(3))
        repeat(2) { println("1920x1440 temporal bench "+BurstFusion.develop(s,profile="Signature").diagnostics) }
    }
    println("PASS exposure, motion masks, sample reconstruction, blur rejection, night outlier and persistent point, color, flat-frame fallback, cancellation")
}
