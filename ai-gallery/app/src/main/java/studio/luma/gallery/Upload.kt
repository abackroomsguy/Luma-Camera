package studio.luma.gallery

import android.content.Context
import android.net.Uri
import java.io.EOFException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal suspend fun uploadFrames(
    context: Context,
    db: Catalog,
    peer: Peer,
    job: Transfer,
    uris: JSONArray,
    lengths: List<Long>,
): String {
    val spec =
        JSONObject()
            .put("request_id", job.id)
            .put("options", JSONObject(job.options))
            .put("sizes", JSONArray(lengths))
    val request =
        peer
            .request("/uploads")
            .post(spec.toString().toRequestBody("application/json".toMediaType()))
            .build()
    val response =
        peer.http.newCall(request).execute().use { JSONObject(it.checked().body!!.string()) }
    val id = response.getString("id")
    db.remote(job.id, id)
    if (response.getString("status") != "uploading") return id
    val offsets = response.getJSONArray("offsets")
    val bytes = ByteArray(response.getInt("chunk_size").coerceIn(1, 1 shl 20))
    val binary = "application/octet-stream".toMediaType()
    val total = lengths.sum()
    var committed = (lengths.indices).sumOf { offsets.getLong(it) }
    for (i in lengths.indices) {
        val uri = Uri.parse(uris.getString(i))
        var offset = offsets.getLong(i)
        if (offset == lengths[i]) continue
        require(offset in 0..lengths[i]) { "Invalid desktop upload position" }
        requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            var remaining = offset
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val skipped = input.skip(remaining)
                if (skipped > 0) remaining -= skipped
                else {
                    if (input.read() < 0) throw EOFException("Source ended before saved position")
                    remaining--
                }
            }
            while (offset < lengths[i]) {
                currentCoroutineContext().ensureActive()
                val count = minOf(bytes.size.toLong(), lengths[i] - offset).toInt()
                var n = 0
                while (n < count) {
                    val read = input.read(bytes, n, count - n)
                    if (read < 0) throw EOFException("Source ended during upload")
                    n += read
                }
                val path = "/uploads/$id/$i"
                val url =
                    peer.url
                        .newBuilder()
                        .encodedPath(path)
                        .addQueryParameter("offset", offset.toString())
                        .build()
                val chunk =
                    peer.request(path).url(url).put(bytes.toRequestBody(binary, 0, n)).build()
                val end =
                    peer.http.newCall(chunk).execute().use {
                        JSONObject(it.checked().body!!.string()).getLong("offset")
                    }
                check(end == offset + n) { "Desktop did not confirm the entire chunk" }
                committed += n
                offset = end
                db.progress(
                    job.id,
                    "Uploading frame ${i+1} of ${lengths.size}",
                    (committed * 100 / total).toInt(),
                )
            }
        }
    }
    val hashes = JSONArray()
    for (i in lengths.indices) {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        requireNotNull(context.contentResolver.openInputStream(Uri.parse(uris.getString(i)))).use {
            input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(bytes)
                if (n < 0) break
                hash.update(bytes, 0, n)
            }
        }
        hashes.put(hash.digest().joinToString("") { "%02x".format(it) })
    }
    val confirm =
        JSONObject()
            .put("hashes", hashes)
            .toString()
            .toRequestBody("application/json".toMediaType())
    peer.http.newCall(peer.request("/uploads/$id/finish").post(confirm).build()).execute().use {
        it.checked()
    }
    return id
}
