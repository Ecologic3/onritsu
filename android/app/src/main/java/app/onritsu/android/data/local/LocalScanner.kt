package app.onritsu.android.data.local

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.File
import java.security.MessageDigest

/** Tags and cover of one file. */
data class LocalTags(
    val title: String,
    val artist: String,
    val albumArtist: String?,
    val album: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val genre: String?,
    val durationMs: Long,
    val coverPath: String?,
)

interface LocalFileReader {
    /** Lists audio files without opening them. */
    fun list(folderUris: Set<String>): LocalListing

    fun readTags(file: LocalFile, trackId: String): LocalTags
}

class LocalScanner(private val context: Context) : LocalFileReader {
    private val coversDir = File(context.filesDir, "local_covers").apply { mkdirs() }
    val importedDir = File(context.filesDir, "imported_audio").apply { mkdirs() }

    fun hasAudioPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    /** Those of [folderUris] this app may no longer read. A card that is not inserted does not count. */
    fun withoutAccess(folderUris: Set<String>): Set<String> {
        val readable = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .mapTo(HashSet()) { it.uri.toString() }
        return folderUris - readable
    }

    override fun list(folderUris: Set<String>): LocalListing {
        val files = ArrayList<LocalFile>()
        val incomplete = HashSet<String>()

        // 1. App-local imported folder (populated by Android Share intents / external tools)
        listImported(importedDir, files)

        // 2. User-selected SAF folders (Android Storage Access Framework)
        for (folder in folderUris) {
            try {
                listFolder(Uri.parse(folder), files)
            } catch (_: Exception) {
                incomplete += folder
            }
        }

        // 3. System MediaStore audio library. Without the permission it lists what this app stored there,
        // up to Android 9 nothing.
        if (hasAudioPermission() || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                listMediaStore(files)
            } catch (_: Exception) {
                incomplete += MEDIA_STORE_ROOT
            }
        }
        return LocalListing(files, incomplete)
    }

    private fun listImported(dir: File, out: MutableList<LocalFile>) {
        val children = dir.listFiles() ?: return
        val lyrics = children.filter { it.isFile }.associateBy { it.name.lowercase() }
        for (child in children) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                listImported(child, out)
            } else if (child.isFile && isAudio(child.name)) {
                val rel = child.relativeTo(importedDir).path.replace('\\', '/')
                out += LocalFile(
                    source = LocalSource.IMPORTED,
                    uri = Uri.fromFile(child).toString(),
                    relPath = "Imported/$rel",
                    size = child.length(),
                    modifiedAt = child.lastModified(),
                    path = child.absolutePath,
                    lyricsUri = lyricsNames(child.name).firstNotNullOfOrNull { lyrics[it] }
                        ?.let { Uri.fromFile(it).toString() },
                )
            }
        }
    }

    /** One query per folder; DocumentFile would need several for every single file. */
    private fun listFolder(tree: Uri, out: MutableList<LocalFile>) {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val waiting = ArrayDeque(listOf(rootId to ""))
        while (waiting.isNotEmpty()) {
            val (folderId, prefix) = waiting.removeFirst()
            val children = try {
                listChildren(tree, folderId)
            } catch (e: Exception) {
                // A folder that is gone or a card that was pulled out reads as empty, not as broken.
                if (folderId == rootId) return
                throw e
            }
            val lyrics = children.filter { !it.isFolder }.associateBy { it.name.lowercase() }
            for (child in children) {
                if (child.name.startsWith(".")) continue
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isFolder) {
                    waiting += child.id to rel
                } else if (isAudio(child.name)) {
                    out += LocalFile(
                        source = LocalSource.FOLDER,
                        uri = documentUri(tree, child.id),
                        documentKey = "${tree.authority}|${child.id}",
                        relPath = rel,
                        size = child.size,
                        modifiedAt = child.modifiedAt,
                        lyricsUri = lyricsNames(child.name).firstNotNullOfOrNull { lyrics[it] }
                            ?.let { documentUri(tree, it.id) },
                    )
                }
            }
        }
    }

    private class FolderChild(
        val id: String,
        val name: String,
        val isFolder: Boolean,
        val size: Long,
        val modifiedAt: Long,
    )

    private fun listChildren(tree: Uri, folderId: String): List<FolderChild> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId)
        val cursor = context.contentResolver.query(uri, DOCUMENT_COLUMNS, null, null, null)
            ?: error("Folder cannot be listed")
        return cursor.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        FolderChild(
                            id = c.getString(0),
                            name = c.getString(1) ?: continue,
                            isFolder = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                            size = if (c.isNull(3)) 0L else c.getLong(3),
                            modifiedAt = if (c.isNull(4)) 0L else c.getLong(4),
                        ),
                    )
                }
            }
        }
    }

    private fun documentUri(tree: Uri, documentId: String): String =
        DocumentsContract.buildDocumentUriUsingTree(tree, documentId).toString()

    private fun listMediaStore(out: MutableList<LocalFile>) {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val extended = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.TRACK)
            add(MediaStore.Audio.Media.YEAR)
            add(MediaStore.Audio.Media.DATE_ADDED)
            add(MediaStore.Audio.Media.DATE_MODIFIED)
            add(MediaStore.Audio.Media.SIZE)
            @Suppress("DEPRECATION")
            add(MediaStore.Audio.Media.DATA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            }
            if (extended) {
                add(MediaStore.Audio.Media.ALBUM_ARTIST)
                add(MediaStore.Audio.Media.GENRE)
                add(MediaStore.Audio.Media.DISC_NUMBER)
            }
        }.toTypedArray()

        val lyrics = if (extended) listLyricsFiles() else emptyMap()
        val cursor = context.contentResolver.query(
            collection,
            projection,
            "${MediaStore.Audio.Media.IS_MUSIC} != 0",
            null,
            null,
        ) ?: error("Media library cannot be read")
        cursor.use { c ->
            while (c.moveToNext()) {
                @Suppress("DEPRECATION")
                val path = c.text(MediaStore.Audio.Media.DATA)
                val displayName = c.text(MediaStore.Audio.Media.DISPLAY_NAME)
                    ?: path?.substringAfterLast('/') ?: continue
                if (!isAudio(displayName)) continue
                val folder = relativeFolder(c, path)
                if (folder.split('/').any { it.startsWith(".") }) continue
                val discAndTrack = c.number(MediaStore.Audio.Media.TRACK)?.toInt() ?: 0
                out += LocalFile(
                    source = LocalSource.MEDIA_STORE,
                    uri = ContentUris.withAppendedId(collection, c.number(MediaStore.Audio.Media._ID) ?: continue)
                        .toString(),
                    relPath = if (folder.isBlank()) displayName else "$folder/$displayName",
                    size = c.number(MediaStore.Audio.Media.SIZE) ?: 0L,
                    modifiedAt = (c.number(MediaStore.Audio.Media.DATE_MODIFIED) ?: 0L) * 1000L,
                    addedAtSec = c.number(MediaStore.Audio.Media.DATE_ADDED) ?: 0L,
                    lyricsUri = if (extended) {
                        lyrics["$folder/${lyricsNames(displayName).first()}".lowercase()]
                    } else {
                        path?.let { lyricsNextTo(File(it)) }
                    },
                    mediaStoreTags = MediaStoreTags(
                        title = c.text(MediaStore.Audio.Media.TITLE),
                        artist = c.text(MediaStore.Audio.Media.ARTIST).takeUnless { it == MediaStore.UNKNOWN_STRING },
                        album = c.text(MediaStore.Audio.Media.ALBUM).takeUnless { it == MediaStore.UNKNOWN_STRING },
                        albumArtist = if (extended) c.text(MediaStore.Audio.Media.ALBUM_ARTIST) else null,
                        genre = if (extended) c.text(MediaStore.Audio.Media.GENRE) else null,
                        durationMs = (c.number(MediaStore.Audio.Media.DURATION) ?: 0L).coerceAtLeast(0L),
                        // TRACK holds the disc in the thousands.
                        trackNumber = (discAndTrack % 1000).takeIf { it > 0 },
                        discNumber = (if (extended) c.text(MediaStore.Audio.Media.DISC_NUMBER).leadingNumber() else null)
                            ?: (discAndTrack / 1000).takeIf { it > 0 },
                        year = c.number(MediaStore.Audio.Media.YEAR)?.toInt()?.takeIf { it > 0 },
                    ),
                )
            }
        }
    }

    private fun relativeFolder(c: Cursor, path: String?): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return c.text(MediaStore.Audio.Media.RELATIVE_PATH).orEmpty().trim('/')
        }
        @Suppress("DEPRECATION")
        val storage = Environment.getExternalStorageDirectory().path
        return path.orEmpty().substringBeforeLast('/', "").removePrefix(storage).trim('/')
    }

    /** The system lists `.lrc` files as subtitles, which the audio permission covers since Android 11. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun listLyricsFiles(): Map<String, String> {
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val columns = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.RELATIVE_PATH,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
        )
        return runCatching {
            context.contentResolver.query(
                files,
                columns,
                "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("%.lrc"),
                null,
            )?.use { c ->
                buildMap {
                    while (c.moveToNext()) {
                        val key = "${c.getString(1).orEmpty().trim('/')}/${c.getString(2)}".lowercase()
                        put(key, ContentUris.withAppendedId(files, c.getLong(0)).toString())
                    }
                }
            }
        }.getOrNull().orEmpty()
    }

    override fun readTags(file: LocalFile, trackId: String): LocalTags {
        val fallbackTitle = file.name.substringBeforeLast('.', file.name)
        val (own, ownCover) = if (file.extension == "wav") readWav(file) else null to null
        val known = own?.orElse(file.mediaStoreTags) ?: file.mediaStoreTags
        val mmr = MediaMetadataRetriever()
        try {
            if (file.path != null) mmr.setDataSource(file.path) else mmr.setDataSource(context, Uri.parse(file.uri))
            return LocalTags(
                title = known?.title ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: fallbackTitle,
                artist = known?.artist ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: UNKNOWN_ARTIST,
                albumArtist = known?.albumArtist ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                // Android names the folder when the file has no album.
                album = known?.album?.takeIf { it != file.folderName } ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                trackNumber = known?.trackNumber
                    ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER).leadingNumber(),
                discNumber = known?.discNumber
                    ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER).leadingNumber(),
                year = known?.year ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_YEAR).leadingNumber()
                    ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_DATE)?.take(4).leadingNumber(),
                genre = known?.genre ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_GENRE),
                durationMs = known?.durationMs?.takeIf { it > 0L }
                    ?: mmr.text(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                coverPath = (ownCover ?: mmr.embeddedPicture)?.let { saveCover(trackId, it) },
            )
        } catch (_: Exception) {
            return LocalTags(
                title = known?.title ?: fallbackTitle,
                artist = known?.artist ?: UNKNOWN_ARTIST,
                albumArtist = known?.albumArtist,
                album = known?.album?.takeIf { it != file.folderName },
                trackNumber = known?.trackNumber,
                discNumber = known?.discNumber,
                year = known?.year,
                genre = known?.genre,
                durationMs = known?.durationMs ?: 0L,
                coverPath = ownCover?.let { saveCover(trackId, it) },
            )
        } finally {
            runCatching { mmr.release() }
        }
    }

    /** Tags and cover of a WAV file. Android does not find them, so an edit would be gone after the next scan. */
    private fun readWav(file: LocalFile): Pair<MediaStoreTags?, ByteArray?> {
        val cover = File.createTempFile("tags_", null, context.cacheDir)
        return try {
            val opened = if (file.path != null) {
                ParcelFileDescriptor.open(File(file.path), ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                context.contentResolver.openFileDescriptor(Uri.parse(file.uri), "r")
            }
            opened?.let { CoreTagBridge.readWavTags(it, cover) } to cover.readBytes().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null to null
        } finally {
            cover.delete()
        }
    }

    /** The name holds the content hash, so a changed cover gets a new address. */
    private fun saveCover(trackId: String, bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val file = File(coversDir, "${trackId}_${sha256(bytes).take(16)}.jpg")
        return runCatching {
            if (!file.isFile) file.writeBytes(bytes)
            file.absolutePath
        }.getOrNull()
    }

    fun deleteCover(path: String) {
        File(path).takeIf { it.parentFile == coversDir }?.delete()
    }

    private fun MediaMetadataRetriever.text(key: Int): String? =
        extractMetadata(key)?.trim()?.takeIf { it.isNotEmpty() }

    private fun Cursor.text(column: String): String? =
        getColumnIndex(column).takeIf { it >= 0 }?.let { getString(it) }?.trim()?.takeIf { it.isNotEmpty() }

    private fun Cursor.number(column: String): Long? =
        getColumnIndex(column).takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) }

    companion object {
        const val PREFIX_IMPORTED = "local_imp_"
        const val PREFIX_SAF = "local_saf_"
        const val PREFIX_MEDIASTORE = "local_ms_"
        const val UNKNOWN_ARTIST = "Unknown Artist"
        private const val MEDIA_STORE_ROOT = "content://media/"
        private val AUDIO_EXTENSIONS = setOf("opus", "flac", "mp3", "m4a", "aac", "ogg", "oga", "wav", "webm")
        private val DOCUMENT_COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        fun isAudio(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS

        /** Synced lyrics win over plain ones. */
        fun lyricsNames(audioName: String): List<String> {
            val stem = audioName.substringBeforeLast('.', audioName).lowercase()
            return listOf("$stem.lrc", "$stem.txt")
        }

        fun lyricsNextTo(audio: File): String? {
            val stem = audio.path.substringBeforeLast('.', audio.path)
            return listOf("lrc", "txt").map { File("$stem.$it") }
                .firstOrNull { it.canRead() }
                ?.let { Uri.fromFile(it).toString() }
        }

        fun trackIdFor(file: LocalFile): String {
            val prefix = when (file.source) {
                LocalSource.IMPORTED -> PREFIX_IMPORTED
                LocalSource.FOLDER -> PREFIX_SAF
                LocalSource.MEDIA_STORE -> PREFIX_MEDIASTORE
            }
            return prefix + sha256(file.uri.toByteArray()).take(24)
        }

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun String?.leadingNumber(): Int? =
            this?.trim()?.takeWhile { it.isDigit() }?.toIntOrNull()?.takeIf { it > 0 }
    }
}
