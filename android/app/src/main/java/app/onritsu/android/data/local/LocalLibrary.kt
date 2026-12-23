package app.onritsu.android.data.local

import androidx.room.withTransaction
import app.onritsu.android.data.db.LocalFileUpdate
import app.onritsu.android.data.db.MAX_SQL_IDS
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.coroutineContext

/** Keeps the rows of on-device songs in step with the files. */
class LocalLibrary(
    private val db: OnritsuDatabase,
    private val reader: LocalFileReader,
    private val onFileChanged: (trackId: String, oldCoverPath: String?) -> Unit = { _, _ -> },
) {
    private val dao = db.dao()
    private val lock = Mutex()

    /** Returns the number of on-device songs. Only new and changed files are opened. */
    suspend fun scan(folderUris: Set<String>): Int = lock.withLock {
        withContext(Dispatchers.IO) {
            val listing = reader.list(folderUris)
            val existing = dao.getTracksBySourceWithMissing("local")
            val plan = LocalScanPlanner.plan(existing, listing)

            db.withTransaction {
                val now = nowSec()
                plan.missingIds.chunked(MAX_SQL_IDS).forEach { dao.markTracksMissing(it, now) }
                for ((row, file) in plan.unchanged) {
                    if (row.missingSince != null || row.lyricsUri != file.lyricsUri) {
                        dao.setLocalFilePresent(row.id, file.lyricsUri)
                    }
                }
            }
            for (batch in plan.changed.chunked(BATCH)) {
                coroutineContext.ensureActive()
                val updates = batch.map { (row, file) -> row to fileUpdate(row, file) }
                dao.updateLocalFiles(updates.map { it.second })
                for ((row, update) in updates) {
                    val oldCover = row.coverPath.takeIf { it != update.coverPath }
                    if (row.fileSize != update.fileSize || oldCover != null) onFileChanged(row.id, oldCover)
                }
            }
            val usedIds = existing.mapTo(HashSet()) { it.id }
            for (batch in plan.added.chunked(BATCH)) {
                coroutineContext.ensureActive()
                dao.insertTracks(batch.map { newTrack(it, usedIds) })
            }
            plan.unchanged.size + plan.changed.size + plan.added.size
        }
    }

    private fun fileUpdate(row: TrackEntity, file: LocalFile): LocalFileUpdate {
        val tags = reader.readTags(file, row.id)
        // A moved file is still the same recording, so its loudness stays valid.
        val sameContent = row.fileSize == file.size
        return LocalFileUpdate(
            id = row.id,
            localUri = file.uri,
            offlinePath = file.path,
            relPath = file.relPath,
            format = file.extension,
            durationMs = tags.durationMs,
            title = tags.title,
            artist = tags.artist,
            albumArtist = tags.albumArtist,
            album = tags.album,
            trackNumber = tags.trackNumber,
            discNumber = tags.discNumber,
            year = tags.year,
            genre = tags.genre,
            hasCover = tags.coverPath != null,
            coverPath = tags.coverPath,
            replayGainDb = row.replayGainDb.takeIf { sameContent },
            loudnessFailures = if (sameContent) row.loudnessFailures else 0,
            fileSize = file.size,
            fileModifiedAt = file.modifiedAt,
            lyricsUri = file.lyricsUri,
            missingSince = null,
            updatedAt = nowSec(),
        )
    }

    private fun newTrack(file: LocalFile, usedIds: MutableSet<String>): TrackEntity {
        // The address of a file can be used again after its first track moved elsewhere.
        val id = LocalScanner.trackIdFor(file).takeIf { usedIds.add(it) }
            ?: "${LocalScanner.trackIdFor(file)}_${UUID.randomUUID()}"
        val tags = reader.readTags(file, id)
        return TrackEntity(
            id = id,
            source = "local",
            localUri = file.uri,
            offlinePath = file.path,
            relPath = file.relPath,
            format = file.extension,
            durationMs = tags.durationMs,
            title = tags.title,
            artist = tags.artist,
            albumArtist = tags.albumArtist,
            album = tags.album,
            trackNumber = tags.trackNumber,
            discNumber = tags.discNumber,
            year = tags.year,
            genre = tags.genre,
            hasCover = tags.coverPath != null,
            coverPath = tags.coverPath,
            createdAt = file.addedAtSec,
            updatedAt = nowSec(),
            fileSize = file.size,
            fileModifiedAt = file.modifiedAt,
            lyricsUri = file.lyricsUri,
        )
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    private companion object {
        /** Small batches, so a first scan fills the library while it runs. */
        const val BATCH = 40
    }
}
