package studio.luma.gallery

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.Window
import java.io.ByteArrayOutputStream

/** Measure gallery scrolling with its benchmark package's own photographs and no read permission. */
class GalleryUiProbe : Instrumentation() {
    private val owned = mutableListOf<Uri>()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val code = try {
            result.putString("stream", exercise())
            Activity.RESULT_OK
        } catch (e: Throwable) {
            result.putString("stream", e.stackTraceToString())
            Activity.RESULT_CANCELED
        } finally {
            owned.forEach { targetContext.contentResolver.delete(it, null, null) }
        }
        finish(code, result)
    }

    private fun exercise(): String {
        val context = targetContext
        for (permission in listOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )) {
            check(context.checkSelfPermission(permission) == PackageManager.PERMISSION_DENIED)
        }
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val payload = ByteArrayOutputStream()
        val resolver = context.contentResolver
        try {
            repeat(144) { i ->
                bitmap.eraseColor(0xff000000.toInt() or (i * 98641))
                payload.reset()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, payload))
                val uri = checkNotNull(resolver.insert(
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    ContentValues().apply {
                        put("_display_name", "Luma scroll fixture-$i.jpg")
                        put("relative_path", "Pictures/Luma Scroll Fixture/")
                        put("mime_type", "image/jpeg")
                        put("is_pending", 1)
                    },
                ))
                owned += uri
                checkNotNull(resolver.openOutputStream(uri)).use { payload.writeTo(it) }
                check(resolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
            }
        } finally {
            bitmap.recycle()
        }
        check(readMedia(context).map { it.uri }.toSet() == owned.toSet())
        val start = SystemClock.elapsedRealtimeNanos()
        val activity = startActivitySync(
            Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                setDataAndType(owned.last(), "image/jpeg")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        ) as MainActivity
        val launchMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        SystemClock.sleep(1300)
        runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
        SystemClock.sleep(900)
        val durations = mutableListOf<Double>()
        var missed = 0
        var lostMetrics = 0
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
            val total = frame.getMetric(FrameMetrics.TOTAL_DURATION)
            if (total > 0) {
                durations += total / 1e6
                val deadline = frame.getMetric(FrameMetrics.DEADLINE)
                if (deadline > 0 && total > deadline) missed++
            }
            lostMetrics += dropped
        }
        val decor = activity.window.decorView
        val width = decor.width
        val height = decor.height
        check(width > 0 && height > 0 && !activity.isFinishing)
        runOnMainSync {
            activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
        }
        repeat(10) { i -> swipe(width * .5f, height * .32f, height * .72f, i < 5) }
        SystemClock.sleep(450)
        var report = ""
        runOnMainSync {
            activity.window.removeOnFrameMetricsAvailableListener(listener)
            check(durations.size > 30)
            val sorted = durations.sorted()
            val refresh = activity.display?.refreshRate
            report = "PASS 144 synthetic photos, no media read access\n" +
                "activity startup ${"%.2f".format(launchMs)} ms (startActivitySync)\n" +
                "scroll frames=${sorted.size} display=${refresh}Hz " +
                "p50=${"%.2f".format(sorted[sorted.size / 2])}ms " +
                "p95=${"%.2f".format(sorted[(sorted.size * .95).toInt()])}ms " +
                "missedDeadline=$missed droppedMetrics=$lostMetrics"
            activity.finish()
        }
        return report
    }

    private fun swipe(x: Float, high: Float, low: Float, forward: Boolean) {
        val from = if (forward) low else high
        val to = if (forward) high else low
        val start = SystemClock.uptimeMillis()
        for (step in 0..28) {
            val action = when (step) {
                0 -> MotionEvent.ACTION_DOWN
                28 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val y = from + (to - from) * step / 28
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try {
                sendPointerSync(event)
            } finally {
                event.recycle()
            }
            SystemClock.sleep(9)
        }
        SystemClock.sleep(120)
    }
}
