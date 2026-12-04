package studio.luma.gallery

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private val streamLock = Mutex()

private data class RemotePhoto(val id: String, val name: String, val model: String)

@Composable
internal fun RemoteLibrary(back: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var peer by remember { mutableStateOf<Peer?>(null) }
    var photos by remember { mutableStateOf(emptyList<RemotePhoto>()) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var cursor by remember { mutableStateOf<Double?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun page(more: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching {
                    withContext(Dispatchers.IO) {
                        val p = paired(c)
                        val path = "/library"
                        val url =
                            p.url
                                .newBuilder()
                                .encodedPath(path)
                                .apply { if (more) addQueryParameter("before", cursor.toString()) }
                                .build()
                        val data =
                            p.http.newCall(p.request(path).url(url).build()).execute().use {
                                JSONObject(it.checked().body!!.string())
                            }
                        Triple(
                            p,
                            data.optDouble("next").takeIf { it.isFinite() },
                            data.getJSONArray("items").let { a ->
                                (0 until a.length()).map { i ->
                                    val o = a.getJSONObject(i)
                                    RemotePhoto(
                                        o.getString("id"),
                                        o.getString("name"),
                                        o.getString("model"),
                                    )
                                }
                            },
                        )
                    }
                }
                .onSuccess { (p, next, items) ->
                    peer = p
                    cursor = next
                    photos = if (more) (photos + items).distinctBy { it.id } else items
                    message = ""
                }
                .onFailure { message = it.message ?: "Desktop unavailable" }
            busy = false
        }
    }
    LaunchedEffect(Unit) { page(false) }
    BackHandler { if (selected != null) selected = null else back() }
    val p = peer
    val photo = photos.firstOrNull { it.id == selected }
    val loader = remember(p) { p?.let { ImageLoader.Builder(c).okHttpClient(it.http).build() } }
    DisposableEffect(loader) { onDispose { loader?.shutdown() } }
    if (p != null && photo != null && loader != null) {
        val root = remember { File(c.cacheDir, "desktop-streams") }
        val key =
            remember(p.pin, photo.id) {
                MessageDigest.getInstance("SHA-256")
                    .digest((p.pin + photo.id).toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }
        var local by remember(key) { mutableStateOf<Uri?>(null) }
        var progress by remember(key) { mutableFloatStateOf(0f) }
        var failure by remember(key) { mutableStateOf("") }
        var attempt by remember { mutableIntStateOf(0) }
        LaunchedEffect(key, attempt) {
            failure = ""
            runCatching {
                    withContext(Dispatchers.IO) {
                        root.mkdirs()
                        val output = File(root, "$key.png")
                        if (!output.isFile) {
                            streamLock.withLock {
                                if (!output.isFile) {
                                    val partial = File(root, "$key.part")
                                    val start = partial.length()
                                    val request = p.request("/jobs/${photo.id}/result.png")
                                    if (start > 0) request.header("Range", "bytes=$start-")
                                    p.http.newCall(request.build()).execute().use { response ->
                                        val range = response.header("Content-Range").orEmpty()
                                        if (
                                            response.code == 416 &&
                                                range == "bytes */$start" &&
                                                start > 0
                                        ) {
                                            check(partial.renameTo(output))
                                            return@use
                                        }
                                        val body = response.checked().body!!
                                        val resumed = response.code == 206 && start > 0
                                        if (resumed)
                                            check(range.startsWith("bytes $start-")) {
                                                "Desktop returned an unexpected byte range"
                                            }
                                        val length = body.contentLength()
                                        val base = if (resumed) start else 0L
                                        body.byteStream().use { input ->
                                            java.io.FileOutputStream(partial, resumed).use { out ->
                                                val bytes = ByteArray(131072)
                                                var received = 0L
                                                while (true) {
                                                    ensureActive()
                                                    val n = input.read(bytes)
                                                    if (n < 0) break
                                                    out.write(bytes, 0, n)
                                                    received += n
                                                    if (length > 0)
                                                        progress =
                                                            (base + received).toFloat() /
                                                                (base + length)
                                                }
                                                check(
                                                    received > 0 &&
                                                        (length < 0 || length == received)
                                                ) {
                                                    "Incomplete photograph"
                                                }
                                            }
                                        }
                                        check(partial.renameTo(output)) {
                                            "Could not cache photograph"
                                        }
                                    }
                                }
                            }
                        }
                        output.setLastModified(System.currentTimeMillis())
                        val cache =
                            root
                                .listFiles()
                                .orEmpty()
                                .filter { it.extension in listOf("png", "part") }
                                .sortedBy { it.lastModified() }
                        var size = cache.sumOf { it.length() }
                        for (f in cache) {
                            if (size <= 384L * 1024 * 1024) break
                            if (f != output) {
                                val bytes = f.length()
                                if (f.delete()) size -= bytes
                            }
                        }
                        FileProvider.getUriForFile(c, c.packageName + ".streams", output)
                    }
                }
                .onSuccess { local = it }
                .onFailure {
                    if (it !is CancellationException) failure = it.message ?: "Stream interrupted"
                }
        }
        Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
            TextButton({ selected = null }) { Text("‹   Desktop results", color = Color.White) }
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val uri = local
                if (uri == null)
                    AsyncImage(
                        remotePreview(p, photo, c),
                        photo.name,
                        imageLoader = loader,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                else StreamInspection(uri, photo.name, { selected = null }) { failure = it }
            }
            if (local == null && failure.isBlank())
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            if (failure.isNotEmpty()) {
                Text(failure, color = Color.White)
                TextButton({ attempt++ }) { Text("Retry download") }
            }
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        photo.name,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(photo.model, color = Color.LightGray)
                }
                local?.let { uri ->
                    TextButton({
                        share(
                            c,
                            listOf(
                                MediaItem(uri, photo.name, "Desktop", 0, false, 0, 0, "image/png")
                            ),
                        )
                    }) {
                        Text("Share", color = Color.White)
                    }
                }
            }
        }
        return
    }
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 16.dp)) {
        TextButton(back) { Text("‹   Desktop studio") }
        Text("Desktop results", style = MaterialTheme.typography.headlineLarge)
        if (message.isNotEmpty()) Text(message)
        if (!busy && photos.isEmpty() && message.isEmpty())
            Text("Completed restorations from this pairing appear here.")
        TextButton({ page(false) }, enabled = !busy) {
            Text(if (busy) "Connecting…" else "Refresh")
        }
        if (p != null && loader != null)
            LazyVerticalGrid(
                GridCells.Adaptive(126.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(photos, key = { it.id }) { entry ->
                    Column(Modifier.clickable { selected = entry.id }) {
                        AsyncImage(
                            remotePreview(p, entry, c),
                            entry.name,
                            imageLoader = loader,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop,
                        )
                        Text(
                            entry.name,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(entry.model, style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (cursor != null)
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        TextButton({ page(true) }, enabled = !busy) { Text("Load more") }
                    }
            }
    }
}

private fun remotePreview(p: Peer, m: RemotePhoto, c: android.content.Context) =
    ImageRequest.Builder(c)
        .data(p.url.newBuilder().encodedPath("/library/${m.id}/preview").build().toString())
        .addHeader("Authorization", "Bearer " + p.token)
        .memoryCacheKey(p.pin + m.id)
        .diskCacheKey(p.pin + m.id)
        .build()
