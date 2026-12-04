package dev.luma.fullsizeprobe

import android.app.Activity
import android.graphics.*
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.util.Log
import dev.a55.lens.FullSizeDevelopment
import java.io.File
import java.security.MessageDigest
import java.util.Random
import kotlin.math.*

class FullSizeProbe:Activity() {
    private val source get()=File(cacheDir,"chart.jpg")
    private val rotatedFile get()=File(cacheDir,"rotated.jpg")
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        Thread {
            try { run();Log.i("LumaFull","PASS full-size JPEG reference composition") }
            catch(e:Throwable) { Log.e("LumaFull","FAIL",e) }
            finally { source.delete();rotatedFile.delete();runOnUiThread { finish() } }
        }.start()
    }

    private fun chart(width:Int,height:Int):Bitmap {
        val out=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(out)
        val p=Paint()
        canvas.drawColor(Color.rgb(85,94,105))
        val rand=Random(87)
        repeat(340){
            p.color=Color.rgb(24+rand.nextInt(175),34+rand.nextInt(165),46+rand.nextInt(135))
            val x=rand.nextFloat()*width;val y=rand.nextFloat()*height
            canvas.drawCircle(x,y,(.008f+rand.nextFloat()*.07f)*width,p)
        }
        // Native-scale sensor-chart texture cannot survive 1:4 spatial downsampling.
        val rect=Rect(0,(height*.30).toInt(),width/4,(height*.60).toInt())
        p.color=Color.rgb(80,80,80);canvas.drawRect(rect,p)
        p.color=Color.rgb(180,180,180)
        for(x in 0 until rect.width() step 4) canvas.drawRect(x.toFloat(),rect.top.toFloat(),x+2f,rect.bottom.toFloat(),p)
        return out
    }

    private fun imageHash(file:File)=MessageDigest.getInstance("SHA-256").digest(file.readBytes())
    private fun jpeg(bitmap:Bitmap,path:File) { path.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG,97,it)) } }
    private fun rotate(b:Bitmap)=Bitmap.createBitmap(b,0,0,b.width,b.height,Matrix().apply{postRotate(90f)},true)
    private fun contrast(image:Bitmap):Float {
        var sum=0.0
        val y=image.height*2/5
        for(x in 8 until image.width/4-8 step 4)
            sum+=abs(Color.red(image.getPixel(x,y))-Color.red(image.getPixel(x+2,y)))
        return (sum/((image.width/4-16)/4)).toFloat()
    }
    private fun wrong(ref:Bitmap,dev:Bitmap) {
        val unrelated=Bitmap.createBitmap(ref.width,ref.height,Bitmap.Config.ARGB_8888)
        unrelated.eraseColor(Color.rgb(90,110,125))
        check(FullSizeDevelopment.compose(this,Uri.fromFile(source),unrelated,dev,1f,0)==null)
        val swapped=Bitmap.createBitmap(ref,0,0,ref.width,ref.height,Matrix().apply { setScale(-1f,1f) },true)
        check(FullSizeDevelopment.compose(this,Uri.fromFile(source),swapped,dev,1f,0)==null)
        check(FullSizeDevelopment.compose(this,Uri.fromFile(source),ref,dev,1f,0){true}==null)
        swapped.recycle();unrelated.recycle()
    }
    private fun run() {
        val chart=chart(4000,3000)
        val ref=Bitmap.createScaledBitmap(chart,1000,750,true)
        val dev=ref.copy(Bitmap.Config.ARGB_8888,true)
        val pixels=IntArray(dev.width*dev.height)
        dev.getPixels(pixels,0,dev.width,0,0,dev.width,dev.height)
        for(i in pixels.indices) {
            val p=pixels[i]
            pixels[i]=Color.rgb(min(255,(Color.red(p)*1.13).roundToInt()),min(255,(Color.green(p)*1.10).roundToInt()),min(255,(Color.blue(p)*1.08).roundToInt()))
        }
        dev.setPixels(pixels,0,dev.width,0,0,dev.width,dev.height)
        jpeg(chart,source)
        val expectedContrast=contrast(chart)
        val sideways=rotate(chart)
        jpeg(sideways,rotatedFile)
        chart.recycle();sideways.recycle()
        for(test in 0..2) {
            val file=if(test==2) rotatedFile else source
            if(test==1) ExifInterface(file).apply { setAttribute(ExifInterface.TAG_ORIENTATION,"6");saveAttributes() }
            val hash=imageHash(file)
            val res=checkNotNull(FullSizeDevelopment.compose(this,Uri.fromFile(file),ref,dev,1f,0))
            check(res.rotation==if(test==0)0 else 90) { "Incorrect rotation ${res.rotation} for case $test" }
            check(res.bitmap.width==if(test==0)4000 else 3000)
            if(test==0) {
                val contrast=contrast(res.bitmap)
                check(contrast/expectedContrast in .85f..1.35f)
                check(Color.red(res.bitmap.getPixel(80,1200))>82)
                Log.i("LumaFull","native chart bar contrast=$expectedContrast developed=$contrast")
                wrong(ref,dev)
            }
            check(hash.contentEquals(imageHash(file)))
            Log.i("LumaFull","case=$test pixels=${res.bitmap.width}x${res.bitmap.height} match=${res.confidence} rotation=${res.rotation} dx=${res.dx} dy=${res.dy} elapsedMs=${res.elapsedMs}")
            res.bitmap.recycle()
        }
        ref.recycle();dev.recycle()
    }
}
