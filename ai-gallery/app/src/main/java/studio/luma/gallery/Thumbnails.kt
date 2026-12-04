package studio.luma.gallery

import android.content.Context
import android.graphics.Bitmap
import android.os.CancellationSignal
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

internal data class GridCell(
    val media: MediaItem? = null,
    val date: String? = null,
    val sectionStart: String? = null,
) {
    val key = media?.uri?.toString() ?: "date-" + sectionStart
}

private data class ThumbKey(val item: android.net.Uri, val date: Long, val edge: Int)

private object PreviewCache {
    private val cache =
        object : LruCache<ThumbKey, Bitmap>(32 * 1024 * 1024) {
            override fun sizeOf(key: ThumbKey, value: Bitmap) = value.allocationByteCount
        }
    private val decoders = Dispatchers.IO.limitedParallelism(3)

    fun cached(item: MediaItem, size: Int) = cache.get(ThumbKey(item.uri, item.date, size))

    suspend fun load(context: Context, item: MediaItem, size: Int): Bitmap? {
        val key = ThumbKey(item.uri, item.date, size)
        cache.get(key)?.let {
            return it
        }
        return withContext(decoders) {
            cache.get(key)?.let {
                return@withContext it
            }
            suspendCancellableCoroutine<Bitmap?> { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                val image =
                    runCatching {
                            context.contentResolver.loadThumbnail(
                                item.uri,
                                Size(size, size),
                                signal,
                            )
                        }
                        .getOrNull()
                if (image != null && !signal.isCanceled) cache.put(key, image)
                continuation.resume(image)
            }
        }
    }
}

@Composable
internal fun Thumb(m: MediaItem, mod: Modifier, edge: Int = 480) {
    val context = LocalContext.current.applicationContext
    val image by
        key(m.uri, m.date, edge) {
            produceState(PreviewCache.cached(m, edge)) {
                if (value == null) value = PreviewCache.load(context, m, edge)
            }
        }
    val bitmap = image
    if (bitmap == null) Box(mod.background(MaterialTheme.colorScheme.surfaceVariant))
    else
        Image(
            remember(bitmap) { bitmap.asImageBitmap() },
            m.name,
            mod,
            contentScale = ContentScale.Crop,
        )
}

@Composable
internal fun PrefetchGrid(state: LazyGridState, cells: List<GridCell>, columns: Int, edge: Int) {
    val context = LocalContext.current.applicationContext
    LaunchedEffect(state, cells, columns, edge) {
        var previous = state.firstVisibleItemIndex
        snapshotFlow { state.firstVisibleItemIndex / columns }
            .distinctUntilChanged()
            .collectLatest {
                val first = state.firstVisibleItemIndex
                val last = state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
                val upcoming =
                    if (first < previous) (first - 1 downTo maxOf(0, first - columns))
                    else (last + 1..minOf(cells.lastIndex, last + columns))
                previous = first
                // Give visible images first access to the decode pool after a fling.
                delay(65)
                for (index in upcoming) cells.getOrNull(index)?.media?.let {
                    PreviewCache.load(context, it, edge)
                }
            }
    }
}
