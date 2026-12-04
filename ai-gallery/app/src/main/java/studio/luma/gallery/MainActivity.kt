package studio.luma.gallery

import android.Manifest
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class MainActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        display
            ?.supportedModes
            ?.filter {
                it.physicalWidth == display?.mode?.physicalWidth &&
                    it.physicalHeight == display?.mode?.physicalHeight
            }
            ?.maxByOrNull { it.refreshRate }
            ?.let { mode ->
                window.attributes = window.attributes.apply { preferredDisplayModeId = mode.modeId }
            }
        setContent {
            val dark = isSystemInDarkTheme()
            val colors =
                if (dark)
                    darkColorScheme(
                        primary = Color(0xffc7e8a9),
                        onPrimary = Color(0xff23341b),
                        background = Color(0xff090b0a),
                        surface = Color(0xff111412),
                    )
                else
                    lightColorScheme(
                        primary = Color(0xff456833),
                        background = Color(0xfffafaf7),
                        surface = Color(0xfff6f7f3),
                    )
            MaterialTheme(colorScheme = colors) {
                Surface(color = colors.background) { Gallery(this) }
            }
        }
    }
}

private fun permissions() =
    when {
        Build.VERSION.SDK_INT >= 34 ->
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            )
        Build.VERSION.SDK_INT >= 33 ->
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

private val cameraAlbums =
    mapOf(
        "com.sec.android.app.camera" to "Samsung Camera",
        "net.sourceforge.opencamera" to "Open Camera",
        "com.blackmagicdesign.android.blackmagiccam" to "Blackmagic Camera",
        "dev.a55.lens" to "A55 Lens",
    )
private val special =
    listOf("Favorites", "Recently added", "Camera", "AI enhanced", "RAW", "Screenshots", "Videos")

private fun matches(m: MediaItem, album: String?, favorites: Collection<String>) =
    when (album) {
        null -> true
        "Favorites" -> m.uri.toString() in favorites
        "Recently added" -> m.added > System.currentTimeMillis() - 30L * 86400000
        "Camera" -> m.folder.startsWith("DCIM/", true)
        "AI enhanced" ->
            m.folder.contains("Luma/Enhanced", true) || m.folder.contains("A55 Lens/Enhanced", true)
        "RAW" ->
            m.name.substringAfterLast('.').lowercase() in
                listOf("dng", "cr2", "cr3", "nef", "arw", "raf", "rw2", "orf")
        "Screenshots" -> m.folder.contains("screenshot", true)
        "Videos" -> m.video
        else -> m.folder == album || cameraAlbums[m.owner] == album
    }

