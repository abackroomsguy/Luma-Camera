package dev.luma.stockprobe
import android.app.Activity
import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.view.TextureView
import dev.a55.lens.CameraEngine
import java.io.File

private val output=Uri.parse("content://dev.luma.stockprobe.output/chart/reference.jpg")
class ComparisonOutput:ContentProvider() {
    override fun onCreate()=true
    override fun getType(uri:Uri):String { require(uri==output); return "image/jpeg" }
    private fun file(uri:Uri):File { require(uri==output);return File(requireNotNull(context).cacheDir,"reference.jpg") }
    override fun openFile(uri:Uri,mode:String)=ParcelFileDescriptor.open(file(uri),ParcelFileDescriptor.parseMode(mode))
    override fun query(uri:Uri,projection:Array<out String>?,selection:String?,args:Array<out String>?,order:String?):Cursor {
        val f=file(uri)
        val fields=projection ?: arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)
        return MatrixCursor(fields).apply{addRow(fields.map{ when(it){OpenableColumns.DISPLAY_NAME->"reference.jpg";OpenableColumns.SIZE->f.length();else->null} })}
    }
    override fun insert(uri:Uri,values:ContentValues?):Uri?=null
    override fun update(uri:Uri,values:ContentValues?,where:String?,args:Array<out String>?):Int=0
    override fun delete(uri:Uri,where:String?,args:Array<out String>?):Int=0
}
class Comparison:Activity() {
    private lateinit var engine:CameraEngine
    private var launched=false
    private var shot=false
    override fun onCreate(bundle:Bundle?) {
        super.onCreate(bundle)
        val view=TextureView(this)
        setContentView(view)
        val testDir=File(cacheDir,"luma-still").apply{mkdirs()}
        engine=CameraEngine(this,view,{s->
            if(!shot && s.contains(" · ID 0")){
                shot=true
                view.postDelayed({engine.capture(count=1)},1500)
            }
        },{result->
            check(result.cameraId=="0")
            val file=File(requireNotNull(result.originals.first().path))
            file.copyTo(File(cacheDir,"candidate.jpg"),overwrite=true)
            result.originals.forEach{File(requireNotNull(it.path)).delete()}
            File(requireNotNull(result.photo.path)).delete()
            launchStock()
        },testDir)
        engine.setZoom(2f)
    }
    private fun launchStock() {
        launched=true
        File(cacheDir,"reference.jpg").delete()
        val intent=Intent(MediaStore.ACTION_IMAGE_CAPTURE).setPackage("com.sec.android.app.camera")
            .putExtra(MediaStore.EXTRA_OUTPUT,output)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        intent.clipData=ClipData.newRawUri("Luma dedicated comparison output",output)
        engine.stop()
        Log.i("LumaCompare","Luma original captured on ID 0; launching stock intent")
        startActivityForResult(intent,3)
    }
    override fun onActivityResult(req:Int,result:Int,data:Intent?) {
        super.onActivityResult(req,result,data)
        if(req==3) {
            revokeUriPermission(output,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            Log.i("LumaCompare","Stock result=$result bytes=${File(cacheDir,"reference.jpg").length()}")
            finish()
        }
    }
    override fun onResume(){super.onResume();if(!launched)engine.start()}
    override fun onPause(){engine.stop();super.onPause()}
    override fun onDestroy(){engine.release();super.onDestroy()}
}
