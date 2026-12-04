package studio.luma.gallery

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import coil.compose.AsyncImage
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.*

@Composable
internal fun DesktopPanel(back: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { LibraryDb.get(c).catalog() }
    val history by db.history().collectAsState(emptyList())
    val prefs = c.getSharedPreferences("studio", 0)
    var address by remember { mutableStateOf(prefs.getString("address", "")!!) }
    var pin by remember { mutableStateOf(prefs.getString("pin", "")!!) }
    var code by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var form by remember { mutableStateOf(!prefs.contains("token")) }
    var showResults by rememberSaveable { mutableStateOf(false) }
    var showAway by rememberSaveable { mutableStateOf(false) }
    var away by rememberSaveable { mutableStateOf(prefs.getString("away", "").orEmpty()) }
    if (showResults) {
        RemoteLibrary { showResults = false }
        return
    }
    DisposableEffect(form) {
        val stop = if (form) discovery(c) { if (address.isBlank()) address = it } else ({})
        onDispose { stop() }
    }
    Column(
        Modifier.fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TextButton(back) { Text("‹   Library") }
        Text("Desktop studio", style = MaterialTheme.typography.headlineLarge)
        if (form) {
            Text("Enter the one-use code and certificate fingerprint from your desktop.")
            StudioField("Local address", address) { address = it }
            StudioField("Certificate fingerprint", pin) { pin = it }
            StudioField("Pairing code", code) { code = it }
            Button(
                {
                    scope.launch {
                        busy = true
                        runCatching {
                                withContext(Dispatchers.IO) { pairDesktop(c, address, pin, code) }
                            }
                            .onSuccess {
                                form = false
                                code = ""
                                msg = "Paired with desktop"
                            }
                            .onFailure { msg = it.message ?: "Pairing failed" }
                        busy = false
                    }
                },
                enabled = !busy,
            ) {
                Text("Pair desktop")
            }
        } else {
            Text(address)
            Button({ showResults = true }) { Text("Browse desktop results") }
            TextButton({ away=prefs.getString("away","").orEmpty();showAway = !showAway }) { Text("Remote access") }
            if (showAway) {
                StudioField("Public hostname and port", away) { away = it }
                TextButton({
                    scope.launch {
                        runCatching {
                                withContext(Dispatchers.IO) {
                                    val host = away.trim()
                                    if (host.isNotEmpty())
                                        peer(host, prefs.getString("pin", "")!!, "")
                                    prefs.edit().putString("away", host).commit()
                                }
                            }
                            .onSuccess {
                                msg = "Remote address saved"
                                showAway = false
                            }
                            .onFailure { msg = it.message.orEmpty() }
                    }
                }) {
                    Text("Save remote address")
                }
                if(away.isNotBlank())TextButton({
                    scope.launch{
                        busy=true
                        msg=runCatching { withContext(Dispatchers.IO){
                            val p=peer(away.trim(),prefs.getString("pin","")!!,DeviceSecret().decrypt(prefs.getString("token","")!!))
                            p.http.newCall(p.request("/session").head().build()).execute().use{it.checked()}
                            "Public address reached your paired gallery"
                        } }.getOrElse{"Remote connection failed · "+it.localizedMessage}
                        busy=false
                    }
                },enabled=!busy){Text("Test public address")}

            }
            TextButton({ form = true }) { Text("Change pairing") }
        }
        if (msg.isNotBlank()) Text(msg)
        HorizontalDivider()
        Text("Activity", style = MaterialTheme.typography.titleLarge)
        if (history.isEmpty()) Text("Enhancement jobs will appear here.")
        history.forEach { job ->
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Text(
                    runCatching { JSONObject(job.options).getString("model") }
                        .getOrDefault("Enhancement"),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(job.status, style = MaterialTheme.typography.bodyMedium)
                if (
                    !job.status.startsWith("Failed") && job.status !in listOf("Saved", "Cancelled")
                ) {
                    LinearProgressIndicator(
                        progress = { job.progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton({ scope.launch { cancelTransfer(c, job) } }) { Text("Cancel") }
                }
                if (job.result.isNotBlank())
                    TextButton({
                        share(
                            c,
                            listOf(
                                MediaItem(
                                    Uri.parse(job.result),
                                    "Enhanced",
                                    "",
                                    0L,
                                    false,
                                    0,
                                    0,
                                    "image/png",
                                )
                            ),
                        )
                    }) {
                        Text("Share result")
                    }
            }
        }
    }
}

@Composable
private fun StudioField(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(
        value,
        change,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
    )
}

@Composable
private fun Choice(label: String, values: List<String>, value: String, change: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton({ open = true }) { Text("$label   $value  ⌄") }
        DropdownMenu(open, { open = false }) {
            values.forEach { v ->
                DropdownMenuItem(
                    { Text(v) },
                    {
                        open = false
                        change(v)
                    },
                )
            }
        }
    }
}

@Composable
private fun Range(
    label: String,
    v: Float,
    range: ClosedFloatingPointRange<Float>,
    change: (Float) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text("%.2f".format(v))
    }
    Slider(v, change, valueRange = range)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Enhance(items: List<MediaItem>, back: () -> Unit, desktop: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var models by remember { mutableStateOf(JSONObject()) }
    var defaults by remember { mutableStateOf(JSONObject()) }
    var model by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val prefs = c.getSharedPreferences("studio", 0)
    val promptPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(retry) {
        if (!prefs.contains("token")) {
            message = "Pair your desktop to restore this photograph."
            return@LaunchedEffect
        }
        fun applyCapabilities(data: JSONObject) {
            defaults = data.getJSONObject("defaults")
            models = data.getJSONObject("models")
            model =
                defaults.optString("default_model", "opencv").takeIf { v ->
                    models.has(v) && (v != "fusion" || items.size in 2..12)
                } ?: "opencv"
            val suggested = defaults.optString("public_endpoint")
            if (!prefs.contains("away") && suggested.isNotBlank())
                prefs.edit().putString("away", suggested).apply()
        }
        prefs.getString("capabilities", null)?.let {
            runCatching { applyCapabilities(JSONObject(it)) }
        }
        message = "Connecting to desktop…"
        runCatching {
                withContext(Dispatchers.IO) {
                    val p = paired(c)
                    p.http.newCall(p.request("/models").build()).execute().use {
                        JSONObject(it.checked().body!!.string())
                    }
                }
            }
            .onSuccess {
                prefs.edit().putString("capabilities", it.toString()).apply()
                applyCapabilities(it)
                message = ""
            }
            .onFailure {
                message =
                    if (models.length() > 0)
                        "Desktop offline. Queued photographs will upload when it reconnects."
                    else it.message ?: "Desktop unavailable"
            }
    }
    var selectedModel by remember { mutableStateOf("") }
    val id = selectedModel.ifEmpty { model }
    val desc = models.optJSONObject(id) ?: JSONObject()
    val scales =
        desc
            .optJSONArray("scales")
            ?.let { arr -> (0 until arr.length()).map { arr.getInt(it).toString() } }
            .orEmpty()
    val development = id == "signature"
    val neural = id !in listOf("", "fusion", "opencv", "signature")
    var photoStyle by rememberSaveable { mutableStateOf(PhotoStyle.SIGNATURE.key) }
    var photoStrength by rememberSaveable { mutableFloatStateOf(.65f) }
    val guided = id == "supir"
    var scale by remember(id) { mutableStateOf(scales.firstOrNull() ?: "1") }
    var context by rememberSaveable { mutableStateOf("") }
    var hint by rememberSaveable { mutableStateOf("") }
    var positive by rememberSaveable { mutableStateOf("") }
    var negative by rememberSaveable { mutableStateOf("") }
    var fidelityBlend by rememberSaveable { mutableFloatStateOf(.8f) }
    var offload by rememberSaveable { mutableStateOf(true) }
    var quality by rememberSaveable { mutableStateOf("Balanced") }
    var strength by rememberSaveable { mutableFloatStateOf(.65f) }
    var guidance by rememberSaveable { mutableFloatStateOf(5f) }
    var fidelity by rememberSaveable { mutableFloatStateOf(4f) }
    var seed by rememberSaveable { mutableStateOf("") }
    var steps by rememberSaveable { mutableFloatStateOf(24f) }
    var sampler by rememberSaveable { mutableStateOf("dpmpp_2m") }
    val precisions =
        desc
            .optJSONArray("precisions")
            ?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }
            .orEmpty()
    var precision by
        remember(id) {
            mutableStateOf(
                defaults.optString("precision", "auto").takeIf { it in precisions }
                    ?: precisions.firstOrNull()
                    ?: "auto"
            )
        }
    var tile by
        remember(id) {
            mutableStateOf(if (guided) "768" else defaults.optString("tile_size", "192"))
        }
    var overlap by
        remember(id) {
            mutableStateOf(if (guided) "64" else defaults.optString("tile_overlap", "24"))
        }
    var advanced by remember { mutableStateOf(false) }
    var regions by rememberSaveable { mutableStateOf("[]") }
    var mask by remember { mutableStateOf(false) }
    var collapsed by rememberSaveable { mutableStateOf(false) }
    val sheetMax = LocalConfiguration.current.screenHeightDp.dp * .54f
    val peek = 84.dp
    val travel = with(LocalDensity.current) { (sheetMax - peek).toPx() }.coerceAtLeast(1f)
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val target = dragFraction ?: if (collapsed) 0f else 1f
    val animatedFraction by
        animateFloatAsState(
            target,
            if (dragFraction != null) snap() else spring(stiffness = 480f),
            label = "Enhancement controls",
        )
    val sheetHeight = peek + (sheetMax - peek) * animatedFraction

    var presetName by remember { mutableStateOf("") }
    var presetKeys by remember {
        mutableStateOf(prefs.all.keys.filter { it.startsWith("preset/") }.sorted())
    }
    if (mask) {
        MaskEditor(items.first(), regions, { mask = false }) {
            regions = it
            mask = false
        }
        return
    }
    val labels =
        models
            .keys()
            .asSequence()
            .filter { it != "fusion" || items.size in 2..12 }
            .associate {
                it to
                    when (it) {
                        "signature" -> "Luma Signature"
                        "opencv" -> "Natural"
                        "realesrgan" -> "Extreme · Real-ESRGAN"
                        "swinir" -> "Super resolution · SwinIR"
                        "swinir-denoise" -> "Denoise · SwinIR"
                        "supir" -> "Prompt-guided · SUPIR"
                        else -> "Multi-frame fusion"
                    }
            }
    fun options() =
        JSONObject().apply {
            put("model", id)
            put("scale", scale.toInt())
            put("enhancement_mode", labels[id])
            if (development) {
                put("style", photoStyle)
                put("strength", (photoStrength * 100).roundToInt())
            }
            if (id == "realesrgan") put("restoration_strength", fidelityBlend.toDouble())
            if (neural) {
                put("precision", precision)
                put("tile_size", tile.toInt())
                put("tile_overlap", overlap.toInt())
            }
            if (guided) {
                put("context", context)
                put("text_hint", hint)
                put("strength", strength.toDouble())
                put("guidance_scale", guidance.toDouble())
                put("cpu_offload", offload)
                put("quality", quality)
                put("fidelity", fidelity.toDouble())
                put("steps", steps.roundToInt())
                put("sampler", sampler)
                if (seed.isNotBlank()) put("seed", seed.toLong())
                if (positive.isNotBlank()) put("positive_prompt", positive)
                if (negative.isNotBlank()) put("negative_prompt", negative)
                put("regions", JSONArray(regions))
            }
        }
    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(back) { Text("Cancel", color = Color.White) }
            Text("Enhance", color = Color.White, style = MaterialTheme.typography.titleLarge)
        }
        AsyncImage(
            items.first().uri,
            items.first().name,
            Modifier.fillMaxWidth().weight(1f),
            contentScale = ContentScale.Fit,
        )
        Surface(
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            tonalElevation = 3.dp,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(max = sheetHeight)
                    .padding(start = 18.dp, end = 18.dp, bottom = 12.dp)
            ) {
                Box(
                    Modifier.fillMaxWidth()
                        .draggable(
                            rememberDraggableState { dy ->
                                dragFraction =
                                    ((dragFraction ?: animatedFraction) - dy / travel).coerceIn(
                                        0f,
                                        1f,
                                    )
                            },
                            Orientation.Vertical,
                            onDragStopped = { velocity ->
                                collapsed =
                                    when {
                                        velocity > 450f -> true
                                        velocity < -450f -> false
                                        else -> (dragFraction ?: animatedFraction) < .5f
                                    }
                                dragFraction = null
                            },
                        )
                        .clickable { collapsed = !collapsed }
                        .height(26.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(38.dp, 4.dp).background(Color.Gray, RoundedCornerShape(6.dp)))
                }
                Column(
                    Modifier.fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (message.isNotEmpty()) {
                        Text(message)
                        Row {
                            TextButton(desktop) { Text("Desktop studio") }
                            if (prefs.contains("token"))
                                TextButton({ retry++ }) { Text("Reconnect") }
                        }
                    }
                    if (id.isNotBlank() && animatedFraction > .02f) {
                        Choice("Restoration", labels.values.toList(), labels[id] ?: id) { l ->
                            selectedModel = labels.entries.first { it.value == l }.key
                        }
                        if (scales.size > 1)
                            Choice("Output", scales.map { "${it}×" }, "${scale}×") {
                                scale = it.removeSuffix("×")
                            }
                        if (development) {
                            Choice(
                                "Style", PhotoStyle.entries.map { it.label }, PhotoStyle.lookup(photoStyle).label,
                            ) { label ->
                                photoStyle = PhotoStyle.entries.first { it.label == label }.key
                            }
                            Text("Style strength · ${(photoStrength * 100).roundToInt()}%")
                            Slider(photoStrength, { photoStrength = it })
                        }
                        if (id == "realesrgan")
                            Range("Restoration strength", fidelityBlend, 0f..1f) {
                                fidelityBlend = it
                            }
                        if (guided) {
                            StudioField("Scene context (optional)", context) { context = it }
                            StudioField("Observed text (optional)", hint) { hint = it }
                            Text(
                                "Hints guide reconstruction. Lettering may differ from the subject.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Range("Restoration strength", strength, 0f..1f) { strength = it }
                            Range("Guidance", guidance, 4f..6.5f) { guidance = it }
                            Choice(
                                "Quality",
                                listOf("Fast", "Balanced", "Maximum Quality", "Custom"),
                                quality,
                            ) {
                                quality = it
                                steps =
                                    when (it) {
                                        "Fast" -> 12f
                                        "Maximum Quality" -> 40f
                                        else -> 24f
                                    }
                            }
                            TextButton({ mask = true }) {
                                Text("Edit regions · " + JSONArray(regions).length())
                            }
                        }
                        if (neural)
                            TextButton({ advanced = !advanced }) {
                                Text(
                                    if (advanced) "Hide advanced settings" else "Advanced settings"
                                )
                            }
                        if (neural && advanced) {
                            Choice(
                                "Precision",
                                precisions.map {
                                    if (it == "fp8_e4m3fn") "FP8 weights" else it.uppercase()
                                },
                                if (precision == "fp8_e4m3fn") "FP8 weights"
                                else precision.uppercase(),
                            ) {
                                precision =
                                    if (it == "FP8 weights") "fp8_e4m3fn" else it.lowercase()
                            }
                            StudioField("Tile size", tile) { tile = it }
                            StudioField("Tile overlap", overlap) { overlap = it }
                            if (guided) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(offload, { offload = it })
                                    Text("  CPU offloading")
                                }
                                StudioField("Seed (optional)", seed) { seed = it }
                                Range("Sampling steps", steps, 1f..60f) {
                                    steps = it.roundToInt().toFloat()
                                    quality = "Custom"
                                }
                                Range("Fidelity", fidelity, 0f..10f) { fidelity = it }
                                Choice("Sampler", listOf("dpmpp_2m", "euler"), sampler) {
                                    sampler = it
                                }
                                StudioField("Positive prompt override", positive) { positive = it }
                                StudioField("Negative prompt override", negative) { negative = it }
                                StudioField("Preset name", presetName) { presetName = it }
                                TextButton(
                                    {
                                        runCatching {
                                                prefs
                                                    .edit()
                                                    .putString(
                                                        "preset/" + presetName,
                                                        options().toString(),
                                                    )
                                                    .apply()
                                                presetKeys =
                                                    prefs.all.keys
                                                        .filter { it.startsWith("preset/") }
                                                        .sorted()
                                            }
                                            .onFailure { message = "Check numeric settings" }
                                    },
                                    enabled = presetName.isNotBlank(),
                                ) {
                                    Text("Save preset")
                                }
                                if (presetKeys.isNotEmpty())
                                    Choice(
                                        "Load preset",
                                        presetKeys.map { it.removePrefix("preset/") },
                                        "Choose",
                                    ) { key ->
                                        val v = JSONObject(prefs.getString("preset/$key", "{}")!!)
                                        context = v.optString("context")
                                        hint = v.optString("text_hint")
                                        quality = v.optString("quality", "Balanced")
                                        strength = v.optDouble("strength", .65).toFloat()
                                        guidance = v.optDouble("guidance_scale", 5.0).toFloat()
                                        fidelity = v.optDouble("fidelity", 4.0).toFloat()
                                        offload = v.optBoolean("cpu_offload", true)
                                        seed = v.optString("seed")
                                        precision = v.optString("precision", "fp16")
                                        scale = v.optString("scale", "1")
                                        steps = v.optInt("steps", 24).toFloat()
                                        sampler = v.optString("sampler", "dpmpp_2m")
                                        tile = v.optString("tile_size", "768")
                                        overlap = v.optString("tile_overlap", "64")
                                        positive = v.optString("positive_prompt")
                                        negative = v.optString("negative_prompt")
                                    }
                            }
                        }
                    }
                }
                if (id.isNotEmpty())
                    Button(
                        {
                            scope.launch {
                                busy = true
                                runCatching {
                                        val opts = options()
                                        enqueue(c, items, opts)
                                    }
                                    .onSuccess {
                                        if (Build.VERSION.SDK_INT >= 33)
                                            promptPermission.launch(
                                                android.Manifest.permission.POST_NOTIFICATIONS
                                            )
                                        android.widget.Toast.makeText(
                                                c,
                                                "Queued in Desktop studio",
                                                0,
                                            )
                                            .show()
                                        back()
                                    }
                                    .onFailure {
                                        message = it.message ?: "Check enhancement settings"
                                    }
                                busy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                    ) {
                        Text(if (items.size > 1) "Enhance ${items.size} photographs" else "Enhance")
                    }
            }
        }
    }
}
