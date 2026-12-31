package studio.luma.gallery

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.exifinterface.media.ExifInterface
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import org.json.JSONObject
import luma.m43.M43Adjustments
import luma.m43.M43Metadata
import luma.m43.M43ProfileRegistry
import luma.m43.M43Recipe
import luma.m43.M43Style

private data class PreviewRequest(
    val levels: Map<String, Float>,
    val cube: ColorCube?,
    val isReady: Boolean,
    val dragging: Boolean,
    val m43: M43Recipe?,
)

private data class EditRecipe(
    val levels: Map<String, Float> = emptyMap(),
    val lut: String = "",
    val style: PhotoStyle = PhotoStyle.AUTHENTIC,
    val strength: Float = .65f,
    val m43: M43Recipe? = null,
) {
    fun json() = JSONObject()
        .put("levels", JSONObject(levels))
        .put("lut", lut)
        .put("style", style.key)
        .put("strength", strength.toDouble())
        .put("m43", m43?.encode() ?: JSONObject.NULL)
        .toString()

    fun developedLevels() = style.blend(levels, strength)

    companion object {
        fun parse(text: String): EditRecipe {
            val obj = JSONObject(text)
            val levels = obj.getJSONObject("levels")
            return EditRecipe(
                levels.keys().asSequence().associateWith { levels.getDouble(it).toFloat() },
                obj.optString("lut"),
                PhotoStyle.lookup(obj.optString("style")),
                obj.optDouble("strength", .65).toFloat().coerceIn(0f, 1f),
                obj.optString("m43").takeIf { it.isNotEmpty() && it != "null" }?.let(M43Recipe::decode),
            )
        }
    }
}

private val sections =
    mapOf(
        "Style" to PhotoStyle.entries.map { it.label },
        "Light" to listOf("Exposure", "Contrast", "Highlights", "Shadows", "Whites", "Blacks"),
        "Color" to listOf("Saturation", "Vibrance", "Temperature", "Tint"),
        "Detail" to listOf("Sharpness", "Clarity", "Dehaze", "Noise reduction", "Vignette"),
        "Geometry" to
            listOf(
                "Straighten",
                "Crop left",
                "Crop right",
                "Crop top",
                "Crop bottom",
                "Perspective H",
                "Perspective V",
            ),
        "Curves" to listOf("Master", "Red", "Green", "Blue"),
        "HSL" to listOf("Red", "Orange", "Yellow", "Green", "Cyan", "Blue", "Purple", "Magenta"),
        "Looks" to listOf("Original", "Soft film", "Daylight", "Monochrome"),
        "M43" to (listOf("Off") + M43Style.entries.map { it.label }),
    )

@Composable
private fun ToolChoice(label: String, chosen: Boolean, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    Text(
        label,
        Modifier.clip(shape)
            .background(if (chosen) colors.onSurface else Color.Transparent)
            .clickable(onClick = click)
            .padding(horizontal = 13.dp, vertical = 10.dp),
        color = if (chosen) colors.surface else colors.onSurfaceVariant,
        fontSize = 13.sp,
        fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
    )
}

