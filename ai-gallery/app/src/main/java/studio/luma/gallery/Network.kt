package studio.luma.gallery

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import androidx.work.*
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject

internal class DeviceSecret {
    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey("gallery-pair", null) as? SecretKey
            ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(
                            "gallery-pair",
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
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

internal data class Peer(
    val url: HttpUrl,
    val pin: String,
    val token: String,
    val http: OkHttpClient,
) {
    fun request(path: String) =
        Request.Builder()
            .url(url.newBuilder().encodedPath(path).build())
            .header("X-Device-Name", android.os.Build.MODEL.replace(Regex("[^ -~]"), "").take(70))
            .apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }
}

internal fun peer(address: String, fingerprint: String, token: String): Peer {
    val parsed = java.net.URI(if (address.contains("://")) address else "https://$address")
    require(
        parsed.scheme == "https" &&
            parsed.host != null &&
            parsed.userInfo == null &&
            parsed.path.orEmpty() in listOf("", "/") &&
            parsed.query == null &&
            parsed.fragment == null
    ) {
        "Enter a host or IP and optional port"
    }
    val url =
        HttpUrl.Builder()
            .scheme("https")
            .host(parsed.host.removeSurrounding("[", "]"))
            .port(if (parsed.port < 0) 8766 else parsed.port)
            .build()
    val pin = fingerprint.replace(Regex("[\\s:]"), "").lowercase()
    require(pin.matches(Regex("[a-f0-9]{64}"))) {
        "Enter the 64-digit certificate fingerprint shown on the desktop"
    }
    val trust =
        object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()

            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) {
                throw CertificateException()
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
                val cert =
                    chain.firstOrNull() ?: throw CertificateException("Missing desktop certificate")
                cert.checkValidity()
                val actual =
                    MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") {
                        "%02x".format(it)
                    }
                if (actual != pin)
                    throw CertificateException("Desktop certificate fingerprint mismatch")
            }
        }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val http =
        OkHttpClient.Builder()
            .sslSocketFactory(tls.socketFactory, trust)
            .hostnameVerifier { host, _ ->
                host == url.host
            } // The manually verified identity is the exact certificate.
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(40, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .build()
    return Peer(url, pin, token, http)
}

internal class ServerError(val code: Int, message: String) : IOException(message)

internal fun Response.checked(): Response {
    if (!isSuccessful)
        throw ServerError(code, "Desktop HTTP $code " + body?.string().orEmpty().take(180))
    return this
}

internal fun paired(c: Context): Peer {
    val p = c.getSharedPreferences("studio", 0)
    val local = p.getString("address", "")!!
    val public = p.getString("away", "").orEmpty()
    val token = DeviceSecret().decrypt(p.getString("token", "")!!)
    val fingerprint = p.getString("pin", "")!!
    if (public.isBlank() || public == local) return peer(local, fingerprint, token)
    val cm = c.getSystemService(android.net.ConnectivityManager::class.java)
    val mobile =
        cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true
    val addresses = if (mobile) listOf(public, local) else listOf(local, public)
    var failure: IOException? = null
    for (address in addresses) {
        val candidate = peer(address, fingerprint, token)
        try {
            candidate.http.newCall(candidate.request("/session").head().build()).execute().use {
                it.checked()
            }
            return candidate
        } catch (e: IOException) {
            failure = e
        }
    }
    throw failure ?: IOException("Desktop unavailable")
}

internal fun pairDesktop(c: Context, address: String, pin: String, code: String) {
    val test = peer(address, pin, "")
    val body =
        JSONObject().put("code", code).toString().toRequestBody("application/json".toMediaType())
    val token =
        test.http.newCall(test.request("/pair").post(body).build()).execute().use {
            JSONObject(it.checked().body!!.string()).getString("token")
        }
    c.getSharedPreferences("studio", 0)
        .edit()
        .remove("capabilities")
        .remove("away")
        .putString("address", address)
        .putString("pin", test.pin)
        .putString("token", DeviceSecret().encrypt(token))
        .commit()
    primeCapabilities(c)
}

