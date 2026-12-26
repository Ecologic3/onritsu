package app.onritsu.android.data

import android.content.Context
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.db.OnritsuDao
import app.onritsu.android.data.db.TrackEntity
import java.io.File

/** Files of server tracks that were saved on this device, and their covers. */
class OfflineStore(
    context: Context,
    private val api: OnritsuApiClient,
    private val dao: OnritsuDao,
) {
    private val audioDir = File(context.filesDir, "offline_audio").apply { mkdirs() }
    private val coversDir = File(context.filesDir, "offline_covers").apply { mkdirs() }
    /** Less two seconds, because some file systems count time in steps that long. */
    private val startedAt = System.currentTimeMillis() - 2_000L

    /** Downloads whatever part of the offline copy is missing or outdated. */
    suspend fun download(requested: TrackEntity) {
        val track = dao.getTrackById(requested.id) ?: throw UserMessageException("Song is no longer on the server")
        val remoteId = track.remoteId ?: throw UserMessageException("Song is already on this phone")
        val current = track.offlinePath?.let { File(it) }
        if (!hasCurrentAudio(track)) {
            val dest = File(audioDir, "$remoteId.${track.format.ifBlank { "opus" }}")
            // Known before the server is asked.
            if (!hasRoomFor(audioDir.usableSpace, track.fileSize)) throw StorageFullException()
            api.downloadFile(api.fileUrl(remoteId), dest) { length ->
                val needed = if (length > 0L) length else track.fileSize
                if (!hasRoomFor(audioDir.usableSpace, needed)) throw StorageFullException()
            }
            // Sync or a disconnect may have removed the track in the meantime.
            if (dao.setOfflineFile(track.id, dest.absolutePath, track.fileSize) == 0) {
                dest.delete()
                throw UserMessageException("Song is no longer on the server")
            }
            if (current != null && current != dest) current.delete()
        }
        if (track.hasCover && !isCoverCurrent(track)) {
            // A missing cover must not turn a finished download into a failure.
            resultOf { downloadCover(track, remoteId) }
        }
    }

    private suspend fun downloadCover(track: TrackEntity, remoteId: String) {
        val dest = File(coversDir, coverFileName(remoteId, track.coverHash))
        api.downloadFile(api.coverUrl(remoteId, 512, track.coverHash), dest)
        if (dao.setCoverPath(track.id, dest.absolutePath) == 0) {
            dest.delete()
        } else {
            track.coverPath?.let { File(it) }?.takeIf { it != dest }?.delete()
        }
    }

    suspend fun remove(track: TrackEntity) {
        val current = dao.getTrackById(track.id) ?: track
        dao.setOfflineFile(current.id, null, null)
        if (current.remoteId != null) dao.setCoverPath(current.id, null)
        deleteFiles(current)
    }

    /** Only touches files this class created, never the user's own. */
    fun deleteFiles(track: TrackEntity) {
        track.offlinePath?.let { File(it) }?.takeIf { it.parentFile == audioDir }?.delete()
        deleteCover(track.coverPath)
    }

    fun deleteCover(path: String?) {
        path?.let { File(it) }?.takeIf { it.parentFile == coversDir }?.delete()
    }

    fun deleteAllFiles() {
        audioDir.listFiles()?.forEach { it.delete() }
        coversDir.listFiles()?.forEach { it.delete() }
    }

    /** Removes aborted downloads of earlier runs and files no track points to. */
    suspend fun deleteLeftovers() {
        val known = dao.getTracksBySourceWithMissing("remote")
            .flatMap { listOfNotNull(it.offlinePath, it.coverPath) }
            .toSet()
        for (dir in listOf(audioDir, coversDir)) {
            dir.listFiles()?.forEach { file ->
                if (file.lastModified() < startedAt && file.absolutePath !in known) file.delete()
            }
        }
    }

    companion object {
        private const val RESERVED_BYTES = 100L * 1024L * 1024L

        fun hasRoomFor(usableBytes: Long, neededBytes: Long): Boolean =
            usableBytes - neededBytes.coerceAtLeast(0L) >= RESERVED_BYTES

        fun coverFileName(remoteId: String, coverHash: String?): String =
            if (coverHash.isNullOrBlank()) "$remoteId.jpg" else "${remoteId}_${coverHash.take(16)}.jpg"

        /** Older downloads have no recorded server size, there the file length has to match. */
        fun isAudioCurrent(track: TrackEntity): Boolean {
            val file = track.offlinePath?.takeIf { it.isNotBlank() }?.let { File(it) } ?: return false
            if (!file.isFile) return false
            if (track.fileSize <= 0L) return true
            return (track.offlineServerSize ?: file.length()) == track.fileSize
        }

        /** The file the user put on this phone is as good as a copy of the server's. */
        private fun hasCurrentAudio(track: TrackEntity): Boolean =
            if (track.offlinePath.isNullOrBlank()) !track.localUri.isNullOrBlank() else isAudioCurrent(track)

        fun isCoverCurrent(track: TrackEntity): Boolean {
            val file = track.coverPath?.let { File(it) } ?: return false
            return file.isFile && file.name == coverFileName(track.remoteId.orEmpty(), track.coverHash)
        }

        /** True for a song on this phone whose audio or cover changed on the server. */
        fun needsRefresh(track: TrackEntity): Boolean {
            if (track.remoteId == null || !track.isAvailableOffline) return false
            return !hasCurrentAudio(track) || (track.hasCover && !isCoverCurrent(track))
        }
    }
}
