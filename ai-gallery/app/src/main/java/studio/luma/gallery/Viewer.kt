package studio.luma.gallery

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.util.LruCache
import android.util.Size
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.exifinterface.media.ExifInterface
import java.text.DateFormat
import java.util.Date
import kotlin.math.*
import kotlinx.coroutines.*

private data class Tile(val sample: Int, val x: Int, val y: Int) {
    fun rect(width: Int, height: Int): Rect {
        val span = sample * 384
        return Rect(x * span, y * span, min((x + 1) * span, width), min((y + 1) * span, height))
    }
}

private data class Layer(
    val preview: Bitmap,
    val decoder: BitmapRegionDecoder?,
    val rotation: Int,
    val flipped: Boolean,
    val histogram: IntArray,
) {
    val rotated = rotation % 180 != 0
    val rawW = decoder?.width ?: preview.width
    val rawH = decoder?.height ?: preview.height
    val w = if (decoder != null && rotated) rawH else rawW
    val h = if (decoder != null && rotated) rawW else rawH
    val cache =
        object : LruCache<Tile, Bitmap>(24 * 1024 * 1024) {
            override fun sizeOf(key: Tile, value: Bitmap) = value.allocationByteCount
        }
    var requested = listOf<Tile>()
    var reading = false
    val unsupported = mutableSetOf<Tile>()
}

private fun readLayer(context: Context, uri: Uri): Layer {
    val resolver = context.contentResolver
    val exif = runCatching { resolver.openInputStream(uri)?.use { ExifInterface(it) } }.getOrNull()
    val preview =
        runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) {
                    decoder,
                    info,
                    _ ->
                    val ratio = min(1.0, 1440.0 / max(info.size.width, info.size.height))
                    decoder.setTargetSize(
                        max(1, (info.size.width * ratio).roundToInt()),
                        max(1, (info.size.height * ratio).roundToInt()),
                    )
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }
            .getOrElse {
                val thumb =
                    runCatching { resolver.loadThumbnail(uri, Size(1024, 1024), null) }
                        .getOrElse { failure ->
                            val embedded = exif?.thumbnailBitmap ?: throw failure
                            val matrix =
                                android.graphics.Matrix().apply {
                                    if (exif.isFlipped) postScale(-1f, 1f)
                                    postRotate(exif.rotationDegrees.toFloat())
                                }
                            Bitmap.createBitmap(
                                embedded,
                                0,
                                0,
                                embedded.width,
                                embedded.height,
                                matrix,
                                true,
                            )
                        }
                if (thumb.config == Bitmap.Config.HARDWARE)
                    thumb.copy(Bitmap.Config.ARGB_8888, false)
                else thumb
            }
    val decoder =
        runCatching { resolver.openInputStream(uri)?.use { BitmapRegionDecoder.newInstance(it) } }
            .getOrNull()
    val bins = IntArray(64)
    val pixels =
        Bitmap.createScaledBitmap(preview, min(160, preview.width), min(160, preview.height), true)
    val samples = IntArray(pixels.width * pixels.height)
    pixels.getPixels(samples, 0, pixels.width, 0, 0, pixels.width, pixels.height)
    for (p in samples) {
        val luminance =
            (54 * AndroidColor.red(p) + 183 * AndroidColor.green(p) + 19 * AndroidColor.blue(p)) shr
                8
        bins[luminance / 4]++
    }
    if (pixels !== preview) pixels.recycle()
    return Layer(preview, decoder, exif?.rotationDegrees ?: 0, exif?.isFlipped ?: false, bins)
}

private enum class Compare(val title: String) {
    PHOTO("Photo"),
    WIPE("Slider"),
    PAIR("Side by side"),
}

