package dev.a55.lens

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.*
import java.util.Locale
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

private class DeviceSecret {
    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey("lens-pair", null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("lens-pair", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun encrypt(value: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        return Base64.encodeToString(c.iv + c.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }
    fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        return c.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
    }
}

private data class Peer(val url: HttpUrl, val pin: String, val token: String, val http: OkHttpClient) {
    fun request(path: String) = Request.Builder().url(url.newBuilder().encodedPath(path).build())
        .apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }
}

private fun peer(address: String, fingerprint: String, token: String): Peer {
    val parsed = java.net.URI(if (address.contains("://")) address else "https://$address")
    require(parsed.scheme == "https" && parsed.host != null && parsed.userInfo == null &&
        parsed.path.orEmpty() in listOf("", "/") && parsed.query == null && parsed.fragment == null) { "Enter a host or IP and optional port" }
    val url = HttpUrl.Builder().scheme("https").host(parsed.host.removeSurrounding("[", "]"))
        .port(if (parsed.port < 0) 8743 else parsed.port).build()
    val pin = fingerprint.replace(Regex("[\\s:]"), "").lowercase()
    require(pin.matches(Regex("[a-f0-9]{64}"))) { "Enter the 64-digit certificate fingerprint shown on the desktop" }
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) { throw CertificateException() }
        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
            val cert = chain.firstOrNull() ?: throw CertificateException("Missing desktop certificate")
            cert.checkValidity()
            val actual = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
            if (actual != pin) throw CertificateException("Desktop certificate fingerprint mismatch")
        }
    }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val http = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust)
        .hostnameVerifier { host, _ -> host == url.host } // The manually verified identity is the exact certificate.
        .followRedirects(false).followSslRedirects(false).connectTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(40, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()
    return Peer(url, pin, token, http)
}

private class ServerError(val code: Int, message: String): IOException(message)
private fun Response.checked(): Response {
    if (!isSuccessful) throw ServerError(code, "Desktop HTTP $code " + body?.string().orEmpty().take(180))
    return this
}