@Composable
private fun ToolRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Editor(item: MediaItem, onBack: () -> Unit, onSaved: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var record by rememberSaveable(item.uri.toString()) { mutableStateOf(EditRecipe().json()) }
    var draftReady by rememberSaveable(item.uri.toString()) { mutableStateOf(false) }
    val draftKey = item.uri.toString()
    LaunchedEffect(draftKey) {
        if (!draftReady) {
            val saved =
                withContext(Dispatchers.IO) {
                    context.getSharedPreferences("edits", 0).getString(draftKey, null)
                }
            if (saved != null && runCatching { EditRecipe.parse(saved) }.isSuccess) record = saved
            draftReady = true
        }
    }
    LaunchedEffect(draftReady, record) {
        if (draftReady) {
            val value = record
            withContext(Dispatchers.IO) {
                context.getSharedPreferences("edits", 0).edit().putString(draftKey, value).apply()
            }
        }
    }
    var recipe by remember(record) { mutableStateOf(EditRecipe.parse(record)) }
    val undo = remember(item.uri) { mutableStateListOf<String>() }
    val redo = remember(item.uri) { mutableStateListOf<String>() }
    fun commit(next: EditRecipe) {
        val serialized = next.json()
        if (EditRecipe.parse(record) != next) {
            if (undo.size >= 100) undo.removeAt(0)
            undo.add(record)
            redo.clear()
            record = serialized
        }
        recipe = next
    }
    var section by rememberSaveable { mutableStateOf("Light") }
    var tool by rememberSaveable { mutableStateOf("Exposure") }
    var part by rememberSaveable { mutableStateOf("mid") }
    var m43Adjustment by rememberSaveable { mutableStateOf("Contrast") }
    var sourceIsM43 by remember(item.uri) { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportOptions by remember { mutableStateOf(false) }
    var format by rememberSaveable { mutableStateOf(EditFormat.JPEG.name) }
    var quality by rememberSaveable { mutableFloatStateOf(94f) }
    var edge by rememberSaveable { mutableIntStateOf(0) }
    var original by remember(item.uri) { mutableStateOf<Bitmap?>(null) }
    var preview by remember(item.uri) { mutableStateOf<Bitmap?>(null) }
    var cube by remember(item.uri) { mutableStateOf<ColorCube?>(null) }
    var loadedLut by remember(item.uri) { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    val accent = MaterialTheme.colorScheme.primary

    LaunchedEffect(item.uri) {
        try {
            original = withContext(Dispatchers.IO) { decodeEdit(context, item.uri, 1120) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = e.localizedMessage ?: "Unable to decode photograph"
        }
    }
    LaunchedEffect(recipe.lut) {
        val path = recipe.lut
        try {
            cube =
                if (path.isEmpty()) null
                else
                    withContext(Dispatchers.IO) {
                        requireNotNull(context.contentResolver.openInputStream(Uri.parse(path)))
                            .bufferedReader()
                            .useLines(ColorCube::read)
                    }
            loadedLut = path
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = "Could not read the 3D LUT. " + e.localizedMessage.orEmpty()
            commit(recipe.copy(lut = ""))
        }
    }
    val developed = remember(recipe) { recipe.developedLevels() }
    val effectiveM43 = if (sourceIsM43) null else recipe.m43
    val currentPreview by
        rememberUpdatedState(PreviewRequest(developed, cube, loadedLut == recipe.lut, dragging, effectiveM43))
    LaunchedEffect(original) {
        val input = original ?: return@LaunchedEffect
        val small =
            withContext(Dispatchers.Default) {
                val ratio = (560f / maxOf(input.width, input.height)).coerceAtMost(1f)
                if (ratio == 1f) input
                else
                    Bitmap.createScaledBitmap(
                        input,
                        maxOf(1, (input.width * ratio).roundToInt()),
                        maxOf(1, (input.height * ratio).roundToInt()),
                        true,
                    )
            }
        snapshotFlow { currentPreview }
            .conflate()
            .collect { request ->
                if (request.isReady) {
                    try {
                        preview =
                            withContext(Dispatchers.Default) {
                                renderEdit(
                                    if (request.dragging) small else input,
                                    request.levels,
                                    request.cube,
                                    false,
                                    request.m43,
                                )
                            }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        error = e.localizedMessage ?: "Preview failed"
                    }
                }
            }
    }
    val lutPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                commit(recipe.copy(lut = uri.toString()))
            }
        }
    fun changeSection(next: String) {
        section = next
        tool = sections.getValue(next).first()
        part = if (next == "HSL") "hue" else "mid"
    }
    val parameter = if (section in listOf("HSL", "Curves")) "$tool $part" else tool
    val amount = recipe.levels[parameter] ?: 0f
    fun stepped(name: String, value: Float) =
        recipe.copy(
            levels = if (value == 0f) recipe.levels - name else recipe.levels + (name to value)
        )
    BackHandler(enabled = exporting) {}
    val photoPanel: @Composable (Modifier) -> Unit = { frame ->
        Box(
            frame.background(Color.Black).pointerInput(original) {
                detectTapGestures(
                    onPress = {
                        reveal = true
                        try {
                            tryAwaitRelease()
                        } finally {
                            reveal = false
                        }
                    }
                )
            },
            contentAlignment = Alignment.Center,
        ) {
            val shown = if (reveal) original else preview ?: original
            if (shown != null)
                Image(
                    shown.asImageBitmap(),
                    item.name,
                    Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
            else if (error == null)
                CircularProgressIndicator(Modifier.size(24.dp), color = Color.White)
            if (reveal)
                Text(
                    "Original",
                    Modifier.align(Alignment.TopCenter)
                        .padding(10.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = .65f))
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    color = Color.White,
                )
        }
    }
    val controls: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            ToolRow {
                sections.keys.forEach { ToolChoice(it, it == section) { changeSection(it) } }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .4f))
            ToolRow {
                sections.getValue(section).forEach { label ->
                    val chosen = when (section) {
                        "Style" -> label == recipe.style.label
                        "M43" -> if (label == "Off") recipe.m43 == null else recipe.m43?.style?.label == label
                        else -> label == tool
                    }
                    ToolChoice(label, chosen) {
                        if (section == "M43" && sourceIsM43) return@ToolChoice
                        tool = label
                        if (section == "Style") {
                            commit(recipe.copy(style = PhotoStyle.entries.first { it.label == label }))
                        }
                        if (section == "M43") {
                            if (label == "Off") commit(recipe.copy(m43 = null))
                            else {
                                val style = M43Style.entries.first { it.label == label }
                                commit(recipe.copy(m43 = (recipe.m43 ?: M43Recipe()).copy(style = style)))
                            }
                        }
                        if (section == "Looks") {
                            val levels =
                                when (label) {
                                    "Soft film" ->
                                        mapOf(
                                            "Blacks" to .27f,
                                            "Contrast" to -.12f,
                                            "Temperature" to .2f,
                                            "Vibrance" to -.16f,
                                        )
                                    "Daylight" ->
                                        mapOf(
                                            "Exposure" to .09f,
                                            "Highlights" to -.26f,
                                            "Shadows" to .18f,
                                            "Vibrance" to .17f,
                                        )
                                    "Monochrome" -> mapOf("Saturation" to -1f, "Contrast" to .18f)
                                    else -> emptyMap()
                                }
                            commit(
                                EditRecipe(
                                    recipe.levels.filterKeys {
                                        it.startsWith("Crop ") ||
                                            it in
                                                listOf(
                                                    "Straighten",
                                                    "Quarter turn",
                                                    "Perspective H",
                                                    "Perspective V",
                                                )
                                    } + levels
                                )
                            )
                        }
                    }
                }
            }
            if (section == "Curves" || section == "HSL")
                ToolRow {
                    (if (section == "Curves") listOf("low", "mid", "high")
                        else listOf("hue", "saturation", "lightness"))
                        .forEach {
                            ToolChoice(it.replaceFirstChar(Char::uppercase), it == part) {
                                part = it
                            }
                        }
                }
            if (section == "Curves") {
                val levels = recipe.levels
                Canvas(Modifier.fillMaxWidth().padding(horizontal = 26.dp).height(36.dp)) {
                    var previous = Offset(0f, size.height)
                    for (i in 1..4) {
                        val point = listOf("", "low", "mid", "high", "")[i]
                        val y = i * .25f + (levels["$tool $point"] ?: 0f) * .24f
                        val dest = Offset(i * size.width / 4f, (1 - y) * size.height)
                        drawLine(accent, previous, dest, 2.dp.toPx())
                        previous = dest
                    }
                }
            }
            if (section == "Style") {
                if (recipe.style == PhotoStyle.SIGNATURE) Text(
                    "Local grade. Scene-aware development is available in Enhance.",
                    Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Slider(
                        value = recipe.strength,
                        onValueChange = {
                            dragging = true
                            recipe = recipe.copy(strength = it)
                        },
                        onValueChangeFinished = {
                            dragging = false
                            commit(recipe)
                        },
                        modifier = Modifier.weight(1f).semantics { contentDescription = "Style strength" },
                    )
                    Text("${(recipe.strength * 100).roundToInt()}%")
                }
            } else if (section == "M43") {
                val current = recipe.m43
                if (sourceIsM43) {
                    Text(
                        "This photograph already carries Luma M43 metadata. M43 is disabled to prevent double development; ordinary edits remain available.",
                        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Text(
                        "G7-inspired display-referred profiles, not a measured Panasonic RAW transform. Profile ${M43ProfileRegistry.VERSION}.",
                        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!sourceIsM43 && current != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Slider(
                            value = current.strength,
                            onValueChange = {
                                dragging = true
                                recipe = recipe.copy(m43 = current.copy(strength = it))
                            },
                            onValueChangeFinished = {
                                dragging = false
                                commit(recipe)
                            },
                            valueRange = 0f..1f,
                            modifier = Modifier.weight(1f).semantics { contentDescription = "M43 strength" },
                        )
                        Text("${(current.strength * 100).roundToInt()}%")
                    }
                    val adjustmentNames = listOf(
                        "Contrast", "Saturation", "Sharpness", "Noise reduction",
                        "Highlights", "Shadows", "Temperature", "Tint",
                    )
                    ToolRow {
                        adjustmentNames.forEach { name ->
                            ToolChoice(name, m43Adjustment == name) { m43Adjustment = name }
                        }
                    }
                    fun adjustmentValue(a: M43Adjustments) = when (m43Adjustment) {
                        "Contrast" -> a.contrast
                        "Saturation" -> a.saturation
                        "Sharpness" -> a.sharpness
                        "Noise reduction" -> a.noiseReduction
                        "Highlights" -> a.highlights
                        "Shadows" -> a.shadows
                        "Temperature" -> a.temperature
                        else -> a.tint
                    }
                    fun withAdjustment(a: M43Adjustments, v: Float) = when (m43Adjustment) {
                        "Contrast" -> a.copy(contrast = v)
                        "Saturation" -> a.copy(saturation = v)
                        "Sharpness" -> a.copy(sharpness = v)
                        "Noise reduction" -> a.copy(noiseReduction = v)
                        "Highlights" -> a.copy(highlights = v)
                        "Shadows" -> a.copy(shadows = v)
                        "Temperature" -> a.copy(temperature = v)
                        else -> a.copy(tint = v)
                    }
                    val amount = adjustmentValue(current.adjustments)
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Slider(
                            value = amount,
                            onValueChange = {
                                dragging = true
                                recipe = recipe.copy(
                                    m43 = current.copy(
                                        adjustments = withAdjustment(current.adjustments, it.coerceIn(-1f, 1f))
                                    )
                                )
                            },
                            onValueChangeFinished = {
                                dragging = false
                                commit(recipe)
                            },
                            valueRange = -1f..1f,
                            modifier = Modifier.weight(1f).semantics {
                                contentDescription = "M43 $m43Adjustment"
                            },
                        )
                        Text("${(amount * 100).roundToInt()}")
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                        TextButton(
                            onClick = {
                                commit(recipe.copy(m43 = current.copy(adjustments = M43Adjustments())))
                            }
                        ) { Text("Reset M43 adjustments") }
                    }
                }
            } else if (section == "Looks")
                ToolRow {
                    TextButton(onClick = { lutPicker.launch(arrayOf("*/*")) }) {
                        Text("Load .cube LUT")
                    }
                    if (recipe.lut.isNotEmpty())
                        TextButton(onClick = { commit(recipe.copy(lut = "")) }) {
                            Text("Remove LUT")
                        }
                }
            else {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val positive =
                        parameter.startsWith("Crop ") ||
                            parameter in listOf("Sharpness", "Noise reduction")
                    Slider(
                        value = amount,
                        onValueChange = {
                            dragging = true
                            recipe = stepped(parameter, it)
                        },
                        modifier = Modifier.weight(1f),
                        onValueChangeFinished = {
                            dragging = false
                            commit(recipe)
                        },
                        valueRange = if (positive) 0f..1f else -1f..1f,
                    )
                    TextButton(
                        onClick = { commit(stepped(parameter, 0f)) },
                        modifier = Modifier.semantics { contentDescription = "Reset $parameter" },
                    ) {
                        Text(
                            if (parameter == "Straighten") "${(amount*15).roundToInt()}°"
                            else "${(amount*100).roundToInt()}"
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { commit(EditRecipe()) }) { Text("Reset all") }
                if (section == "Geometry")
                    TextButton(
                        onClick = {
                            commit(
                                stepped(
                                    "Quarter turn",
                                    ((recipe.levels["Quarter turn"] ?: 0f) + 1f) % 4f,
                                )
                            )
                        }
                    ) {
                        Text("Rotate 90°")
                    }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = { exportOptions = true },
                    enabled = preview != null && !exporting && loadedLut == recipe.lut,
                ) {
                    Text("Save copy")
                }
            }
        }
    }
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).systemBarsPadding()
    ) {
        Row(
            Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack, enabled = !exporting) { Text("Close") }
            Text(
                "Edit",
                Modifier.weight(1f).padding(start = 8.dp),
                style = MaterialTheme.typography.titleLarge,
            )
            TextButton(
                onClick = {
                    redo.add(record)
                    record = undo.removeAt(undo.lastIndex)
                },
                enabled = undo.isNotEmpty() && !exporting,
            ) {
                Text("Undo")
            }
            TextButton(
                onClick = {
                    undo.add(record)
                    record = redo.removeAt(redo.lastIndex)
                },
                enabled = redo.isNotEmpty() && !exporting,
            ) {
                Text("Redo")
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxWidth > maxHeight && maxWidth > 560.dp) {
                Row(Modifier.fillMaxSize()) {
                    photoPanel(Modifier.weight(1f).fillMaxHeight())
                    Box(
                        Modifier.widthIn(max = 360.dp)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                    ) {
                        controls()
                    }
                }
            } else
                Column(Modifier.fillMaxSize()) {
                    photoPanel(Modifier.weight(1f).fillMaxWidth())
                    controls()
                }
        }
    }
    if (exportOptions)
        ModalBottomSheet(onDismissRequest = { if (!exporting) exportOptions = false }) {
            Column(
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Export photograph", style = MaterialTheme.typography.headlineSmall)
                ToolRow {
                    EditFormat.entries.forEach {
                        ToolChoice(it.name, format == it.name) { format = it.name }
                    }
                }
                ToolRow {
                    listOf(0, 4096, 2048, 1080).forEach {
                        ToolChoice(if (it == 0) "Full size" else "Max $it px", it == edge) {
                            edge = it
                        }
                    }
                }
                if (format != EditFormat.PNG.name) {
                    Text(
                        "Quality  ${quality.roundToInt()}%",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Slider(
                        value = quality,
                        onValueChange = { quality = it },
                        valueRange = 35f..100f,
                    )
                }
                Button(
                    enabled = !exporting,
                    onClick = {
                        val current = recipe
                        val filter = cube
                        exporting = true
                        scope.launch {
                            try {
                                val uri =
                                    withContext(Dispatchers.IO) {
                                        saveEdit(
                                            context,
                                            item.uri,
                                            item.name,
                                            current.developedLevels(),
                                            filter,
                                            if (sourceIsM43) null else current.m43,
                                            edge,
                                            EditFormat.valueOf(format),
                                            quality.roundToInt(),
                                        )
                                    }
                                exportOptions = false
                                onSaved(uri)
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                error = e.localizedMessage ?: "Export failed"
                            } catch (e: OutOfMemoryError) {
                                error = "Insufficient memory. Choose a smaller output size."
                            } finally {
                                exporting = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (exporting) "Saving copy…" else "Save to gallery")
                }
            }
        }
    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Photo editor") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("Close") } },
        )
    }
}