private class InspectionView(context: Context) : View(context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val layers = mutableMapOf<Uri, Layer>()
    var before: Uri? = null
    var after: Uri? = null
    var mode = Compare.PHOTO
    var degrees = 0
    var histogram = false
    var onTap: () -> Unit = {}
    var onExit: () -> Unit = {}
    var onPage: (Int) -> Unit = {}
    var error: (String) -> Unit = {}
    private val pending = mutableSetOf<Uri>()
    private var closed = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var zoom = 1f
    private var centerX = .5f
    private var centerY = .5f
    private var split = .5f
    private var divider = false
    private var held = false
    private var multiTouch = false
    private var gestureX = 0f
    private var gestureY = 0f
    private var dragX = 0f
    private var dragY = 0f
    private var tween: ValueAnimator? = null
    private val gestures =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!divider) performClick()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val layer = layers[after] ?: return true
                    val start = zoom
                    val tapX = e.x
                    val tapY = e.y
                    val end =
                        if (zoom > 1.02f) 1f
                        else max(2f, 1f / fittedScale(layer, paneWidth())).coerceAtMost(32f)
                    tween?.cancel()
                    tween =
                        ValueAnimator.ofFloat(start, end).apply {
                            duration = 210
                            addUpdateListener { scaleTo(it.animatedValue as Float, tapX, tapY) }
                            start()
                        }
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (mode != Compare.PHOTO && !divider && !multiTouch) {
                        held = true
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        invalidate()
                    }
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    dx: Float,
                    dy: Float,
                ): Boolean {
                    if (multiTouch || divider || held) return true
                    if (zoom > 1f) pan(dx, dy)
                    else if (mode == Compare.PHOTO) {
                        if (abs(gestureX) > abs(gestureY)) dragX = gestureX * .7f
                        else dragY = max(0f, gestureY * .8f)
                        invalidate()
                    }
                    return true
                }
            },
        )
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private val scaler =
        ScaleGestureDetector(
                context,
                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                        multiTouch = true
                        lastFocusX = detector.focusX
                        lastFocusY = detector.focusY
                        return true
                    }

                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                        scaleTo(
                            (zoom * detector.scaleFactor).coerceIn(1f, 64f),
                            lastFocusX,
                            lastFocusY,
                        )
                        pan(lastFocusX - detector.focusX, lastFocusY - detector.focusY)
                        lastFocusX = detector.focusX
                        lastFocusY = detector.focusY
                        return true
                    }
                },
            )
            .apply { isQuickScaleEnabled = false }

    fun configure(
        source: Uri?,
        result: Uri,
        comparison: Compare,
        angle: Int,
        showHistogram: Boolean,
    ) {
        if (after != result || before != source || mode != comparison || angle != degrees) {
            zoom = 1f
            centerX = .5f
            centerY = .5f
            held = false
            dragX = 0f
            dragY = 0f
        }
        before = source
        after = result
        mode = comparison
        degrees = angle
        histogram = showHistogram
        val visible = setOfNotNull(result, source.takeIf { mode != Compare.PHOTO })
        for (uri in layers.keys.toList() - visible) disposeLayer(layers.remove(uri))
        visible.forEach { uri ->
            if (uri !in layers && pending.add(uri))
                scope.launch(NonCancellable) {
                    val layer =
                        withContext(Dispatchers.IO) {
                            runCatching { readLayer(context.applicationContext, uri) }
                        }
                    pending.remove(uri)
                    val decoded = layer.getOrNull()
                    if (decoded != null) {
                        if (!closed && (uri == after || uri == before && mode != Compare.PHOTO))
                            layers[uri] = decoded
                        else disposeLayer(decoded)
                    } else if (!closed && uri == after) error("This file has no readable preview.")
                    invalidate()
                }
        }
        invalidate()
    }

    private fun disposeLayer(layer: Layer?) {
        layer?.requested = emptyList()
        layer?.cache?.evictAll()
        // RegionDecoder holds native resources. Serialize disposal with decoding.
        layer?.decoder?.let { decoder ->
            CoroutineScope(Dispatchers.IO).launch { synchronized(decoder) { decoder.recycle() } }
        }
    }

    fun close() {
        closed = true
        tween?.cancel()
        scope.cancel()
        layers.values.forEach(::disposeLayer)
        layers.clear()
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    private fun paneWidth() = if (mode == Compare.PAIR) width / 2f else width.toFloat()

    private fun photoWidth(layer: Layer) = if (degrees % 180 == 0) layer.w else layer.h

    private fun photoHeight(layer: Layer) = if (degrees % 180 == 0) layer.h else layer.w

    private fun fittedScale(layer: Layer, pane: Float) =
        min(pane / photoWidth(layer), height.toFloat() / photoHeight(layer))

    private fun pan(dx: Float, dy: Float) {
        val layer = layers[after] ?: return
        val scale = fittedScale(layer, paneWidth()) * zoom
        centerX += dx / (photoWidth(layer) * scale)
        centerY += dy / (photoHeight(layer) * scale)
        clampCenter(layer)
        invalidate()
    }

    private fun clampCenter(layer: Layer) {
        val scale = fittedScale(layer, paneWidth()) * zoom
        val marginX = min(.5f, paneWidth() / (2 * photoWidth(layer) * scale))
        val marginY = min(.5f, height / (2 * photoHeight(layer) * scale))
        centerX = centerX.coerceIn(marginX, 1f - marginX)
        centerY = centerY.coerceIn(marginY, 1f - marginY)
    }

    private fun scaleTo(value: Float, x: Float, y: Float) {
        val layer = layers[after] ?: return
        val pane = paneWidth()
        if (pane <= 0f || height == 0) return
        val old = zoom
        zoom = value
        val delta = (1f / old - 1f / zoom) / fittedScale(layer, pane)
        centerX += ((x % pane) - pane / 2) * delta / photoWidth(layer)
        centerY += (y - height / 2f) * delta / photoHeight(layer)
        clampCenter(layer)
        invalidate()
    }

    private var downX = 0f
    private var downY = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tween?.cancel()
                downX = event.x
                downY = event.y
                gestureX = 0f
                gestureY = 0f
                multiTouch = false
                divider =
                    mode == Compare.WIPE &&
                        abs(event.x - width * split) < resources.displayMetrics.density * 20
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                divider = false
                held = false
                multiTouch = true
                dragX = 0f
                dragY = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                gestureX = event.x - downX
                gestureY = event.y - downY
                if (divider) {
                    split = (event.x / width).coerceIn(.02f, .98f)
                    invalidate()
                }
            }
        }
        scaler.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (
            event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            if (
                event.actionMasked == MotionEvent.ACTION_UP &&
                    !multiTouch &&
                    zoom == 1f &&
                    mode == Compare.PHOTO
            ) {
                val threshold = 56 * resources.displayMetrics.density
                if (gestureY > threshold && gestureY > abs(gestureX) * 1.2) onExit()
                else if (abs(gestureX) > threshold && abs(gestureX) > abs(gestureY))
                    onPage(if (gestureX < 0) 1 else -1)
            }
            held = false
            if (dragX != 0f || dragY != 0f) {
                val x = dragX
                val y = dragY
                tween =
                    ValueAnimator.ofFloat(1f, 0f).apply {
                        duration = 140
                        addUpdateListener {
                            dragX = x * (it.animatedValue as Float)
                            dragY = y * (it.animatedValue as Float)
                            invalidate()
                        }
                        start()
                    }
            }
            invalidate()
        }
        return true
    }

    override fun onDraw(canvas: AndroidCanvas) {
        super.onDraw(canvas)
        canvas.save()
        canvas.translate(dragX, dragY)
        val active = layers[after]
        val original = layers[before]
        val pane = paneWidth()
        if (mode == Compare.PAIR) {
            original?.let { drawLayer(canvas, it, 0f, pane) }
            (if (held) original else active)?.let { drawLayer(canvas, it, pane, pane) }
        } else {
            active?.let { drawLayer(canvas, it, 0f, pane) }
            if (mode == Compare.WIPE && original != null) {
                canvas.save()
                canvas.clipRect(0f, 0f, if (held) pane else pane * split, height.toFloat())
                drawLayer(canvas, original, 0f, pane)
                canvas.restore()
                if (!held) {
                    val density = resources.displayMetrics.density
                    paint.color = AndroidColor.WHITE
                    paint.strokeWidth = density
                    canvas.drawLine(pane * split, 0f, pane * split, height.toFloat(), paint)
                    canvas.drawRoundRect(
                        pane * split - 5 * density,
                        height / 2f - 18 * density,
                        pane * split + 5 * density,
                        height / 2f + 18 * density,
                        5 * density,
                        5 * density,
                        paint,
                    )
                }
            }
        }
        canvas.restore()
        if (histogram && active != null) {
            val density = resources.displayMetrics.density
            val chart =
                RectF(16 * density, height * .71f, 144 * density, height * .71f + 52 * density)
            paint.color = 0xA0101010.toInt()
            canvas.drawRoundRect(chart, 6 * density, 6 * density, paint)
            paint.color = 0xffe6e9e9.toInt()
            val peak = (active.histogram.maxOrNull() ?: 1).coerceAtLeast(1)
            for ((i, v) in active.histogram.withIndex()) {
                val left = chart.left + i * chart.width() / 64
                canvas.drawRect(
                    left,
                    chart.bottom - chart.height() * sqrt(v.toFloat() / peak),
                    left + chart.width() / 64,
                    chart.bottom,
                    paint,
                )
            }
        }
    }

    private fun drawLayer(canvas: AndroidCanvas, layer: Layer, left: Float, pane: Float) {
        val scale = fittedScale(layer, pane) * zoom
        val cx = left + pane / 2 - (centerX - .5f) * photoWidth(layer) * scale
        val cy = height / 2f - (centerY - .5f) * photoHeight(layer) * scale
        paint.color = AndroidColor.WHITE
        canvas.save()
        canvas.clipRect(left, 0f, left + pane, height.toFloat())
        canvas.translate(cx, cy)
        canvas.scale(scale, scale)
        canvas.rotate(degrees.toFloat())
        canvas.drawBitmap(
            layer.preview,
            null,
            RectF(-layer.w / 2f, -layer.h / 2f, layer.w / 2f, layer.h / 2f),
            paint,
        )
        if (layer.decoder != null && scale * layer.w > layer.preview.width * 1.05f) {
            canvas.rotate(layer.rotation.toFloat())
            if (layer.flipped) canvas.scale(-1f, 1f)
            canvas.translate(-layer.rawW / 2f, -layer.rawH / 2f)
            val bounds = canvas.clipBounds
            if (bounds.intersect(0, 0, layer.rawW, layer.rawH)) {
                var sample = 1
                while (sample <= 512 && sample * 2 * scale <= 1f) sample *= 2
                // A viewport can fall between pyramid levels or straddle tile edges.
                // Keep all visible tiles inside the budget, avoiding repeated eviction.
                fun visibleBytes(level: Int): Long {
                    val span = level * 384
                    val cols = (bounds.right - 1) / span - bounds.left / span + 1
                    val rows = (bounds.bottom - 1) / span - bounds.top / span + 1
                    return cols.toLong() * rows * 384 * 384 * 4
                }
                while (sample <= 512 && visibleBytes(sample) > layer.cache.maxSize()) sample *= 2
                val span = sample * 384
                val wanted = mutableListOf<Tile>()
                for (y in bounds.top / span..(bounds.bottom - 1) / span) for (x in
                    bounds.left / span..(bounds.right - 1) / span) {
                    val key = Tile(sample, x, y)
                    val bitmap = layer.cache.get(key)
                    if (bitmap == null) {
                        if (key !in layer.unsupported) wanted.add(key)
                    } else canvas.drawBitmap(bitmap, null, key.rect(layer.rawW, layer.rawH), paint)
                }
                layer.requested = wanted
                fetch(layer)
            }
        } else layer.requested = emptyList()
        canvas.restore()
    }

    private fun fetch(layer: Layer) {
        val decoder = layer.decoder ?: return
        if (layer.reading || layer.requested.isEmpty()) return
        layer.reading = true
        scope.launch {
            try {
                while (layer.requested.isNotEmpty()) {
                    val key = layer.requested.first()
                    val bitmap =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                    synchronized(decoder) {
                                        if (decoder.isRecycled) null
                                        else
                                            decoder.decodeRegion(
                                                key.rect(layer.rawW, layer.rawH),
                                                BitmapFactory.Options().apply {
                                                    inSampleSize = key.sample
                                                },
                                            )
                                    }
                                }
                                .getOrNull()
                        }
                    if (bitmap != null) layer.cache.put(key, bitmap) else layer.unsupported.add(key)
                    layer.requested = layer.requested.filter { it != key }
                    postInvalidateOnAnimation()
                }
            } finally {
                layer.reading = false
            }
        }
    }
}