class Desktop(private val ctx: Context, private val status: (String) -> Unit, private val saved: (Uri,Uri?) -> Unit) {
    private val prefs = ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE)
    private val secret = DeviceSecret()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val control = Executors.newSingleThreadExecutor()
    private data class Routes(val home: Peer, val away: Peer?, val active: Peer = home)
    private val routeLock = Any()
    @Volatile private var routes: Routes? = runCatching {
        val token = secret.decrypt(prefs.getString("token","")!!)
        val home = peer(address, fingerprint, token)
        val away = awayAddress.takeIf { it.isNotBlank() }?.let {
            runCatching { peer(it,home.pin,token) }.getOrNull()
        }
        Routes(home,away)
    }.getOrNull()
    private val remote get() = routes?.active
    val paired get() = routes != null
    val address get() = prefs.getString("address", "").orEmpty()
    val awayAddress get() = prefs.getString("awayAddress", "").orEmpty()
    val fingerprint get() = prefs.getString("pin", "").orEmpty()

    private fun switchRoute(failed: Peer) {
        synchronized(routeLock) {
            val current = routes ?: return
            val alternate = if (current.active === current.home) current.away else current.home
            if (current.active === failed && alternate != null) {
                routes = current.copy(active = alternate)
            }
        }
    }

    fun setAwayAddress(value: String, callback: (String, Boolean) -> Unit) = control.execute {
        val result = runCatching {
            synchronized(routeLock) {
                val current = checkNotNull(routes) { "Pair a desktop first" }
                val address = value.trim()
                val alternate = address.takeIf { it.isNotEmpty() }?.let {
                    peer(it,current.home.pin,current.home.token).also { candidate ->
                        require(candidate.url != current.home.url) { "Enter an address reachable away from home" }
                    }
                }
                check(prefs.edit().putString("awayAddress",address).commit()) { "Unable to save desktop address" }
                routes = current.copy(away=alternate,active=current.home)
                if (alternate != null) "Away address saved" else "Away address removed"
            }
        }
        main.post {
            if (!closed) {
                if (result.isSuccess) stopLive()
                callback(result.getOrElse { it.message ?: "Invalid desktop address" }, result.isSuccess)
            }
        }
    }

    fun testAwayAddress(callback: (String) -> Unit) = control.execute {
        val message = runCatching {
            val alternate = checkNotNull(routes?.away) { "Save an away address first" }
            alternate.http.newCall(alternate.request("/ping").head().build()).execute().use { it.checked() }
            synchronized(routeLock) {
                val current = routes
                if (current?.away === alternate) routes = current.copy(active = alternate)
            }
            "Away address connected"
        }.getOrElse { it.message ?: "Away address unreachable" }
        main.post {
            if (!closed) {
                if (message == "Away address connected") stopLive()
                callback(message)
            }
        }
    }

    @Volatile var jobStatus = if (paired) "Desktop paired" else "Local capture"
        private set
    private val lock = Any()
    private var jobs = JSONArray(prefs.getString("queue","[]"))
    val queued get() = synchronized(lock) { jobs.length() }
    private var detector: NsdManager.DiscoveryListener? = null
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    @Volatile private var closed = false
    init { worker.scheduleWithFixedDelay({ if (!closed) runCatching { step() }.onFailure { report(it.message ?: "Desktop unavailable") } }, 1, 2, TimeUnit.SECONDS) }
    private fun report(s: String) { if (!closed && s != jobStatus) { jobStatus = s; main.post { if (!closed) status(s) } } }
    fun discover(found: (String)->Unit) {
        stopDiscovery()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type:String) {}
            override fun onDiscoveryStopped(type:String) {}
            override fun onServiceLost(service:NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(type:String, code:Int) { report("Discovery unavailable ($code)") }
            override fun onStopDiscoveryFailed(type:String, code:Int) {}
            override fun onServiceFound(service:NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s:NsdServiceInfo,e:Int) {}
                    override fun onServiceResolved(s:NsdServiceInfo) {
                        val h = s.host?.hostAddress ?: return
                        val address = (if (h.contains(':')) "[$h]" else h) + ":" + s.port
                        main.post { if (!closed && detector != null) found(address) }
                    }
                })
            }
        }
        detector = listener
        runCatching { nsd.discoverServices("_vivocam._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
    }
    fun stopDiscovery() { detector?.let { runCatching { nsd.stopServiceDiscovery(it) } }; detector = null }
    fun pair(host:String, pin:String, code:String, callback:(String)->Unit) = control.execute {
        val message = runCatching {
            val provisional = peer(host.trim(),pin,"")
            val previousToken = routes?.home?.takeIf { it.pin == provisional.pin }?.token
            val retained = previousToken?.takeIf {
                val existing = provisional.copy(token=it)
                runCatching { existing.http.newCall(existing.request("/ping").head().build()).execute().use { r -> r.isSuccessful } }
                    .getOrDefault(false)
            }
            val token = retained ?: run {
                val body = JSONObject().put("code",code.trim()).toString().toRequestBody("application/json".toMediaType())
                provisional.http.newCall(provisional.request("/pair").post(body).build()).execute().use {
                    JSONObject(it.checked().body!!.string()).getString("token")
                }
            }
            val encrypted = secret.encrypt(token)
            synchronized(routeLock) {
                val previous = routes
                val home = provisional.copy(token=token)
                val away = previous?.away?.takeIf { previous.home.pin == home.pin && it.url != home.url }
                    ?.copy(token=token)
                check(prefs.edit().putString("address",host.trim()).putString("pin",home.pin)
                    .putString("awayAddress",if (away != null) awayAddress else "")
                    .putString("token",encrypted).commit()) { "Unable to save pairing" }
                routes = Routes(home,away)
            }
            main.post { stopLive() }
            "Desktop paired"
        }.getOrElse { it.message ?: "Pairing failed" }
        report(message)
        main.post { if (!closed) callback(message) }
    }
    private fun persist() { check(prefs.edit().putString("queue", jobs.toString()).commit()) { "Unable to save queue" } }
    fun describeZoom(uri:Uri,crop:Float,done:(Result<String>)->Unit) {
        val server=remote ?: return done(Result.failure(IOException("Pair a desktop first")))
        val body=object:RequestBody(){
            override fun contentType()="image/jpeg".toMediaType()
            override fun contentLength()=length(uri)
            override fun writeTo(sink:okio.BufferedSink){
                requireNotNull(ctx.contentResolver.openInputStream(uri)).use { input ->
                    input.copyTo(sink.outputStream())
                }
            }
        }
        val request=server.request("/zoom/describe").build()
        val url=request.url.newBuilder().addQueryParameter("crop",crop.toString()).build()
        server.http.newCall(request.newBuilder().url(url).post(body).build()).enqueue(object:Callback {
            override fun onFailure(call:Call,e:IOException){
                switchRoute(server)
                main.post { if(!closed) done(Result.failure(e)) }
            }
            override fun onResponse(call:Call,response:Response){
                val result=runCatching {
                    response.use { JSONObject(it.checked().body!!.string()).getString("description") }
                }
                main.post { if(!closed) done(result) }
            }
        })
    }

    fun enqueue(frames:List<Uri>, crop:Float, mode:String, model:String,
                style:String="signature", strength:Int=65, captureId:String="", compareTo:Uri?=null, guidance:String="") {
        val p = remote ?: run { report("Saved locally · pair a desktop for enhancement"); return }
        control.execute {
        synchronized(lock) {
            val id = UUID.randomUUID().toString()
            jobs.put(JSONObject().put("request",id).put("frames",JSONArray(frames.map { it.toString() }))
                .put("pin",p.pin).put("crop",crop.toDouble()).put("mode",mode).put("model",model)
                .put("style",style).put("strength",strength.coerceIn(0,100)).put("capture",captureId)
                .put("compare",compareTo?.toString()).put("guidance",guidance.take(320)))
            persist()
        }
        report("Queued for desktop")
        }
    }
    fun cancel() {
        synchronized(lock) {
            jobs.optJSONObject(0)?.let { it.put("cancel",true); persist() }
        }
        report("Cancellation requested")
    }
    private fun remove(id:String) = synchronized(lock) {
        if (jobs.optJSONObject(0)?.optString("request") == id) { jobs.remove(0); persist() }
    }
    private fun step() {
        val job = synchronized(lock) { jobs.optJSONObject(0)?.let { JSONObject(it.toString()) } } ?: return
        val p = remote ?: return
        val id = job.getString("request")
        val serverId = job.optString("server")
        val cancelled = job.optBoolean("cancel")
        if (job.getString("pin") != p.pin) {
            if (cancelled) remove(id) else report("Queued for previous desktop · cancel to discard")
            return
        }
        try {
            if (cancelled) {
                if (serverId.isNotEmpty()) p.http.newCall(p.request("/jobs/$serverId").delete().build()).execute().use { if (it.code != 404) it.checked() }
                remove(id); report("Enhancement cancelled"); return
            }
            if (serverId.isEmpty()) {
                val uris = frames(job)
                val sizes = uris.map(::length)
                val spec = JSONObject().put("request_id",id).put("mode",job.getString("mode"))
                    .put("model",job.getString("model")).put("crop",job.getDouble("crop")).put("sizes",JSONArray(sizes))
                if (job.getString("mode") in listOf("SIGNATURE","RAW","GUIDED")) {
                    spec.put("style",job.optString("style","signature")).put("strength",job.optInt("strength",65))
                }
                if(job.getString("mode")=="GUIDED") spec.put("guidance",job.optString("guidance"))
                val body = spec.toString().toRequestBody("application/json".toMediaType())
                val result = p.http.newCall(p.request("/transfers").post(body).build()).execute().use { JSONObject(it.checked().body!!.string()) }
                synchronized(lock) {
                    val current = jobs.optJSONObject(0)
                    if (!closed && current?.optString("request") == id) {
                        current.put("server", result.getString("id"))
                        persist()
                    }
                }
                return
            }
            val state = p.http.newCall(p.request("/jobs/$serverId").build()).execute().use { JSONObject(it.checked().body!!.string()) }
            when (state.getString("status")) {
                "uploading" -> uploadFrames(p,job,serverId)
                "done" -> {
                    if (closed || synchronized(lock) { jobs.optJSONObject(0)?.optBoolean("cancel") == true }) return
                    val uri = download(p,serverId,id,job.getString("mode"),job.optString("capture"))
                    remove(id); report("Enhanced image saved")
                    val compare=job.optString("compare").takeIf { it.isNotBlank() }?.let(Uri::parse)
                    main.post { if (!closed) saved(uri,compare) }
                }
                "failed","cancelled" -> { remove(id); report("Desktop ${state.optString("status")} · ${state.optString("detail")}") }
                else -> report("${state.optString("progress")}% · ${state.optString("detail")}")
            }
        } catch (e: ServerError) {
            if (e.code == 401) report("Desktop requires pairing")
            else if (e.code == 404 && serverId.isNotEmpty() && !job.optBoolean("reissued")) {
                // A restart, expired result, or new token can make an old ID inaccessible.
                synchronized(lock) {
                    val current = jobs.optJSONObject(0)
                    if (current?.optString("request") == id) {
                        current.remove("server")
                        current.put("reissued",true)
                        persist()
                    }
                }
                report("Result expired · resubmitting originals")
            }
            else if (e.code in 400..499 && e.code !in listOf(408,429)) { remove(id); report(e.message ?: "Desktop rejected job") }
            else report("Desktop busy · retrying")
        } catch (e: java.io.FileNotFoundException) {
            remove(id); report("Original capture unavailable")
        } catch (e: IOException) {
            switchRoute(p)
            android.util.Log.i("A55Transfer", "Retry ${e.javaClass.simpleName}")
            report("Desktop unreachable · retrying from saved progress")
        }
    }
    private fun frames(job:JSONObject):List<Uri> {
        val sources = job.getJSONArray("frames")
        return (0 until sources.length()).map { Uri.parse(sources.getString(it)) }
    }

    private fun length(uri:Uri):Long {
        val size = ctx.contentResolver.openFileDescriptor(uri,"r")?.use { it.statSize }
        if (size == null || size < 1) throw java.io.FileNotFoundException("Original capture unavailable")
        return size
    }

    private fun uploadFrames(p:Peer, job:JSONObject, serverId:String) {
        val path = "/transfers/$serverId"
        val state = p.http.newCall(p.request(path).build()).execute().use { JSONObject(it.checked().body!!.string()) }
        if(state.getString("status") != "uploading") return
        val offsets = state.getJSONArray("offsets")
        val sources = frames(job)
        val sizes = sources.map(::length)
        val total = sizes.sum()
        var received = (0 until offsets.length()).sumOf { offsets.getLong(it) }
        val buffer = ByteArray(384*1024)
        for ((i,uri) in sources.withIndex()) {
            var offset = offsets.getLong(i)
            if (offset >= sizes[i]) continue
            val fd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw java.io.FileNotFoundException("Capture unavailable")
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
                stream.channel.position(offset)
                while (offset < sizes[i]) {
                    if (closed || synchronized(lock) { jobs.optJSONObject(0)?.optBoolean("cancel") == true }) return
                    val count = stream.read(buffer,0,minOf(buffer.size.toLong(),sizes[i]-offset).toInt())
                    if(count <= 0) throw IOException("Original changed during upload")
                    val request = p.request("$path/$i").build()
                    val url = request.url.newBuilder().addQueryParameter("offset",offset.toString()).build()
                    val part = buffer.toRequestBody("application/octet-stream".toMediaType(),0,count)
                    p.http.newCall(request.newBuilder().url(url).put(part).build()).execute().use {
                        if(it.code == 409) return
                        val acknowledged = JSONObject(it.checked().body!!.string()).getLong("offset")
                        if(acknowledged != offset+count) throw IOException("Unexpected upload offset")
                        offset = acknowledged
                    }
                    received += count
                    report("Uploading frame ${i+1}/${sources.size} · ${100*received/total}%")
                }
            }
        }
        p.http.newCall(p.request("$path/finish").post(ByteArray(0).toRequestBody()).build()).execute().use { it.checked() }
        report("Frames received · waiting for GPU")
    }

    private fun download(p:Peer, serverId:String, id:String, mode:String, capture:String): Uri {
        val resolver = ctx.contentResolver
        val name = if (capture.matches(Regex("[0-9]+-[a-zA-Z0-9]+")))
            "Lens-$capture-${mode.lowercase(java.util.Locale.ROOT)}-${id.take(12)}.jpg"
        else "Lens_${mode}_${id.take(12)}.jpg"
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        // Resume cleanly if the process died between publishing and dequeuing.
        val directory = "Pictures/A55 Lens/Enhanced/"
        val lookup = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,arrayOf(name,directory))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING,MediaStore.MATCH_INCLUDE)
        }
        resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_PENDING), lookup, null)?.use {
            if(it.moveToFirst()) {
                val old = android.content.ContentUris.withAppendedId(collection,it.getLong(0))
                if (it.getInt(1) == 0) return old
                resolver.delete(old,null,null)
            }
        }
        p.http.newCall(p.request("/jobs/$serverId/result").build()).execute().use { response ->
            val body = response.checked().body ?: throw IOException("Desktop returned an empty result")
            if (body.contentType()?.subtype != "jpeg") throw IOException("Desktop result is not JPEG")
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME,name)
                put(MediaStore.MediaColumns.MIME_TYPE,"image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH,directory)
                put(MediaStore.MediaColumns.IS_PENDING,1)
            }
            val uri = resolver.insert(collection,values) ?: throw IOException("Cannot create enhanced image")
            try {
                val written = requireNotNull(resolver.openOutputStream(uri)).use { body.byteStream().copyTo(it) }
                if (written == 0L || body.contentLength().let { it >= 0 && written != it }) {
                    throw IOException("Incomplete JPEG download")
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                requireNotNull(resolver.openInputStream(uri)).use { BitmapFactory.decodeStream(it,null,bounds) }
                if (bounds.outWidth < 1 || bounds.outHeight < 1) throw IOException("Desktop returned an unreadable JPEG")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING,0)
                if (resolver.update(uri,values,null,null) != 1) throw IOException("Cannot publish enhanced photo")
                return uri
            } catch (e:Exception) { resolver.delete(uri,null,null); throw e }
        }
    }

    private val previewPool = Executors.newSingleThreadExecutor()
    private val inFlight = AtomicBoolean()
    private var socket:WebSocket? = null
    private var epoch = 0
    private var opened = false
    private var started = 0L
    @Volatile private var sentBytes = 0
    private var inferenceMs: Double? = null
    private var utilization: Double? = null
    private var pingMs: Long? = null
    private var lastPing = 0L
    private var receivedFrames = 0
    private fun samplePing(p: Peer, now: Long) {
        if (now-lastPing < 5000) return
        lastPing = now
        val generation = epoch
        val call = p.http.newCall(p.request("/ping").head().build())
        call.timeout().timeout(3,TimeUnit.SECONDS)
        call.enqueue(object: Callback {
            override fun onFailure(call:Call,error:IOException) {
                main.post { if (generation == epoch) pingMs = null }
            }
            override fun onResponse(call:Call,response:Response) {
                val elapsed = android.os.SystemClock.elapsedRealtime() - now
                val value = response.use { if (it.code == 204) elapsed else null }
                main.post { if (generation == epoch) pingMs = value }
            }
        })
    }
    private var reconnectAt = 0L
    var liveStats = ""
        private set
    // Called on the UI timer. Capture a bitmap only when there is room on the wire.
    fun live(frame:()->Bitmap?, quality:Int, width:Int, receive:(Bitmap?)->Unit) {
        val p = remote ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < reconnectAt) return
        if (socket == null) {
            val generation = ++epoch
            val base = p.request("/preview").build()
            val url = base.url.newBuilder().addQueryParameter("metrics","1")
                .addQueryParameter("quality",quality.coerceIn(40,95).toString())
                .addQueryParameter("width",width.coerceIn(128,1280).toString()).build()
            val req = base.newBuilder().url(url).build()
            inferenceMs = null; utilization = null; pingMs = null; receivedFrames = 0
            started = now
            socket = p.http.newWebSocket(req,object:WebSocketListener(){
                override fun onOpen(webSocket:WebSocket,response:Response) { main.post { if(epoch == generation) opened=true } }
                override fun onMessage(webSocket:WebSocket, bytes:ByteString) {
                    val data = bytes.toByteArray()
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(data,0,data.size,bounds)
                    val valid = bounds.outWidth in 1..2560 && bounds.outHeight in 1..2560 && data.size <= 8_388_608
                    val bm = if (valid) BitmapFactory.decodeByteArray(data,0,data.size) else null
                    main.post {
                        if (epoch != generation || closed) { bm?.recycle(); return@post }
                        val ms=(android.os.SystemClock.elapsedRealtime()-started).coerceAtLeast(1)
                        receivedFrames++
                        liveStats = buildString {
                            append("Last processed frame  ${ms} ms readback to display callback")
                            pingMs?.let { append("\nDesktop HTTP round trip  ${it} ms") }
                            inferenceMs?.let { append("\nGPU inference  %.1f ms".format(Locale.US,it)) }
                            utilization?.let { append("\nGPU utilization  %.0f%%".format(Locale.US,it)) }
                            append("\nJPEG payload rate  ${(data.size+sentBytes)*8/ms} kb/s")
                        }
                        inFlight.set(false); receive(bm)
                    }
                }
                override fun onMessage(webSocket:WebSocket,text:String) {
                    val metrics = runCatching { JSONObject(text) }.getOrNull() ?: return
                    main.post {
                        if (epoch==generation) {
                            inferenceMs = metrics.optDouble("inference_ms").takeIf { it.isFinite() }
                            utilization = metrics.optDouble("gpu_utilization").takeIf { it.isFinite() }
                        }
                    }
                }
                override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) {
                    main.post {
                        if (generation == epoch) {
                            if (response == null && t is IOException) switchRoute(p)
                            stopLive()
                            receive(null)
                        }
                    }
                }
                override fun onClosed(webSocket:WebSocket,code:Int,reason:String) { main.post { if (generation == epoch) { stopLive(); receive(null) } } }
            })
            return
        }
        // The native view remains visible while a GPU model first loads.
        val timeout = when {
            !opened -> 6500
            receivedFrames == 0 -> 20_000
            else -> 4000
        }
        if ((!opened || inFlight.get()) && now-started>timeout) {
            if (!opened) switchRoute(p)
            stopLive()
            receive(null)
            return
        }
        if (!opened || !inFlight.compareAndSet(false,true)) return
        samplePing(p,now)
        val bm = frame() ?: run { inFlight.set(false); return }
        started=now
        val target = socket
        previewPool.execute {
            try {
                val out = ByteArrayOutputStream()
                bm.compress(Bitmap.CompressFormat.JPEG,quality,out)
                sentBytes=out.size(); target?.send(out.toByteArray().toByteString())
            } finally { bm.recycle() }
        }
    }
    fun stopLive() { epoch++; socket?.cancel(); socket=null; opened=false; inFlight.set(false); reconnectAt=android.os.SystemClock.elapsedRealtime()+900 }
    fun close() { closed=true; stopLive(); stopDiscovery(); worker.shutdownNow(); control.shutdownNow(); previewPool.shutdownNow() }
}