internal fun refreshCapabilities(c:Context):JSONObject {
    val p=paired(c)
    val data=p.http.newCall(p.request("/models").build()).execute().use{JSONObject(it.checked().body!!.string())}
    val prefs=c.getSharedPreferences("studio",0)
    val edit=prefs.edit().putString("capabilities",data.toString())
    val away=data.getJSONObject("defaults").optString("public_endpoint")
    if(!prefs.contains("away") && away.isNotBlank())edit.putString("away",away)
    edit.apply()
    return data
}
internal fun primeCapabilities(c:Context){
    val prefs=c.getSharedPreferences("studio",0)
    if(prefs.contains("token") && !prefs.contains("capabilities"))runCatching{refreshCapabilities(c)}
}
internal fun discovery(c: Context, found: (String) -> Unit): () -> Unit {
    val nsd = c.getSystemService(NsdManager::class.java)
    val main = Handler(Looper.getMainLooper())
    var closed = false
    val listener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(s: String) {}

            override fun onDiscoveryStopped(s: String) {}

            override fun onServiceLost(s: NsdServiceInfo) {}

            override fun onStartDiscoveryFailed(s: String, i: Int) {}

            override fun onStopDiscoveryFailed(s: String, i: Int) {}

            override fun onServiceFound(s: NsdServiceInfo) {
                nsd.resolveService(
                    s,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo, i: Int) {}

                        override fun onServiceResolved(s: NsdServiceInfo) {
                            val h = s.host?.hostAddress ?: return
                            main.post {
                                if (!closed) found((if (':' in h) "[$h]" else h) + ":" + s.port)
                            }
                        }
                    },
                )
            }
        }
    runCatching { nsd.discoverServices("_lumagallery._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
    return {
        closed = true
        runCatching { nsd.stopServiceDiscovery(listener) }
        Unit
    }
}

internal suspend fun enqueue(c: Context, items: List<MediaItem>, options: JSONObject) {
    val db = LibraryDb.get(c).catalog()
    val list =
        if (options.getString("model") == "fusion") listOf(items) else items.map { listOf(it) }
    for (group in list) {
        val id = UUID.randomUUID()
        val opts =
            JSONObject(options.toString())
                .put("source_names", JSONArray(group.map { it.name }))
                .put("desktop_identity",c.getSharedPreferences("studio",0).getString("pin",""))
                .put("original_capture_identifier", group.first().uri.toString())
        val job =
            Transfer(
                id.toString(),
                group.first().uri.toString(),
                JSONArray(group.map { it.uri.toString() }).toString(),
                opts.toString(),
            )
        db.transfer(job)
        scheduleTransfer(c, id)
    }
}

private fun scheduleTransfer(c: Context, id: UUID) {
    val work =
        OneTimeWorkRequestBuilder<EnhanceWorker>()
            .setId(id)
            .setInputData(workDataOf("id" to id.toString()))
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .build()
    WorkManager.getInstance(c).enqueueUniqueWork("upload-" + id, ExistingWorkPolicy.KEEP, work)
}

internal suspend fun recoverTransfers(c: Context) {
    val queue = LibraryDb.get(c).catalog().history().first()
    val wm = WorkManager.getInstance(c)
    for (job in queue) {
        if (job.result.isNotBlank() || job.status == "Cancelled" || job.status.startsWith("Failed"))
            continue
        val id = UUID.fromString(job.id)
        if (wm.getWorkInfoById(id).get() == null) scheduleTransfer(c, id)
    }
}

internal suspend fun cancelTransfer(context: Context, job: Transfer) {
    val db = LibraryDb.get(context).catalog()
    db.progress(job.id, "Cancelled", 0)
    val manager = WorkManager.getInstance(context)
    manager.cancelWorkById(UUID.fromString(job.id))
    val request =
        OneTimeWorkRequestBuilder<CancelTransfer>()
            .setInputData(workDataOf("id" to job.id))
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .build()
    manager.enqueueUniqueWork("cancel-" + job.id, ExistingWorkPolicy.KEEP, request)
}

class CancelTransfer(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            try {
                val p = paired(applicationContext)
                p.http
                    .newCall(p.request("/requests/" + inputData.getString("id")).delete().build())
                    .execute()
                    .use {
                        if (it.isSuccessful) Result.success()
                        else if (it.code >= 500) Result.retry() else Result.failure()
                    }
            } catch (e: IOException) {
                Result.retry()
            }
        }
}

class EnhanceWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    private val db = LibraryDb.get(c).catalog()
    private val jid = inputData.getString("id") ?: ""
    private val c = applicationContext

    private fun notifyStage(text: String, value: Int) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                "restoration",
                "Photo restoration",
                NotificationManager.IMPORTANCE_LOW,
            )
        )
        runCatching {
            nm.notify(
                jid.hashCode(),
                NotificationCompat.Builder(c, "restoration")
                    .setSmallIcon(android.R.drawable.ic_menu_gallery)
                    .setContentTitle("Luma Gallery")
                    .setContentText(text)
                    .setOnlyAlertOnce(true)
                    .setProgress(100, value, false)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val job = db.job(jid) ?: return@withContext Result.failure()
            if (job.status == "Cancelled" || job.result.isNotBlank())
                return@withContext Result.success()
            try {
                val peer = paired(c)
                val identity=JSONObject(job.options).optString("desktop_identity")
                require(identity.isBlank() || identity==peer.pin){"This job belongs to another paired desktop"}
                var remote = job.remote
                val uris = JSONArray(job.inputs)
                val receiving =
                    remote.isEmpty() ||
                        peer.http.newCall(peer.request("/jobs/$remote").build()).execute().use {
                            JSONObject(it.checked().body!!.string()).getString("status") ==
                                "uploading"
                        }
                if (receiving) {
                    val lengths =
                        (0 until uris.length()).map { i ->
                            c.contentResolver
                                .openAssetFileDescriptor(Uri.parse(uris.getString(i)), "r")
                                ?.use { it.length } ?: -1L
                        }
                    if (lengths.all { it > 0 }) {
                        remote = uploadFrames(c, db, peer, job, uris, lengths)
                    }
                }
                if (remote.isEmpty()) {
                    val multipart =
                        MultipartBody.Builder()
                            .setType(MultipartBody.FORM)
                            .addFormDataPart("options", job.options)
                            .addFormDataPart("request_id", jid)
                    for (i in 0 until uris.length()) {
                        val uri = Uri.parse(uris.getString(i))
                        val resolver = c.contentResolver
                        multipart.addFormDataPart(
                            "images",
                            "source-$i",
                            object : RequestBody() {
                                override fun contentType() =
                                    (resolver.getType(uri) ?: "application/octet-stream")
                                        .toMediaType()

                                override fun contentLength() =
                                    resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
                                        ?: -1L

                                override fun writeTo(sink: BufferedSink) {
                                    val total = contentLength()
                                    requireNotNull(resolver.openInputStream(uri)).use { input ->
                                        val buf = ByteArray(65536)
                                        var written = 0L
                                        var last = 0L
                                        while (true) {
                                            if (isStopped) throw IOException("Transfer stopped")
                                            val n = input.read(buf)
                                            if (n < 0) break
                                            sink.write(buf, 0, n)
                                            written += n
                                            if (written - last >= 1 shl 20) {
                                                last = written
                                                val progress =
                                                    if (total > 0) (written * 100 / total).toInt()
                                                    else 0
                                                runBlocking {
                                                    db.progress(
                                                        jid,
                                                        "Uploading frame ${i+1}",
                                                        progress,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                        )
                    }
                    db.progress(jid, "Uploading", 0)
                    remote =
                        peer.http
                            .newCall(peer.request("/jobs").post(multipart.build()).build())
                            .execute()
                            .use { JSONObject(it.checked().body!!.string()).getString("id") }
                    db.remote(jid, remote)
                }
                val updates =
                    kotlinx.coroutines.channels.Channel<String>(
                        kotlinx.coroutines.channels.Channel.CONFLATED
                    )
                val ws =
                    peer.http.newWebSocket(
                        peer.request("/jobs/$remote/progress").build(),
                        object : WebSocketListener() {
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                updates.trySend(text)
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                updates.close()
                            }

                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                updates.close()
                            }
                        },
                    )
                try {
                    while (true) {
                        ensureActive()
                        if (db.job(jid)?.status == "Cancelled") {
                            peer.http
                                .newCall(peer.request("/jobs/$remote").delete().build())
                                .execute()
                                .close()
                            return@withContext Result.success()
                        }
                        val event =
                            withTimeoutOrNull(3000) { updates.receiveCatching().getOrNull() }
                        val data =
                            JSONObject(
                                event
                                    ?: peer.http
                                        .newCall(peer.request("/jobs/$remote").build())
                                        .execute()
                                        .use { it.checked().body!!.string() }
                            )
                        val state = data.getString("status")
                        if (state == "done") break
                        if (state in listOf("failed", "cancelled"))
                            throw IllegalStateException(data.getString("detail"))
                        db.progress(jid, data.getString("detail"), data.getInt("progress"))
                        notifyStage(data.getString("detail"), data.getInt("progress"))
                        if (event == null) delay(1500)
                    }
                } finally {
                    ws.cancel()
                }
                val meta =
                    peer.http
                        .newCall(peer.request("/jobs/$remote/result.json").build())
                        .execute()
                        .use { it.checked().body!!.string() }
                val json = JSONObject(meta)
                val name =
                    externalItem(c, Uri.parse(job.source)).name.substringBeforeLast('.').take(70) +
                        "_" +
                        (if (json.optString("model") == "signature") PhotoStyle.lookup(json.optString("style")).key
                         else json.getString("model")) +
                        "_" +
                        jid.take(8)
                val resolver = c.contentResolver
                val values =
                    ContentValues().apply {
                        put("_display_name", "$name.png")
                        put("relative_path", "Pictures/Luma/Enhanced/")
                        put("mime_type", "image/png")
                        put("is_pending", 1)
                    }
                val journal = c.getSharedPreferences("publishing", 0)
                val staged = journal.getString(jid, null)?.let { JSONObject(it) }
                val out =
                    staged?.optString("image")?.takeIf { it.isNotBlank() }?.let(Uri::parse)
                        ?: requireNotNull(
                            resolver.insert(
                                MediaStore.Images.Media.getContentUri(
                                    MediaStore.VOLUME_EXTERNAL_PRIMARY
                                ),
                                values,
                            )
                        )
                val alreadyStaged = staged?.optBoolean("downloaded") == true
                var side: Uri? =
                    staged?.optString("sidecar")?.takeIf { it.isNotBlank() }?.let(Uri::parse)
                val receipt = staged ?: JSONObject().put("image", out.toString())
                check(journal.edit().putString(jid, receipt.toString()).commit())
                try {
                    if (!alreadyStaged)
                        peer.http
                            .newCall(peer.request("/jobs/$remote/result.png").build())
                            .execute()
                            .use { resp ->
                                resp.checked().body!!.byteStream().use { src ->
                                    requireNotNull(resolver.openOutputStream(out)).use {
                                        src.copyTo(it)
                                    }
                                }
                            }
                    side =
                        side
                            ?: requireNotNull(
                                resolver.insert(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                    ContentValues().apply {
                                        put("_display_name", "$name.json")
                                        put("relative_path", "Download/Luma/Metadata/")
                                        put("mime_type", "application/json")
                                        put("is_pending", 1)
                                    },
                                )
                            )
                    check(
                        journal
                            .edit()
                            .putString(jid, receipt.put("sidecar", side.toString()).toString())
                            .commit()
                    )
                    if (!alreadyStaged)
                        requireNotNull(resolver.openOutputStream(side)).use {
                            it.write(meta.toByteArray())
                        }
                    check(
                        journal
                            .edit()
                            .putString(jid, receipt.put("downloaded", true).toString())
                            .commit()
                    )
                    ensureActive()
                    LibraryDb.get(c).withTransaction {
                        require(db.job(jid)?.status != "Cancelled") { "Cancelled" }
                        val ready = ContentValues().apply { put("is_pending", 0) }
                        check(
                            resolver.update(side, ready, null, null) == 1 &&
                                resolver.update(out, ready, null, null) == 1
                        )
                        db.link(Variant(out.toString(), job.source))
                        db.transfer(
                            job.copy(
                                remote = remote,
                                result = out.toString(),
                                status = "Saved",
                                progress = 100,
                            )
                        )
                    }
                    journal.edit().remove(jid).apply()
                } catch (t: Throwable) {
                    resolver.delete(out, null, null)
                    side?.let { resolver.delete(it, null, null) }
                    journal.edit().remove(jid).commit()
                    throw t
                }
                notifyStage("Enhanced photograph saved", 100)
                Result.success()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val retry =
                    e is IOException &&
                        (e !is ServerError || e.code in listOf(408, 409, 429, 502, 503, 504))
                db.progress(jid, if (retry) "Waiting for desktop" else "Failed · ${e.message}", 0)
                if (retry) Result.retry() else Result.failure()
            }
        }
}
