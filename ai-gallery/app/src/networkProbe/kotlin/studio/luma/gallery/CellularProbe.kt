package studio.luma.gallery

import android.app.Instrumentation
import android.net.*
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Probes a real cellular path without changing Wi-Fi or the system default network. */
class CellularProbe:Instrumentation(){
    override fun onCreate(args:Bundle){super.onCreate(args);start()}
    override fun onStart(){
        val result=Bundle()
        val manager=targetContext.getSystemService(ConnectivityManager::class.java)
        val ready=CountDownLatch(1)
        var network:Network?=null
        val callback=object:ConnectivityManager.NetworkCallback(){
            override fun onAvailable(n:Network){network=n;ready.countDown()}
            override fun onUnavailable(){ready.countDown()}
        }
        var code=android.app.Activity.RESULT_CANCELED
        try{
            manager.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),callback,18000)
            check(ready.await(22,TimeUnit.SECONDS) && network!=null){"Mobile data transport unavailable"}
            val cell=checkNotNull(network)
            check(manager.getNetworkCapabilities(cell)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)==true)
            val credentials=java.io.File(targetContext.filesDir,"probe.json")
            val cfg=JSONObject(credentials.readText())
            credentials.delete()
            val connection=peer(cfg.getString("address"),cfg.getString("pin"),cfg.getString("token"))
            // Bind both DNS and TCP to the selected cellular network.
            val p=connection.copy(http=connection.http.newBuilder().socketFactory(cell.socketFactory).dns(object:okhttp3.Dns { override fun lookup(hostname:String):List<java.net.InetAddress> = cell.getAllByName(hostname).toList() }).build())
            val json="application/json".toMediaType()
            val source=Bitmap.createBitmap(96,72,Bitmap.Config.ARGB_8888)
            source.eraseColor(android.graphics.Color.rgb(97,129,114))
            val buf=ByteArrayOutputStream();check(source.compress(Bitmap.CompressFormat.PNG,100,buf));source.recycle()
            val bytes=buf.toByteArray()
            val options=JSONObject().put("model","opencv").put("source_names",JSONArray(listOf("Cellular check.png")))
            val spec=JSONObject().put("options",options).put("sizes",JSONArray(listOf(bytes.size))).put("request_id",UUID.randomUUID().toString())
            fun send(req:okhttp3.Request)=p.http.newCall(req).execute().use{it.checked().body!!.bytes()}
            val response=JSONObject(String(send(p.request("/uploads").post(spec.toString().toRequestBody(json)).build())))
            val id=response.getString("id")
            val path="/uploads/$id/0"
            send(p.request(path).url(p.url.newBuilder().encodedPath(path).addQueryParameter("offset","0").build()).put(bytes.toRequestBody("application/octet-stream".toMediaType())).build())
            send(p.request("/uploads/$id/finish").post(ByteArray(0).toRequestBody()).build())
            var done=false
            for(i in 0 until 40){
                val state=JSONObject(String(send(p.request("/jobs/$id").build()))).getString("status")
                if(state=="done"){done=true;break}
                check(state!="failed");Thread.sleep(350)
            }
            check(done)
            check(JSONObject(String(send(p.request("/library").build()))).getJSONArray("items").getJSONObject(0).getString("id")==id)
            val preview=send(p.request("/library/$id/preview").build());check(BitmapFactory.decodeByteArray(preview,0,preview.size)!=null)
            val file=send(p.request("/jobs/$id/result.png").build());val image=BitmapFactory.decodeByteArray(file,0,file.size);check(image.width==96&&image.height==72)
            val range=send(p.request("/jobs/$id/result.png").header("Range","bytes=0-63").build());check(range.contentEquals(file.copyOfRange(0,64)))
            result.putString("stream","PASS cellular DNS and TCP, pinned TLS, authenticated queue, per-device library, streaming preview, complete PNG and byte-range resume")
            code=android.app.Activity.RESULT_OK
        } catch(t:Throwable){result.putString("stream",t.stackTraceToString())}
        finally{runCatching{manager.unregisterNetworkCallback(callback)};finish(code,result)}
    }
}
