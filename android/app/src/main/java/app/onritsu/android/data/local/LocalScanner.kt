package app.onritsu.android.data.local

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

data class LocalScanResult(
    val tracks: List<TrackEntity>,
    val importedScanned: Boolean,
    val safScanned: Boolean,
    val mediaStoreScanned: Boolean,
)

class LocalScanner(private val context: Context) {

    private val supportedExtensions = setOf("opus", "flac", "mp3", "m4a", "aac", "ogg", "oga", "wav", "webm")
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

    suspend fun scanAll(extraTreeUris: Set<String>): LocalScanResult = withContext(Dispatchers.IO) {
        val collected = mutableListOf<TrackEntity>()

        // 1. App-local imported folder (populated by Android Share intents / external tools)
        val importedOk = runCatching {
            scanDirectoryFiles(importedDir, importedDir, collected)
            true
        }.getOrDefault(false)

        // 2. User-selected SAF folders (Android Storage Access Framework)
        var safOk = true
        for (rawUri in extraTreeUris) {
            val ok = runCatching {
                val tree = DocumentFile.fromTreeUri(context, Uri.parse(rawUri)) ?: return@runCatching false
                if (!tree.canRead()) return@runCatching false
                scanDocumentTree(tree, "", collected)
                true
            }.getOrDefault(false)
            if (!ok) safOk = false
        }

        // 3. System MediaStore audio library (only when permission is granted)
        val mediaStoreOk = if (hasAudioPermission()) {
            runCatching {
                scanMediaStore(collected)
                true
            }.getOrDefault(false)
        } else {
            false
        }

        LocalScanResult(
            tracks = deduplicateTracks(collected),
            importedScanned = importedOk,
            safScanned = safOk,
            mediaStoreScanned = mediaStoreOk,
        )
    }

