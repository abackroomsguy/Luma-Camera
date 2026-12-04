package studio.luma.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.*
import coil.compose.AsyncImage
import kotlin.math.*
import org.json.*

private data class Mark(val tool: String, val points: List<Offset>, val width: Float)

private data class Region(
    val context: String = "",
    val hint: String = "",
    val feather: Float = .01f,
    val marks: List<Mark> = emptyList(),
)

private fun unpack(raw: String): List<Region> {
    val arr = JSONArray(raw)
    return (0 until arr.length())
        .map { i ->
            val r = arr.getJSONObject(i)
            val s = r.getJSONArray("shapes")
            Region(
                r.optString("context"),
                r.optString("text_hint"),
                r.optDouble("feather", .01).toFloat(),
                (0 until s.length()).map { j ->
                    val m = s.getJSONObject(j)
                    val p = m.getJSONArray("points")
                    Mark(
                        m.getString("tool"),
                        (0 until p.length()).map { k ->
                            val a = p.getJSONArray(k)
                            Offset(a.getDouble(0).toFloat(), a.getDouble(1).toFloat())
                        },
                        m.optDouble("width", .03).toFloat(),
                    )
                },
            )
        }
        .ifEmpty { listOf(Region()) }
}

private fun pack(regions: List<Region>) =
    JSONArray(
            regions
                .filter { r -> r.marks.any { it.tool != "eraser" } }
                .map { r ->
                    JSONObject()
                        .put("context", r.context)
                        .put("text_hint", r.hint)
                        .put("feather", r.feather.toDouble())
                        .put(
                            "shapes",
                            JSONArray(
                                r.marks.map { m ->
                                    JSONObject()
                                        .put("tool", m.tool)
                                        .put("width", m.width.toDouble())
                                        .put(
                                            "points",
                                            JSONArray(
                                                m.points.map { p ->
                                                    JSONArray(
                                                        listOf(p.x.toDouble(), p.y.toDouble())
                                                    )
                                                }
                                            ),
                                        )
                                }
                            ),
                        )
                }
        )
        .toString()

private fun DrawScope.drawMask(mark: Mark, color: Color) {
    val p = mark.points.map { Offset(it.x * size.width, it.y * size.height) }
    if (p.isEmpty()) return
    val a = p.first()
    val b = p.last()
    val width = mark.width * size.minDimension
    val blend = if (mark.tool == "eraser") BlendMode.Clear else BlendMode.SrcOver
    when (mark.tool) {
        "rectangle" ->
            drawRect(
                color,
                Offset(min(a.x, b.x), min(a.y, b.y)),
                Size(abs(a.x - b.x), abs(a.y - b.y)),
            )
        "polygon" -> {
            val path =
                Path().apply {
                    moveTo(a.x, a.y)
                    p.drop(1).forEach { lineTo(it.x, it.y) }
                    close()
                }
            drawPath(path, color)
        }
        else -> {
            drawCircle(color, width / 2, a, blendMode = blend)
            p.zipWithNext { u, v ->
                drawLine(color, u, v, width, StrokeCap.Round, blendMode = blend)
            }
        }
    }
}

