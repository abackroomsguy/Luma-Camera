package studio.luma.gallery

import android.content.*
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.room.*
import androidx.room.Entity
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*

data class MediaItem(
    val uri: Uri,
    val name: String,
    val album: String,
    val date: Long,
    val video: Boolean,
    val width: Int,
    val height: Int,
    val mime: String,
    val added: Long = date,
    val folder: String = album,
    val owner: String = "",
)

private val cameraCaptureName = Regex(
    """^(Lens-[0-9]{10,16}-[0-9a-f]{6,32})-(original-1|[0-9.]+x-digital|(?:signature|natural|extreme)-[0-9a-f-]+)\.jpg$""",
    RegexOption.IGNORE_CASE,
)

private val cameraCaptureFolders = setOf(
    "DCIM/A55 Lens", "DCIM/Luma", "Pictures/A55 Lens/Enhanced", "Pictures/Luma/Enhanced",
)

private data class CapturePart(val item: MediaItem, val group: String, val kind: String)

/** Only group matching files from Luma's capture directories and MediaStore volume. */
internal fun cameraDevelopmentVariants(items: List<MediaItem>): List<Variant> {
    val versions = items.mapNotNull { item ->
        if (item.video || item.folder.trimEnd('/') !in cameraCaptureFolders) return@mapNotNull null
        val match = cameraCaptureName.matchEntire(item.name) ?: return@mapNotNull null
        val volume = item.uri.pathSegments.firstOrNull() ?: return@mapNotNull null
        CapturePart(item, "$volume/${match.groupValues[1].lowercase()}", match.groupValues[2])
    }
    val originals = versions.filter { (item, _, kind) ->
        item.folder.startsWith("DCIM/") && kind.equals("original-1", ignoreCase = true)
    }.associate { (item, key, _) -> key to item.uri.toString() }
    return versions.mapNotNull { (item, key, kind) ->
        val source = originals[key] ?: return@mapNotNull null
        if (kind.equals("original-1", ignoreCase = true)) null else Variant(item.uri.toString(), source)
    }
}

@Entity data class Favorite(@PrimaryKey val uri: String)

@Entity data class Variant(@PrimaryKey val uri: String, val source: String)

@Entity
data class Transfer(
    @PrimaryKey val id: String,
    val source: String,
    val inputs: String,
    val options: String,
    val status: String = "Queued",
    val progress: Int = 0,
    val remote: String = "",
    val result: String = "",
)

@Dao
interface Catalog {
    @Query("SELECT uri FROM Favorite") fun favorites(): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun save(f: Favorite)

    @Query("DELETE FROM Favorite WHERE uri=:uri") suspend fun unfavorite(uri: String)

    @Query("SELECT * FROM Variant") fun groups(): Flow<List<Variant>>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun link(v: Variant)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun transfer(j: Transfer)

    @Query("SELECT * FROM Transfer ORDER BY rowid DESC") fun history(): Flow<List<Transfer>>

    @Query("SELECT * FROM Transfer WHERE id=:id") suspend fun job(id: String): Transfer?

    @Query(
        "UPDATE Transfer SET status=:state, progress=:value WHERE id=:id AND status NOT IN ('Cancelled','Saved')"
    )
    suspend fun progress(id: String, state: String, value: Int)

    @Query("UPDATE Transfer SET remote=:remote WHERE id=:id")
    suspend fun remote(id: String, remote: String)
}

@Database(
    entities = [Favorite::class, Variant::class, Transfer::class],
    version = 1,
    exportSchema = false,
)
abstract class LibraryDb : RoomDatabase() {
    abstract fun catalog(): Catalog

    companion object {
        @Volatile private var instance: LibraryDb? = null

        fun get(c: Context) =
            instance
                ?: synchronized(this) {
                    instance
                        ?: Room.databaseBuilder(
                                c.applicationContext,
                                LibraryDb::class.java,
                                "luma.db",
                            )
                            .build()
                            .also { instance = it }
                }
    }
}