    private fun scanDirectoryFiles(
        root: File,
        dir: File,
        out: MutableList<TrackEntity>,
    ) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                scanDirectoryFiles(root, child, out)
            } else if (child.isFile) {
                val ext = child.extension.lowercase()
                if (ext !in supportedExtensions) continue
                val rel = child.relativeTo(root).path.replace('\\', '/')
                val id = stableLocalId(PREFIX_IMPORTED, "file:$rel")
                val meta = readMetadataFromPath(child.absolutePath, child.nameWithoutExtension, ext, id)
                out += meta.copy(
                    localUri = Uri.fromFile(child).toString(),
                    offlinePath = child.absolutePath,
                    relPath = "Imported/$rel",
                    createdAt = child.lastModified() / 1000L,
                    updatedAt = child.lastModified() / 1000L,
                )
            }
        }
    }

    private fun scanDocumentTree(
        dir: DocumentFile,
        prefix: String,
        out: MutableList<TrackEntity>,
    ) {
        for (child in dir.listFiles()) {
            val name = child.name ?: continue
            if (name.startsWith(".")) continue
            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
            if (child.isDirectory) {
                scanDocumentTree(child, rel, out)
            } else if (child.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext !in supportedExtensions) continue
                val id = stableLocalId(PREFIX_SAF, "saf:${child.uri}")
                val stem = name.substringBeforeLast('.', name)
                val meta = readMetadataFromUri(child.uri, stem, ext, id)
                out += meta.copy(
                    localUri = child.uri.toString(),
                    relPath = rel,
                    createdAt = child.lastModified() / 1000L,
                    updatedAt = child.lastModified() / 1000L,
                )
            }
        }
    }

    private fun scanMediaStore(out: MutableList<TrackEntity>) {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            }
        }.toTypedArray()

        context.contentResolver.query(
            collection,
            projection,
            "${MediaStore.Audio.Media.IS_MUSIC} != 0",
            null,
            null,
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
            val yearCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
            val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
            } else {
                -1
            }

            while (cursor.moveToNext()) {
                val mediaId = cursor.getLong(idCol)
                val displayName = cursor.getString(nameCol) ?: continue
                val ext = displayName.substringAfterLast('.', "").lowercase()
                if (ext !in supportedExtensions) continue
                val contentUri = ContentUris.withAppendedId(collection, mediaId)
                val id = stableLocalId(PREFIX_MEDIASTORE, "ms:$mediaId")
                val relPrefix = if (relCol >= 0) cursor.getString(relCol).orEmpty().trim('/') else "Device"
                val relPath = if (relPrefix.isBlank()) displayName else "$relPrefix/$displayName"

                val rawTitle = cursor.getString(titleCol)?.trim().takeUnless { it.isNullOrEmpty() }
                    ?: displayName.substringBeforeLast('.', displayName)
                val rawArtist = cursor.getString(artistCol)?.trim()
                    .takeUnless { it.isNullOrEmpty() || it == "<unknown>" } ?: "Unknown Artist"
                val rawAlbum = cursor.getString(albumCol)?.trim()
                    .takeUnless { it.isNullOrEmpty() || it == "<unknown>" }
                val durMs = cursor.getLong(durCol).coerceAtLeast(0L)
                val trackNum = cursor.getInt(trackCol).takeIf { it > 0 }?.rem(1000)
                val year = cursor.getInt(yearCol).takeIf { it > 0 }
                val added = cursor.getLong(addedCol)

                val coverFile = extractCoverFromUri(contentUri, id)

                out += TrackEntity(
                    id = id,
                    source = "local",
                    localUri = contentUri.toString(),
                    relPath = relPath,
                    format = ext,
                    durationMs = durMs,
                    title = rawTitle,
                    artist = rawArtist,
                    album = rawAlbum,
                    trackNumber = trackNum,
                    year = year,
                    hasCover = coverFile != null,
                    coverPath = coverFile?.absolutePath,
                    createdAt = added,
                    updatedAt = added,
                )
            }
        }
    }

    private fun readMetadataFromPath(path: String, fallbackTitle: String, ext: String, id: String): TrackEntity {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            extractTrackEntity(mmr, fallbackTitle, ext, id)
        } catch (_: Exception) {
            TrackEntity(
                id = id,
                source = "local",
                relPath = fallbackTitle,
                format = ext,
                durationMs = 0L,
                title = fallbackTitle,
                artist = "Unknown Artist",
            )
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun readMetadataFromUri(uri: Uri, fallbackTitle: String, ext: String, id: String): TrackEntity {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            extractTrackEntity(mmr, fallbackTitle, ext, id)
        } catch (_: Exception) {
            TrackEntity(
                id = id,
                source = "local",
                relPath = fallbackTitle,
                format = ext,
                durationMs = 0L,
                title = fallbackTitle,
                artist = "Unknown Artist",
            )
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun extractTrackEntity(
        mmr: MediaMetadataRetriever,
        fallbackTitle: String,
        ext: String,
        id: String,
    ): TrackEntity {
        val title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: fallbackTitle
        val artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: "Unknown Artist"
        val albumArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.trim()
            .takeUnless { it.isNullOrEmpty() }
        val album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim()
            .takeUnless { it.isNullOrEmpty() }
        val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val trackNum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
            ?.substringBefore('/')?.trim()?.toIntOrNull()
        val year = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)?.trim()?.toIntOrNull()
        val genre = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)?.trim()
            .takeUnless { it.isNullOrEmpty() }
        val coverBytes = mmr.embeddedPicture
        val coverFile = if (coverBytes != null && coverBytes.isNotEmpty()) {
            File(coversDir, "$id.jpg").also { f ->
                if (!f.exists()) runCatching { f.writeBytes(coverBytes) }
            }
        } else {
            null
        }

        return TrackEntity(
            id = id,
            source = "local",
            relPath = fallbackTitle,
            format = ext,
            durationMs = durationMs,
            title = title,
            artist = artist,
            albumArtist = albumArtist,
            album = album,
            trackNumber = trackNum,
            year = year,
            genre = genre,
            hasCover = coverFile != null,
            coverPath = coverFile?.absolutePath,
        )
    }

    private fun extractCoverFromUri(uri: Uri, id: String): File? {
        val target = File(coversDir, "$id.jpg")
        if (target.exists()) return target
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            val bytes = mmr.embeddedPicture
            if (bytes != null && bytes.isNotEmpty()) {
                target.writeBytes(bytes)
                target
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun stableLocalId(prefix: String, seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
        return prefix + digest.take(12).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val PREFIX_IMPORTED = "local_imp_"
        const val PREFIX_SAF = "local_saf_"
        const val PREFIX_MEDIASTORE = "local_ms_"

        /**
         * Deduplicates overlapping files discovered across Imported, SAF, and MediaStore
         * by preserving the first (highest-priority) entry matching filename + rounded duration.
         */
        fun deduplicateTracks(tracks: List<TrackEntity>): List<TrackEntity> {
            val seenIds = HashSet<String>()
            val seenFingerprints = HashSet<String>()
            val result = ArrayList<TrackEntity>(tracks.size)
            for (t in tracks) {
                if (!seenIds.add(t.id)) continue
                val fileName = t.relPath.replace('\\', '/').substringAfterLast('/').lowercase()
                val durationSec = (t.durationMs / 1000L).coerceAtLeast(0L)
                val fingerprint = "$fileName|$durationSec|${t.format.lowercase()}"
                if (fileName.isNotEmpty() && !seenFingerprints.add(fingerprint)) {
                    continue
                }
                result += t
            }
            return result
        }
    }
}
