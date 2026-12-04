package studio.luma.gallery

import android.app.Instrumentation
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.work.WorkManager
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/**
 * Executes in a separate package so pairing, database, app preferences and test images are
 * isolated.
 */
class TransferProbe : Instrumentation() {
    private lateinit var args: Bundle
    private val owned = mutableListOf<Uri>()

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        args = arguments
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            runBlocking(Dispatchers.IO) { withTimeout(120_000L) { exercise() } }
            result.putString(
                "stream",
                "PASS pinned pairing, actual queued EnhanceWorker, sidecar, source hash, variant link, cancellation",
            )
            finish(android.app.Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            result.putString("stream", e.stackTraceToString())
            finish(android.app.Activity.RESULT_CANCELED, result)
        } finally {
            for (uri in owned.reversed()) runCatching {
                targetContext.contentResolver.delete(uri, null, null)
            }
        }
    }

    private fun fixture(width: Int, height: Int): Uri {
        val resolver = targetContext.contentResolver
        val out =
            checkNotNull(
                resolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    ContentValues().apply {
                        put("_display_name", "transfer-probe-" + UUID.randomUUID() + ".jpg")
                        put("relative_path", "Pictures/Luma Transfer Probe/")
                        put("is_pending", 1)
                        put("mime_type", "image/jpeg")
                    },
                )
            )
        owned.add(out)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val random = java.util.Random(47L)
        val row = IntArray(width)
        for (y in 0 until height) {
            for (x in row.indices) row[x] = 0xff000000.toInt() or (random.nextInt() and 0xffffff)
            bitmap.setPixels(row, 0, width, 0, y, width, 1)
        }
        checkNotNull(resolver.openOutputStream(out)).use {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
        }
        bitmap.recycle()
        check(resolver.update(out, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
        return out
    }

    private fun hash(uri: Uri): String {
        val sha = MessageDigest.getInstance("SHA-256")
        targetContext.contentResolver.openInputStream(uri)!!.use { input ->
            val block = ByteArray(65536)
            while (true) {
                val n = input.read(block)
                if (n < 0) break
                sha.update(block, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun exercise() {
        val c = targetContext
        val db = LibraryDb.get(c).catalog()
        val address = checkNotNull(args.getString("address"))
        val pin = checkNotNull(args.getString("pin"))
        val code = checkNotNull(args.getString("pair"))
        val invalid = if (pin.first() == 'a') "b" + pin.drop(1) else "a" + pin.drop(1)
        val failure = runCatching { pairDesktop(c, address, invalid, code) }.exceptionOrNull()
        check(
            failure is javax.net.ssl.SSLException ||
                failure?.cause is java.security.cert.CertificateException
        ) {
            "Incorrect fingerprint was not rejected by TLS"
        }
        pairDesktop(c, address, pin, code)
        c.getSharedPreferences("studio", 0)
            .edit()
            .putString("address", "127.0.0.1:1")
            .putString("away", address)
            .commit()
        val client = paired(c)
        val models =
            client.http.newCall(client.request("/models").build()).execute().use {
                JSONObject(it.checked().body!!.string())
            }
        check(models.getJSONObject("models").has("opencv"))
        val resolver = c.contentResolver
        suspend fun submit(source: Uri): Transfer {
            enqueue(c, listOf(externalItem(c, source)), JSONObject().put("model", "opencv"))
            return db.history().first().first { it.source == source.toString() }
        }
        suspend fun waitFor(job: Transfer, ready: (Transfer) -> Boolean): Transfer {
            var current = job
            while (!ready(current)) {
                check(!current.status.startsWith("Failed")) { current.status }
                delay(35L)
                current = checkNotNull(db.job(job.id))
            }
            return current
        }
        val source = fixture(737, 463)
        val digest = hash(source)
        val first = submit(source)
        val done = waitFor(first) { it.status == "Saved" }
        val out = Uri.parse(done.result)
        owned.add(out)
        check(out != source && done.progress == 100)
        check(
            db.groups().first().any { it.uri == out.toString() && it.source == source.toString() }
        )
        val returned = resolver.openInputStream(out)!!.use { BitmapFactory.decodeStream(it) }
        check(returned.width == 737 && returned.height == 463)
        returned.recycle()
        val name = externalItem(c, out).name.substringBeforeLast('.') + ".json"
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val side =
            resolver
                .query(
                    downloads,
                    arrayOf("_id"),
                    "_display_name=? AND is_pending=0",
                    arrayOf(name),
                    null,
                )!!
                .use {
                    check(it.moveToFirst()) { "Published sidecar missing" }
                    ContentUris.withAppendedId(downloads, it.getLong(0))
                }
        owned.add(side)
        val report =
            resolver.openInputStream(side)!!.use { JSONObject(it.bufferedReader().readText()) }
        check(report.getString("original_hash") == digest && hash(source) == digest)
        check(report.getString("original_capture_identifier") == source.toString())
        check(
            report.getString("model") == "opencv" &&
                report.getJSONArray("original_resolution").toString() == "[737,463]"
        )
        check(report.getJSONArray("output_resolution").toString() == "[737,463]")
        val large = fixture(3120, 2080)
        val largeHash = hash(large)
        val second = submit(large)
        val ongoing = waitFor(second) { it.remote.isNotEmpty() }
        cancelTransfer(c, ongoing)
        while (true) {
            val state =
                client.http
                    .newCall(client.request("/jobs/" + ongoing.remote).build())
                    .execute()
                    .use { JSONObject(it.checked().body!!.string()).getString("status") }
            if (state == "cancelled") break
            check(state != "done" && state != "failed") { "Job reached $state before cancellation" }
            delay(60)
        }
        val wm = WorkManager.getInstance(c)
        while (
            wm.getWorkInfoById(UUID.fromString(second.id))
                .get(3, TimeUnit.SECONDS)
                ?.state
                ?.isFinished != true
        ) delay(50L)
        val stopped = checkNotNull(db.job(second.id))
        check(stopped.status == "Cancelled" && stopped.result.isEmpty() && hash(large) == largeHash)
        check(db.groups().first().none { it.source == large.toString() })
    }
}