fun readMedia(context: Context): List<MediaItem> {
    val r = context.contentResolver
    val columns =
        arrayOf(
            "_id",
            "_display_name",
            "bucket_display_name",
            "datetaken",
            "date_added",
            "mime_type",
            "width",
            "height",
            "media_type",
            "volume_name",
            "relative_path",
            "owner_package_name",
        )
    return buildList {
        r.query(
                MediaStore.Files.getContentUri("external"),
                columns,
                "media_type IN (1,3) AND is_pending=0 AND is_trashed=0",
                null,
                "COALESCE(datetaken,date_added*1000) DESC, _id DESC",
            )
            ?.use { c ->
                while (c.moveToNext()) {
                    val video = c.getInt(8) == 3
                    val volume = c.getString(9) ?: "external"
                    val base =
                        if (video) MediaStore.Video.Media.getContentUri(volume)
                        else MediaStore.Images.Media.getContentUri(volume)
                    val added = c.getLong(4) * 1000
                    add(
                        MediaItem(
                            ContentUris.withAppendedId(base, c.getLong(0)),
                            c.getString(1) ?: "Untitled",
                            c.getString(2) ?: "Library",
                            c.getLong(3).takeIf { it > 0 } ?: added,
                            video,
                            c.getInt(6),
                            c.getInt(7),
                            c.getString(5).orEmpty(),
                            added,
                            c.getString(10).orEmpty(),
                            c.getString(11).orEmpty(),
                        )
                    )
                }
            }
    }
}

fun mediaChanges(c: Context) =
    callbackFlow {
            val observer =
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        trySend(Unit)
                    }
                }
            c.contentResolver.registerContentObserver(MediaStore.AUTHORITY_URI, true, observer)
            trySend(Unit)
            awaitClose { c.contentResolver.unregisterContentObserver(observer) }
        }
        .conflate()

fun externalItem(c: Context, uri: Uri): MediaItem {
    require(uri.scheme == "content")
    val declared = c.contentResolver.getType(uri).orEmpty()
    val name =
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "Photograph"
    val rawTypes =
        mapOf(
            "dng" to "image/x-adobe-dng",
            "cr3" to "image/x-canon-cr3",
            "cr2" to "image/x-canon-cr2",
            "nef" to "image/x-nikon-nef",
            "arw" to "image/x-sony-arw",
            "raf" to "image/x-fuji-raf",
        )
    val mime =
        if (declared.startsWith("image/") || declared.startsWith("video/")) declared
        else rawTypes[name.substringAfterLast('.').lowercase()] ?: declared
    return MediaItem(
        uri,
        name,
        "Imported",
        System.currentTimeMillis(),
        mime.startsWith("video/"),
        0,
        0,
        mime,
    )
}

fun importMedia(c: Context, uri: Uri, folder: String = "Luma Imports"): Uri {
    val m = externalItem(c, uri)
    require(m.mime.startsWith("image/") || m.video) { "Choose a photograph or video" }
    val root =
        if (m.video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val values =
        ContentValues().apply {
            put("_display_name", m.name.substringAfterLast('/'))
            put("mime_type", m.mime)
            put("relative_path", if (m.video) "Movies/$folder/" else "Pictures/$folder/")
            put("is_pending", 1)
        }
    val r = c.contentResolver
    val out = requireNotNull(r.insert(root, values))
    try {
        requireNotNull(r.openInputStream(uri)).use { src ->
            requireNotNull(r.openOutputStream(out)).use { src.copyTo(it) }
        }
        require(r.update(out, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
        return out
    } catch (t: Throwable) {
        r.delete(out, null, null)
        throw t
    }
}

fun share(c: Context, items: List<MediaItem>) {
    if (items.isEmpty()) return
    val uris = ArrayList(items.map { it.uri })
    val intent =
        Intent(if (items.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type =
                when {
                    items.all { it.video } -> "video/*"
                    items.none { it.video } -> "image/*"
                    else -> "*/*"
                }
            if (items.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first())
            else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData =
                ClipData.newRawUri("Photographs", uris.first()).also { clip ->
                    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    c.startActivity(Intent.createChooser(intent, "Share"))
}