@Composable
internal fun MaskEditor(item: MediaItem, raw: String, back: () -> Unit, save: (String) -> Unit) {
    var regions by remember { mutableStateOf(unpack(raw).ifEmpty { listOf(Region()) }) }
    var index by remember { mutableIntStateOf(0) }
    var tool by remember { mutableStateOf("rectangle") }
    var brush by remember { mutableFloatStateOf(.035f) }
    var active by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var aspect by remember {
        mutableFloatStateOf(
            if (item.width > 0 && item.height > 0) item.width.toFloat() / item.height else 1f
        )
    }
    val region = regions[index]
    fun update(r: Region) {
        regions = regions.toMutableList().apply { set(index, r) }
    }
    var hints by remember { mutableStateOf(false) }
    BackHandler { if (hints) hints = false else back() }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(back) { Text("Cancel") }
            TextButton({ save(pack(regions)) }) { Text("Apply regions") }
        }
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f).background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            val w = minOf(maxWidth, maxHeight * aspect)
            Box(Modifier.size(w, w / aspect)) {
                AsyncImage(
                    item.uri,
                    item.name,
                    Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                    onSuccess = {
                        val d = it.result.drawable
                        if (d.intrinsicHeight > 0)
                            aspect = d.intrinsicWidth.toFloat() / d.intrinsicHeight
                    },
                )
                regions.forEachIndexed { i, r ->
                    Canvas(
                        Modifier.fillMaxSize().graphicsLayer {
                            compositingStrategy = CompositingStrategy.Offscreen
                            alpha = if (i == index) .55f else .24f
                        }
                    ) {
                        val color = if (i == index) Color(0xffc7eaab) else Color.White
                        r.marks.forEach { drawMask(it, color) }
                        if (i == index) drawMask(Mark(tool, active, brush), color)
                    }
                }
                Box(
                    Modifier.fillMaxSize().pointerInput(index, tool, brush, region) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            fun norm(p: Offset) =
                                Offset(
                                    (p.x / size.width).coerceIn(0f, 1f),
                                    (p.y / size.height).coerceIn(0f, 1f),
                                )
                            active = listOf(norm(down.position))
                            down.consume()
                            do {
                                val p = awaitPointerEvent().changes.first()
                                val pos = norm(p.position)
                                if (tool == "rectangle") active = listOf(active.first(), pos)
                                else if (
                                    (pos - active.last()).getDistance() > .003f &&
                                        active.size < 1024
                                )
                                    active = active + pos
                                p.consume()
                            } while (p.pressed)
                            if (
                                (tool != "polygon" || active.size >= 3) &&
                                    (tool != "rectangle" || active.size == 2)
                            )
                                update(
                                    region.copy(marks = region.marks + Mark(tool, active, brush))
                                )
                            active = emptyList()
                        }
                    }
                )
            }
        }
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                regions.indices.forEach { i ->
                    TextButton({ index = i }) {
                        Text(if (i == index) "● Region ${i+1}" else "Region ${i+1}")
                    }
                }
                TextButton({
                    regions = regions + Region()
                    index = regions.lastIndex
                }) {
                    Text("+ Region")
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                mapOf(
                        "rectangle" to "Rectangle",
                        "polygon" to "Freehand",
                        "brush" to "Brush",
                        "eraser" to "Eraser",
                    )
                    .forEach { (key, title) ->
                        FilterChip(
                            key == tool,
                            { tool = key },
                            { Text(title) },
                            modifier = Modifier.padding(end = 4.dp),
                        )
                    }
            }
            if (tool in listOf("brush", "eraser")) {
                Text("Brush width")
                Slider(brush, { brush = it }, valueRange = 0.005f..0.18f)
            }
            Text("Feather · ${(region.feather*100).roundToInt()}%")
            Slider(region.feather, { update(region.copy(feather = it)) }, valueRange = 0f..0.08f)
            Row {
                TextButton({ hints = true }) { Text("Region hints") }
                TextButton(
                    { update(region.copy(marks = region.marks.dropLast(1))) },
                    enabled = region.marks.isNotEmpty(),
                ) {
                    Text("Undo stroke")
                }
            }
        }
    }
    if (hints)
        AlertDialog(
            onDismissRequest = { hints = false },
            title = { Text("Region ${index+1}") },
            text = {
                Column {
                    OutlinedTextField(
                        region.context,
                        { update(region.copy(context = it)) },
                        label = { Text("Scene context") },
                    )
                    OutlinedTextField(
                        region.hint,
                        { update(region.copy(hint = it)) },
                        label = { Text("Observed text") },
                    )
                }
            },
            confirmButton = { TextButton({ hints = false }) { Text("Done") } },
        )
}