@OptIn(
    ExperimentalFoundationApi::class,
    ExperimentalMaterial3Api::class,
    ExperimentalSharedTransitionApi::class,
)
@Composable
private fun Gallery(a: MainActivity) {
    val db = remember { LibraryDb.get(a).catalog() }
    val favorites by db.favorites().collectAsState(emptyList())
    val linkedGroups by db.groups().collectAsState(emptyList())
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var media by remember { mutableStateOf(emptyList<MediaItem>()) }
    var loaded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    LaunchedEffect(message) {
        if (message.isNotEmpty()) {
            Toast.makeText(a, message, Toast.LENGTH_LONG).show()
            message = ""
        }
    }
    var tab by rememberSaveable { mutableStateOf("Photos") }
    var album by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val preferences = remember { a.getSharedPreferences("library", 0) }
    var density by remember { mutableIntStateOf(preferences.getInt("columns", 4)) }
    var current by rememberSaveable { mutableStateOf<String?>(null) }
    var external by remember { mutableStateOf<MediaItem?>(null) }
    var receivedUri by rememberSaveable { mutableStateOf<String?>(null) }
    var screen by rememberSaveable { mutableStateOf("browse") }
    var selected by remember { mutableStateOf(emptySet<Uri>()) }
    var enhanceUris by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val library =
        remember(media, external) {
            if (external != null && media.none { it.uri == external?.uri }) media + external!!
            else media
        }
    val cameraGroups by produceState(emptyList<Variant>(), library) {
        value = withContext(Dispatchers.Default) { cameraDevelopmentVariants(library) }
    }
    val groups = remember(linkedGroups, cameraGroups) { (linkedGroups + cameraGroups).distinctBy { it.uri } }
    val sourceByVersion = remember(groups) { groups.associate { it.uri to it.source } }
    val versionsBySource = remember(groups) { groups.groupBy { it.source } }
    val item = library.firstOrNull { it.uri.toString() == current }
    val permission = rememberLauncherForActivityResult(RequestMultiplePermissions()) { reload++ }
    val importUris: (List<Uri>) -> Unit = { uris ->
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { uris.forEach { importMedia(a, it) } } }
                .onFailure { message = it.localizedMessage.orEmpty() }
            reload++
        }
    }
    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia(), importUris)
    val filePicker = rememberLauncherForActivityResult(OpenMultipleDocuments(), importUris)
    var discardSource by rememberSaveable { mutableStateOf<String?>(null) }
    val trash =
        rememberLauncherForActivityResult(StartIntentSenderForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && discardSource != null)
                current = discardSource
            discardSource = null
            selected = emptySet()
            reload++
        }
    LaunchedEffect(reload) {
        mediaChanges(a).collectLatest {
            runCatching { withContext(Dispatchers.IO) { readMedia(a) } }
                .onSuccess { media = it }
                .onFailure {
                    if (it !is SecurityException && it !is CancellationException)
                        message = it.message.orEmpty()
                }
            loaded = true
        }
    }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { recoverTransfers(a); primeCapabilities(a) } }
    LaunchedEffect(Unit) {
        if (receivedUri != null) {
            external =
                withContext(Dispatchers.IO) {
                    runCatching { externalItem(a, Uri.parse(receivedUri)) }.getOrNull()
                }
            return@LaunchedEffect
        }
        val i = a.intent
        val uris =
            when (i.action) {
                Intent.ACTION_VIEW -> listOfNotNull(i.data)
                Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
                Intent.ACTION_SEND_MULTIPLE ->
                    i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                else -> emptyList()
            }.filter { it.scheme == "content" }
        if (uris.isNotEmpty()) {
            runCatching {
                    withContext(Dispatchers.IO) {
                        if (i.action == Intent.ACTION_VIEW) externalItem(a, uris.first())
                        else {
                            val results = uris.map { importMedia(a, it) }
                            externalItem(a, results.first())
                        }
                    }
                }
                .onSuccess {
                    external = it
                    receivedUri = it.uri.toString()
                    current = it.uri.toString()
                    reload++
                }
                .onFailure { message = it.message.orEmpty() }
        } else if (
            permissions().none { a.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        )
            permission.launch(permissions())
    }
    val selectedAlbum = album
    val searchText = query.trim()
    val currentMedia = media
    val currentFavorites = favorites
    val filtered by produceState(emptyList<MediaItem>(), currentMedia, selectedAlbum, currentFavorites, searchText) {
        value = withContext(Dispatchers.Default) {
            val marked = currentFavorites.toHashSet()
            val subset = currentMedia.filter {
                matches(it, selectedAlbum, marked) &&
                    (searchText.isEmpty() || it.name.contains(searchText, true) || it.folder.contains(searchText, true))
            }
            if (selectedAlbum == "Recently added") subset.sortedByDescending { it.added } else subset
        }
    }
    val folders by produceState(emptyMap<String, List<MediaItem>>(), currentMedia) {
        value = withContext(Dispatchers.Default) { currentMedia.groupBy { it.folder }.toSortedMap() }
    }
    val gridPhotos = filtered
    val cells by produceState(emptyList<GridCell>(), gridPhotos) {
        value = withContext(Dispatchers.Default) {
            val zone = ZoneId.systemDefault()
            val dateFormat = DateTimeFormatter.ofPattern("EEE, d MMM yyyy")
            buildList {
                var previous: LocalDate? = null
                for (photo in gridPhotos) {
                    val day = Instant.ofEpochMilli(photo.date).atZone(zone).toLocalDate()
                    if (day != previous) {
                        add(GridCell(date = day.format(dateFormat), sectionStart = photo.uri.toString()))
                        previous = day
                    }
                    add(GridCell(media = photo))
                }
            }
        }
    }

    val grid = rememberLazyGridState()
    fun closeViewer() {
        current = null
        screen = "browse"
    }
    BackHandler(
        screen != "browse" ||
            current != null ||
            selected.isNotEmpty() ||
            searching ||
            album != null ||
            tab != "Photos"
    ) {
        when {
            screen != "browse" -> screen = "browse"
            current != null -> closeViewer()
            selected.isNotEmpty() -> selected = emptySet()
            searching -> {
                searching = false
                query = ""
            }
            album != null -> album = null
            else -> tab = "Photos"
        }
    }
    val source = sourceByVersion[current] ?: current
    val variants =
        remember(library, versionsBySource, source) {
            val versionUris = versionsBySource[source].orEmpty().mapTo(mutableSetOf()) { it.uri }
            listOfNotNull(library.find { it.uri.toString() == source }) +
                if (versionUris.isEmpty()) emptyList() else library.filter { it.uri.toString() in versionUris }
        }
    val haptic = LocalHapticFeedback.current
    SharedTransitionLayout {
        AnimatedContent(
            targetState = if (item != null && screen != "desktop") "photo" else "library",
            label = "Library",
            transitionSpec = { fadeIn() togetherWith fadeOut() },
        ) { route ->
            if (route == "photo" && item != null) {
                when (screen) {
                    "edit" ->
                        Editor(item, { screen = "browse" }) { uri ->
                            scope.launch {
                                db.link(Variant(uri.toString(), source ?: item.uri.toString()))
                                external = withContext(Dispatchers.IO) { externalItem(a, uri) }
                                current = uri.toString()
                                screen = "browse"
                                reload++
                            }
                        }
                    "enhance" ->
                        Enhance(
                            enhanceUris
                                .mapNotNull { u -> library.find { it.uri.toString() == u } }
                                .ifEmpty { listOf(item) },
                            { screen = "browse" },
                            { screen = "desktop" },
                        )
                    else ->
                        Box(
                            Modifier.sharedBounds(
                                    rememberSharedContentState("image-" + item.uri),
                                    this@AnimatedContent,
                                )
                                .fillMaxSize()
                        ) {
                            Viewer(
                                item,
                                filtered,
                                item.uri.toString() in favorites,
                                variants,
                                { current = it.uri.toString() },
                                { closeViewer() },
                                {
                                    scope.launch {
                                        if (item.uri.toString() in favorites)
                                            db.unfavorite(item.uri.toString())
                                        else db.save(Favorite(item.uri.toString()))
                                    }
                                },
                                { screen = "edit" },
                                {
                                    enhanceUris =
                                        arrayListOf((variants.firstOrNull() ?: item).uri.toString())
                                    screen = "enhance"
                                },
                                { share(a, listOf(item)) },
                                onDiscardVersion = if (source != null && item.uri.toString() != source) ({
                                    runCatching {
                                        val request = MediaStore.createTrashRequest(a.contentResolver,listOf(item.uri),true)
                                        discardSource = source
                                        trash.launch(IntentSenderRequest.Builder(request.intentSender).build())
                                    }.onFailure {
                                        discardSource = null
                                        message = it.localizedMessage ?: "Could not discard this version"
                                    }
                                }) else null,
                            )
                        }
                }
            } else if (screen == "desktop") DesktopPanel { screen = "browse" }
            else
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    var menu by remember { mutableStateOf(false) }
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(start = 18.dp, end = 6.dp, top = 10.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                when {
                                    selected.isNotEmpty() -> "${selected.size} selected"
                                    album != null -> album!!.trimEnd('/').substringAfterLast('/')
                                    else -> tab
                                },
                                fontSize = 30.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (tab == "Albums" && album == null) "${folders.size} folders"
                                else "${filtered.size} items",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = {
                                searching = !searching
                                if (searching) tab = "Photos" else query = ""
                            }
                        ) {
                            Glyph("Search")
                        }
                        Box {
                            IconButton(onClick = { menu = true }) { Glyph("More") }
                            DropdownMenu(menu, { menu = false }) {
                                fun act(block: () -> Unit) {
                                    menu = false
                                    block()
                                }
                                listOf(
                                        "Grid density",
                                        "Import",
                                        "Import from files",
                                        "Desktop studio",
                                        "Library access",
                                    )
                                    .forEach { label ->
                                        DropdownMenuItem(
                                            { Text(label) },
                                            onClick = {
                                                act {
                                                    when (label) {
                                                        "Grid density" -> {
                                                            density =
                                                                when (density) {
                                                                    3 -> 4
                                                                    4 -> 6
                                                                    else -> 3
                                                                }
                                                            preferences
                                                                .edit()
                                                                .putInt("columns", density)
                                                                .apply()
                                                        }
                                                        "Import from files" ->
                                                            filePicker.launch(
                                                                arrayOf(
                                                                    "image/*",
                                                                    "video/*",
                                                                    "application/octet-stream",
                                                                )
                                                            )
                                                        "Import" ->
                                                            picker.launch(
                                                                androidx.activity.result
                                                                    .PickVisualMediaRequest(
                                                                        PickVisualMedia
                                                                            .ImageAndVideo
                                                                    )
                                                            )
                                                        "Desktop studio" -> screen = "desktop"
                                                        else -> permission.launch(permissions())
                                                    }
                                                }
                                            },
                                        )
                                    }
                            }
                        }
                    }
                    if (searching)
                        OutlinedTextField(
                            query,
                            { query = it },
                            placeholder = { Text("Search photos and folders") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        )
                    if (tab == "Albums" && album == null) {
                        val cards =
                            remember(media, favorites) {
                                ((special + cameraAlbums.values).map {
                                        it to media.filter { m -> matches(m, it, favorites) }
                                    } + folders.toList())
                                    .filter { it.second.isNotEmpty() || it.first == "Favorites" }
                            }
                        LazyVerticalGrid(
                            GridCells.Fixed(2),
                            Modifier.weight(1f),
                            contentPadding = PaddingValues(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            items(cards.size) { index ->
                                val (name, photos) = cards[index]
                                Column(Modifier.clickable { album = name }) {
                                    Box(
                                        Modifier.fillMaxWidth()
                                            .aspectRatio(1.38f)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant)
                                    ) {
                                        photos.firstOrNull()?.let {
                                            Thumb(it, Modifier.fillMaxSize())
                                        }
                                    }
                                    Text(
                                        name.trimEnd('/').substringAfterLast('/'),
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                    Text(
                                        "${photos.size}",
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                    } else if (filtered.isEmpty()) {
                        Box(
                            Modifier.weight(1f).fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    if (!loaded) "Opening library…" else "No photographs here",
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                TextButton(
                                    onClick = {
                                        picker.launch(
                                            androidx.activity.result.PickVisualMediaRequest(
                                                PickVisualMedia.ImageAndVideo
                                            )
                                        )
                                    }
                                ) {
                                    Text("Import photos")
                                }
                            }
                        }
                    } else {
                        val edge =
                            with(LocalDensity.current) {
                                    (LocalConfiguration.current.screenWidthDp.dp / density)
                                        .roundToPx()
                                }
                                .coerceIn(128, 512)
                        PrefetchGrid(grid, cells, density, edge)
                        LazyVerticalGrid(
                            GridCells.Fixed(density),
                            Modifier.weight(1f),
                            state = grid,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(
                                cells.size,
                                key = { cells[it].key },
                                contentType = { if (cells[it].media == null) "date" else "image" },
                                span = {
                                    GridItemSpan(if (cells[it].media == null) maxLineSpan else 1)
                                },
                            ) { index ->
                                val cell = cells[index]
                                val m = cell.media
                                if (m == null)
                                    Text(
                                        cell.date.orEmpty(),
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp,
                                        modifier =
                                            Modifier.padding(
                                                start = 16.dp,
                                                top = 14.dp,
                                                bottom = 8.dp,
                                            ),
                                    )
                                else
                                    Box(
                                        Modifier.aspectRatio(1f)
                                            .sharedBounds(
                                                rememberSharedContentState("image-" + m.uri),
                                                this@AnimatedContent,
                                            )
                                            .combinedClickable(
                                                onClick = {
                                                    if (selected.isEmpty())
                                                        current = m.uri.toString()
                                                    else
                                                        selected =
                                                            if (m.uri in selected) selected - m.uri
                                                            else selected + m.uri
                                                },
                                                onLongClick = {
                                                    haptic.performHapticFeedback(
                                                        HapticFeedbackType.LongPress
                                                    )
                                                    selected = selected + m.uri
                                                },
                                            )
                                    ) {
                                        Thumb(m, Modifier.fillMaxSize(), edge)
                                        if (m.video || m.uri in selected)
                                            Text(
                                                if (m.uri in selected) "✓" else "▶",
                                                color = Color.White,
                                                modifier =
                                                    Modifier.align(Alignment.BottomEnd)
                                                        .background(
                                                            Color.Black.copy(.55f),
                                                            RoundedCornerShape(8.dp),
                                                        )
                                                        .padding(4.dp),
                                            )
                                    }
                            }
                        }
                    }
                    if (selected.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                        ) {
                            val picks = media.filter { it.uri in selected }
                            TextButton({ share(a, picks) }) { Text("Share") }
                            if (picks.isNotEmpty() && picks.none { it.video })
                                TextButton({
                                    enhanceUris =
                                        ArrayList(
                                            picks
                                                .map { pick ->
                                                    groups
                                                        .find { it.uri == pick.uri.toString() }
                                                        ?.source ?: pick.uri.toString()
                                                }
                                                .distinct()
                                        )
                                    current = picks.first().uri.toString()
                                    screen = "enhance"
                                    selected = emptySet()
                                }) {
                                    Text("Enhance")
                                }
                            TextButton({
                                trash.launch(
                                    IntentSenderRequest.Builder(
                                            MediaStore.createTrashRequest(
                                                    a.contentResolver,
                                                    selected,
                                                    true,
                                                )
                                                .intentSender
                                        )
                                        .build()
                                )
                            }) {
                                Text("Trash")
                            }
                            TextButton({ selected = emptySet() }) { Text("Done") }
                        }
                    } else
                        Row(
                            Modifier.fillMaxWidth().height(62.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                        ) {
                            for (label in listOf("Photos", "Albums")) Column(
                                Modifier.clickable {
                                        tab = label
                                        album = null
                                        query = ""
                                        searching = false
                                    }
                                    .padding(horizontal = 28.dp, vertical = 5.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Glyph(
                                    label,
                                    if (tab == label) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    label,
                                    fontSize = 12.sp,
                                    fontWeight =
                                        if (tab == label) FontWeight.Bold else FontWeight.Normal,
                                )
                            }
                        }
                }
        }
    }
}

@Composable
fun Glyph(name: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    androidx.compose.foundation.Canvas(
        Modifier.size(24.dp).semantics { contentDescription = name }
    ) {
        val s = size.width / 24
        fun p(x: Int, y: Int) = androidx.compose.ui.geometry.Offset(x * s, y * s)
        fun line(x: Int, y: Int, u: Int, v: Int) =
            drawLine(color, p(x, y), p(u, v), 1.7f * s, StrokeCap.Round)
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(1.6f * s)
        when (name) {
            "Search" -> {
                drawCircle(color, 6.6f * s, p(10, 10), style = stroke)
                line(15, 15, 21, 21)
            }
            "More" -> for (i in listOf(5, 12, 19)) drawCircle(color, 1.65f * s, p(i, 12))
            "Albums" -> {
                line(6, 4, 19, 4)
                drawRoundRect(
                    color,
                    p(3, 8),
                    androidx.compose.ui.geometry.Size(18 * s, 13 * s),
                    androidx.compose.ui.geometry.CornerRadius(2 * s),
                    style = stroke,
                )
            }
            else -> {
                drawRoundRect(
                    color,
                    p(3, 3),
                    androidx.compose.ui.geometry.Size(18 * s, 18 * s),
                    androidx.compose.ui.geometry.CornerRadius(3 * s),
                    style = stroke,
                )
                line(4, 17, 10, 11)
                line(10, 11, 14, 15)
                line(14, 15, 17, 12)
                line(17, 12, 20, 16)
            }
        }
    }
}
