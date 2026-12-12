package dev.luma.developmentprobe

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import dev.a55.lens.Desktop
import java.io.File
import java.security.MessageDigest

class Develop: Activity() {
    private lateinit var desktop: Desktop
    private lateinit var source: File
    private var digest = byteArrayOf()
    private var start = 0L
    private fun hash() = MessageDigest.getInstance("SHA-256").digest(source.readBytes())

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(TextView(this).apply { text="Processing a generated Luma test chart" })
        val host=intent.getStringExtra("host") ?: run { finish();return }
        if (!host.matches(Regex("127\\.0\\.0\\.1:[0-9]+"))) { finish();return }
        val pin=intent.getStringExtra("pin") ?: return
        val code=intent.getStringExtra("code") ?: return
        val raw=intent.getBooleanExtra("raw",false)
        val guided=intent.getBooleanExtra("guided",false)
        val mode=if(raw) "RAW" else if(guided) "GUIDED" else "SIGNATURE"
        File(filesDir,"test-result.txt").writeText("Running")
        fun resultLog(message:String) {
            File(filesDir,"test-result.txt").appendText(message+"\n")
            Log.i("LumaDevTest",message)
        }
        source=File(cacheDir,if(raw) "chart.dng" else "chart.jpg")
        val key=System.currentTimeMillis().toString()+"-test01"
        if(raw) assets.open("chart.dng").use { input ->source.outputStream().use { input.copyTo(it) } }
        else {
        val pixels=IntArray(960*720){ i ->
            val x=i%960;val y=i/960
            android.graphics.Color.rgb((x*255/959),(y*255/719),if ((x/48+y/48)%2==0) 105 else 180)
        }
        Bitmap.createBitmap(pixels,960,720,Bitmap.Config.ARGB_8888).let { bitmap ->
            source.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG,96,it)) };bitmap.recycle()
        }
        }
        digest=hash()
        start=SystemClock.elapsedRealtime()
        desktop=Desktop(this,{ resultLog(it) },{ uri,compare ->
            try {
                val size=BitmapFactory.Options().apply {inJustDecodeBounds=true}
                contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it,null,size) }
                val name=contentResolver.query(uri,arrayOf("_display_name"),null,null,null)!!.use {
                    check(it.moveToFirst());it.getString(0)
                }
                check(size.outWidth==960 && size.outHeight==720 && name.startsWith("Lens-$key-${mode.lowercase(java.util.Locale.ROOT)}-"))
                check(hash().contentEquals(digest))
                check(compare==Uri.fromFile(source))
                resultLog("PASS paired TLS, durable transfer, $mode, download, original hash, linked MediaStore derivative 960x720 elapsedMs=${SystemClock.elapsedRealtime()-start}")
            } catch (e:Exception) { resultLog("FAIL validation $e") }
            finally {
                contentResolver.delete(uri,null,null)
                source.delete()
                finish()
            }
        })
        desktop.pair(host,pin,code) { result ->
            if (result!="Desktop paired") { resultLog("FAIL pairing $result"); finish() }
            else if(guided) {
                val uri=Uri.fromFile(source)
                desktop.describeZoom(uri,4f) { caption ->
                    if(caption.getOrNull().isNullOrBlank()) resultLog("FAIL description ${caption.exceptionOrNull()}")
                    else desktop.enqueue(listOf(uri),4f,mode,"swinir","signature",85,key,uri,"A color chart with a checkerboard")
                }
            }
            else desktop.enqueue(listOf(Uri.fromFile(source)),1f,mode,"auto",if(raw) "natural" else "aviation",65,key,Uri.fromFile(source))
        }
    }

    override fun onDestroy() { if (::desktop.isInitialized) desktop.close();super.onDestroy() }
}