private val Chrome = Color(0xe01b1b1e)
private val SoftWhite = Color(0xFFBBBBC2)

private enum class Symbol {
    BACK,
    INFO,
    HEART,
    SHARE,
    EDIT,
    AI,
    ROTATE,
    HISTOGRAM,
    COMPARE,
}

@Composable
private fun ViewerButton(
    symbol: Symbol,
    label: String,
    active: Boolean = false,
    labeled: Boolean = false,
    click: () -> Unit,
) {
    val ink = if (active) Color(0xffffd29b) else Color.White
    Column(
        Modifier.clip(RoundedCornerShape(18.dp))
            .clickable(role = Role.Button, onClickLabel = label, onClick = click)
            .semantics { contentDescription = label }
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .widthIn(min = 32.dp)
            .heightIn(min = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Canvas(Modifier.size(21.dp)) {
            val u = size.minDimension / 24f
            val stroke = Stroke(width = 1.65f * u, cap = StrokeCap.Round)
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
                drawLine(
                    ink,
                    Offset(x1 * u, y1 * u),
                    Offset(x2 * u, y2 * u),
                    1.65f * u,
                    StrokeCap.Round,
                )
            fun dot(x: Float, y: Float, radius: Float) =
                drawCircle(ink, radius * u, Offset(x * u, y * u), style = stroke)
            fun path(block: Path.() -> Unit) = drawPath(Path().apply(block), ink, style = stroke)
            when (symbol) {
                Symbol.BACK -> {
                    line(14.5f, 4f, 6.5f, 12f)
                    line(6.5f, 12f, 14.5f, 20f)
                }
                Symbol.INFO -> {
                    dot(12f, 12f, 9f)
                    line(12f, 11f, 12f, 17f)
                    drawCircle(ink, u, Offset(12 * u, 7.5f * u))
                }
                Symbol.HEART -> {
                    val heart =
                        Path().apply {
                            moveTo(12 * u, 20 * u)
                            cubicTo(7 * u, 16 * u, 2 * u, 12 * u, 2 * u, 8 * u)
                            cubicTo(2 * u, 2 * u, 9 * u, 2 * u, 12 * u, 7 * u)
                            cubicTo(15 * u, 2 * u, 22 * u, 2 * u, 22 * u, 8 * u)
                            cubicTo(22 * u, 12 * u, 17 * u, 16 * u, 12 * u, 20 * u)
                            close()
                        }
                    if (active) drawPath(heart, ink) else drawPath(heart, ink, style = stroke)
                }
                Symbol.SHARE -> {
                    dot(5f, 12f, 2.4f)
                    dot(18f, 5f, 2.4f)
                    dot(18f, 19f, 2.4f)
                    line(7.5f, 10.8f, 15.7f, 6.3f)
                    line(7.5f, 13.2f, 15.7f, 17.7f)
                }
                Symbol.EDIT -> {
                    path {
                        moveTo(3 * u, 20 * u)
                        lineTo(4 * u, 15 * u)
                        lineTo(16 * u, 3 * u)
                        lineTo(21 * u, 8 * u)
                        lineTo(9 * u, 20 * u)
                        close()
                    }
                    line(13.5f, 5.5f, 18.5f, 10.5f)
                }
                Symbol.AI -> {
                    path {
                        moveTo(10 * u, 3 * u)
                        quadraticTo(10 * u, 11 * u, 18 * u, 12 * u)
                        quadraticTo(11 * u, 13 * u, 10 * u, 21 * u)
                        quadraticTo(9 * u, 13 * u, 2 * u, 12 * u)
                        quadraticTo(9 * u, 11 * u, 10 * u, 3 * u)
                        close()
                    }
                    line(19f, 1f, 19f, 7f)
                    line(16f, 4f, 22f, 4f)
                }
                Symbol.ROTATE -> {
                    path {
                        moveTo(5 * u, 11 * u)
                        cubicTo(4 * u, 1 * u, 21 * u, 2 * u, 20 * u, 13 * u)
                    }
                    line(5f, 11f, 2f, 8f)
                    line(5f, 11f, 8f, 8f)
                    path {
                        moveTo(7 * u, 14 * u)
                        lineTo(15 * u, 12 * u)
                        lineTo(17 * u, 20 * u)
                        lineTo(9 * u, 22 * u)
                        close()
                    }
                }
                Symbol.HISTOGRAM -> {
                    line(3f, 20f, 21f, 20f)
                    line(5f, 16f, 5f, 20f)
                    line(9f, 10f, 9f, 20f)
                    line(13f, 4f, 13f, 20f)
                    line(17f, 9f, 17f, 20f)
                    line(21f, 15f, 21f, 20f)
                }
                Symbol.COMPARE -> {
                    path {
                        moveTo(3 * u, 5 * u)
                        lineTo(21 * u, 5 * u)
                        lineTo(21 * u, 19 * u)
                        lineTo(3 * u, 19 * u)
                        close()
                    }
                    line(12f, 2f, 12f, 22f)
                }
            }
        }
        if (labeled) Text(label, color = ink, fontSize = 11.sp, maxLines = 1)
    }
}

private data class Detail(val name: String, val value: String)

private fun fileDetails(context: Context, item: MediaItem): List<Detail> = buildList {
    add(Detail("File", item.name))
    if (item.album.isNotBlank()) add(Detail("Album", item.album))
    if (item.date > 0) add(Detail("Date", DateFormat.getDateTimeInstance().format(Date(item.date))))
    if (item.width > 0 && item.height > 0)
        add(Detail("Dimensions", "${item.width} × ${item.height}"))
    if (item.mime.isNotBlank()) add(Detail("Format", item.mime))
    runCatching {
        context.contentResolver.openAssetFileDescriptor(item.uri, "r")?.use {
            if (it.length >= 0)
                add(
                    Detail("Size", android.text.format.Formatter.formatFileSize(context, it.length))
                )
        }
    }
    if (!item.video)
        runCatching {
            context.contentResolver.openInputStream(item.uri)?.use { stream ->
                val tags = ExifInterface(stream)
                val fields =
                    listOf(
                        "Camera maker" to ExifInterface.TAG_MAKE,
                        "Camera" to ExifInterface.TAG_MODEL,
                        "Lens" to ExifInterface.TAG_LENS_MODEL,
                        "Captured" to ExifInterface.TAG_DATETIME_ORIGINAL,
                        "Exposure time (s)" to ExifInterface.TAG_EXPOSURE_TIME,
                        "Aperture" to ExifInterface.TAG_F_NUMBER,
                        "ISO" to ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                        "Focal length (mm)" to ExifInterface.TAG_FOCAL_LENGTH,
                        "Description" to ExifInterface.TAG_IMAGE_DESCRIPTION,
                        "Software" to ExifInterface.TAG_SOFTWARE,
                        "Copyright" to ExifInterface.TAG_COPYRIGHT,
                    )
                for ((label, tag) in fields) tags
                    .getAttribute(tag)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?.let { add(Detail(label, it)) }
            }
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Viewer(
    item: MediaItem,
    items: List<MediaItem>,
    favorite: Boolean,
    variants: List<MediaItem>,
    onOpen: (MediaItem) -> Unit,
    onBack: () -> Unit,
    onFavorite: () -> Unit,
    onEdit: () -> Unit,
    onEnhance: () -> Unit,
    onShare: () -> Unit,
    onDiscardVersion: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val group = remember(variants, item) { (variants + item).distinctBy { it.uri } }
    val original = group.first()
    val scope = rememberCoroutineScope()
    var chrome by remember { mutableStateOf(true) }
    var mode by remember(group.map { it.uri }) { mutableStateOf(Compare.PHOTO) }
    var rotation by remember(item.uri) { mutableIntStateOf(0) }
    var histogram by remember { mutableStateOf(false) }
    var sheet by remember(item.uri) { mutableStateOf<String?>(null) }
    var error by remember(item.uri) { mutableStateOf<String?>(null) }
    val window = (context as? Activity)?.window
    DisposableEffect(window, chrome) {
        val insets = window?.insetsController
        val oldAppearance = insets?.systemBarsAppearance ?: 0
        val flags =
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        insets?.setSystemBarsAppearance(0, flags)
        insets?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (chrome) insets?.show(WindowInsets.Type.systemBars())
        else insets?.hide(WindowInsets.Type.systemBars())
        onDispose {
            insets?.show(WindowInsets.Type.systemBars())
            insets?.setSystemBarsAppearance(oldAppearance, flags)
        }
    }
    BackHandler {
        when {
            sheet != null -> sheet = null
            mode != Compare.PHOTO -> mode = Compare.PHOTO
            else -> onBack()
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (item.video) {
            key(item.uri) {
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                            setOnPreparedListener {
                                it.isLooping = false
                                start()
                            }
                            setOnErrorListener { _, _, _ ->
                                error = "This video could not be played."
                                true
                            }
                            setVideoURI(item.uri)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().align(Alignment.Center),
                    onRelease = { it.stopPlayback() },
                    update = {},
                )
            }
        } else {
            AndroidView(
                factory = { InspectionView(it) },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.close() },
                update = { view ->
                    view.contentDescription = item.name
                    view.onTap = { chrome = !chrome }
                    view.onExit = onBack
                    view.onPage = { direction ->
                        val index = items.indexOfFirst { it.uri == item.uri }
                        if (index >= 0) items.getOrNull(index + direction)?.let(onOpen)
                    }
                    view.error = { error = it }
                    view.configure(original.uri, item.uri, mode, rotation, histogram)
                },
            )
        }
        error?.let {
            Text(
                it,
                color = Color.White,
                modifier =
                    Modifier.align(Alignment.Center).background(Chrome, CircleShape).padding(16.dp),
            )
        }
        AnimatedVisibility(
            chrome,
            Modifier.align(Alignment.TopCenter),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Row(
                Modifier.fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.background(Chrome, CircleShape)) {
                    ViewerButton(Symbol.BACK, "Back", click = onBack)
                }
                Spacer(Modifier.width(10.dp))
                Column(
                    Modifier.weight(1f)
                        .wrapContentWidth(Alignment.Start)
                        .background(Chrome, RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(
                        if (item.date > 0)
                            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(item.date))
                        else item.name,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = Color.White,
                    )
                    if (item.date > 0)
                        Text(
                            item.name,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = SoftWhite,
                        )
                }
                Spacer(Modifier.width(6.dp))
                Row(Modifier.background(Chrome, CircleShape)) {
                    if (!item.video)
                        ViewerButton(Symbol.HISTOGRAM, "Histogram", histogram) {
                            histogram = !histogram
                        }
                    ViewerButton(Symbol.INFO, "File information") { sheet = "Info" }
                }
            }
        }
        AnimatedVisibility(
            chrome,
            Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Column(
                Modifier.navigationBarsPadding().padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (group.size > 1) {
                    Row(
                        Modifier.clip(CircleShape)
                            .background(Chrome)
                            .clickable { sheet = "Variants" }
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (item.uri == original.uri) "Original"
                            else "Version ${group.indexOfFirst { it.uri == item.uri }}",
                            color = Color.White,
                            fontSize = 13.sp,
                        )
                        Text("  ·  ${group.size} versions", color = SoftWhite, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Row(
                    Modifier.background(Chrome, RoundedCornerShape(24.dp))
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 5.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    ViewerButton(Symbol.SHARE, "Share", labeled = true, click = onShare)
                    ViewerButton(
                        Symbol.HEART,
                        "Favorite",
                        active = favorite,
                        labeled = true,
                        click = onFavorite,
                    )
                    if (!item.video) {
                        ViewerButton(Symbol.EDIT, "Edit", labeled = true, click = onEdit)
                        ViewerButton(Symbol.AI, "Enhance", labeled = true, click = onEnhance)
                        if (group.size > 1)
                            ViewerButton(Symbol.COMPARE, "Compare", mode != Compare.PHOTO, true) {
                                sheet = "Variants"
                            }
                        ViewerButton(Symbol.ROTATE, "Rotate", labeled = true) {
                            rotation = (rotation + 90) % 360
                        }
                    }
                }
            }
        }
    }
    if (sheet != null)
        ModalBottomSheet(onDismissRequest = { sheet = null }) {
            Column(
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 24.dp)
            ) {
                if (sheet == "Info") {
                    Text("File information", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(16.dp))
                    val details by
                        produceState<List<Detail>>(emptyList(), item.uri) {
                            value =
                                withContext(Dispatchers.IO) {
                                    fileDetails(context.applicationContext, item)
                                }
                        }
                    TextButton(
                        onClick = {
                            sheet = null
                            scope.launch {
                                runCatching {
                                        withContext(Dispatchers.IO) {
                                            importMedia(
                                                context,
                                                original.uri,
                                                "Luma/Original exports",
                                            )
                                        }
                                    }
                                    .onSuccess {
                                        android.widget.Toast.makeText(
                                                context,
                                                "Original file copied to Original exports",
                                                0,
                                            )
                                            .show()
                                    }
                                    .onFailure { error = it.localizedMessage ?: "Export failed" }
                            }
                        }
                    ) {
                        Text("Export original file")
                    }
                    details.forEach {
                        Row(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                            Text(
                                it.name,
                                Modifier.weight(.42f),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                it.value,
                                Modifier.weight(.58f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                } else {
                    Text("Versions", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(10.dp))
                    group.forEachIndexed { index, v ->
                        Text(
                            (if (index == 0) "Original" else "Version $index") + "   " + v.name,
                            Modifier.fillMaxWidth()
                                .clickable {
                                    mode = Compare.PHOTO
                                    sheet = null
                                    onOpen(v)
                                }
                                .padding(vertical = 12.dp),
                            color =
                                if (item.uri == v.uri) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    if (onDiscardVersion != null) {
                        TextButton(onClick = {
                            sheet = null
                            onDiscardVersion()
                        }) { Text("Discard this version") }
                    }
                    HorizontalDivider()
                    Text(
                        "Compare with original",
                        Modifier.padding(top = 16.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "Hold the photograph to reveal the original.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        Compare.entries.forEach { option ->
                            TextButton(
                                onClick = {
                                    if (option != Compare.PHOTO && item.uri == original.uri)
                                        onOpen(group[1])
                                    mode = option
                                    sheet = null
                                }
                            ) {
                                Text(option.title)
                            }
                        }
                    }
                }
            }
        }
}

@Composable
internal fun StreamInspection(uri: Uri, title: String, back: () -> Unit, failed: (String) -> Unit) {
    AndroidView(
        factory = { InspectionView(it) },
        modifier = Modifier.fillMaxSize(),
        onRelease = { it.close() },
        update = { view ->
            view.contentDescription = title
            view.onExit = back
            view.error = failed
            view.configure(null, uri, Compare.PHOTO, 0, false)
        },
    )
}
