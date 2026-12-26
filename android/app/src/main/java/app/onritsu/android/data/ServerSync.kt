package app.onritsu.android.data

import androidx.room.withTransaction
import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.api.PlayEventUploadDto
import app.onritsu.android.data.api.PlaylistDetailDto
import app.onritsu.android.data.api.RemotePlaylistDto
import app.onritsu.android.data.api.RemoteTrackDto
import app.onritsu.android.data.db.MAX_SQL_IDS
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PendingPlaylistEditEntity
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.RemoteTrackUpdate
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

fun RemoteTrackDto.toUpdate() = RemoteTrackUpdate(
    id = "$REMOTE_ID_PREFIX$id",
    remoteId = id,
    libraryId = libraryId,
    relPath = relPath,
    format = format,
    durationMs = durationMs,
    bitrateKbps = bitrateKbps,
    title = title,
    artist = artist,
    albumArtist = albumArtist,
    album = album,
    trackNumber = trackNumber,
    discNumber = discNumber,
    year = year,
    genre = genre,
    hasCover = hasCover,
    coverHash = coverHash,
    publicCoverUrl = publicCoverUrl,
    replayGainDb = replayGainDb,
    fileSize = fileSize,
    createdAt = createdAt,
    missingSince = null,
)

private fun TrackEntity.serverFields() = RemoteTrackUpdate(
    id = id,
    remoteId = remoteId,
    libraryId = libraryId,
    relPath = relPath,
    format = format,
    durationMs = durationMs,
    bitrateKbps = bitrateKbps,
    title = title,
    artist = artist,
    albumArtist = albumArtist,
    album = album,
    trackNumber = trackNumber,
    discNumber = discNumber,
    year = year,
    genre = genre,
    hasCover = hasCover,
    coverHash = coverHash,
    publicCoverUrl = publicCoverUrl,
    replayGainDb = replayGainDb,
    fileSize = fileSize,
    createdAt = createdAt,
    missingSince = missingSince,
)

/**
 * Exchanges data with the server. Everything that writes to the server and the sync itself share
 * one lock: a change made during a sync stays marked as pending until the sync is through, so the
 * answer the sync got earlier cannot overwrite it.
 */
class ServerSync(
    private val db: OnritsuDatabase,
    private val api: OnritsuApiClient,
    private val offline: OfflineStore,
    private val playlistEdits: PlaylistEdits,
    private val onMessage: (String) -> Unit,
) {
    private val dao = db.dao()
    private val lock = Mutex()

    /** Counts the sessions, so nothing that was started in one is finished in the next. */
    private val session = AtomicInteger()

    @Volatile
    private var running: Job? = null

    data class Outcome(
        val trackCount: Int,
        /** Libraries this user cannot change. */
        val readOnlyLibraries: Set<String>,
        /** Those that belong to this user, also while their disk is not there. */
        val ownLibraries: List<LibraryRecordDto>,
    )

    /**
     * Runs [change], which signs in or out, while nothing else talks to the server. What is under way
     * is stopped, or its answers would be stored for the next account.
     */
    suspend fun <T> changeSession(change: suspend () -> T): T {
        session.incrementAndGet()
        running?.cancel()
        return lock.withLock { change() }
    }

    private suspend fun <T> inSession(block: suspend () -> T): T {
        val mine = session.get()
        return lock.withLock {
            try {
                coroutineScope {
                    val work = async(start = CoroutineStart.LAZY) { block() }
                    running = work
                    // Checked after [running] is set, so that one of the two always notices the change.
                    if (session.get() != mine) work.cancel()
                    work.await()
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // A request that was stopped may also end with an IOException.
                throw if (session.get() == mine) e else UserMessageException("Signed out")
            } finally {
                running = null
            }
        }
    }

    suspend fun sync(): Outcome = inSession {
        api.requireCompatible()
        beforeSync { pushPlaysLocked() }
        beforeSync { pushFavoritesLocked() }
        beforeSync { pushPlaylistEditsLocked() }

        val user = api.me().user
        val libraries = api.libraries().libraries
        val unavailable = libraries.filter { !it.available }.map { it.id }.toSet()
        val tracks = fetchAllTracks()
        val favorites = resultOf { api.favoriteTrackIds() }.getOrDefault(emptyList())
        applyTracks(tracks, favorites, unavailable)

        val playlists = api.playlists().playlists
        val details = playlists.mapNotNull { p -> resultOf { api.getPlaylist(p.id) }.getOrNull() }
        applyPlaylists(playlists, details)
        Outcome(
            trackCount = tracks.size,
            readOnlyLibraries = libraries.filter { !it.canWrite }.map { it.id }.toSet(),
            // An admin can also manage what somebody else shares.
            ownLibraries = libraries.filter { it.canManage && it.canWrite && (it.ownerUserId == null || it.ownerUserId == user.id) },
        )
    }

    // Started in the background, so the user may have signed out by now.

    suspend fun pushPlays() = inSession { if (api.isConfigured()) pushPlaysLocked() }

    suspend fun pushFavorites() = inSession { if (api.isConfigured()) pushFavoritesLocked() }

    suspend fun pushPlaylistEdits() = inSession { if (api.isConfigured()) pushPlaylistEditsLocked() }

    suspend fun pushTagEdits() = inSession { if (api.isConfigured()) pushTagEditsLocked() }

    /** Takes over the server's answer to a tag edit. Returns false when the track is gone. */
    suspend fun applyEditedTrack(dto: RemoteTrackDto): Boolean = inSession { applyEditedTrackLocked(dto) }

    private suspend fun applyEditedTrackLocked(dto: RemoteTrackDto): Boolean {
        val fields = dto.toUpdate()
        val row = dao.getTrackById(fields.id) ?: return false
        dao.updateRemoteTracks(listOf(fields))
        // Only the tags changed, so the saved audio is still good.
        dao.setOfflineServerSize(fields.id, fields.fileSize)
        dao.deleteCachedLyrics(fields.id)
        if (row.coverPath != null && row.coverHash != fields.coverHash) {
            dao.setCoverPath(fields.id, null)
            offline.deleteCover(row.coverPath)
        }
        return true
    }

    /** What the server refuses stays pending and must not keep everything else from syncing. */
    private suspend fun beforeSync(push: suspend () -> Unit) {
        try {
            push()
        } catch (e: ApiHttpException) {
            if (e.statusCode == 401) throw e
        }
    }

    private suspend fun fetchAllTracks(): List<RemoteTrackDto> {
        val all = LinkedHashMap<String, RemoteTrackDto>()
        var offset = 0
        while (true) {
            val page = api.tracks(limit = PAGE_SIZE, offset = offset).tracks
            page.forEach { all[it.id] = it }
            if (page.size < PAGE_SIZE) break
            offset += page.size
        }
        return all.values.toList()
    }

    private suspend fun applyTracks(
        dtos: List<RemoteTrackDto>,
        favoritesNewestFirst: List<String>,
        unavailableLibraries: Set<String>,
    ) {
        val gone = findRemovedTracks(dtos, unavailableLibraries)
        val removed = ArrayList<TrackEntity>()
        val lostCovers = ArrayList<String>()
        db.withTransaction {
            val existing = dao.getTracksBySourceWithMissing("remote").associateBy { it.id }
            val unsyncedPlays = dao.getUnsyncedPlayedRemoteIds().groupingBy { it }.eachCount()
            val favoriteTimes = FavoriteOrder.assignTimes(
                serverOrder = favoritesNewestFirst.map { "$REMOTE_ID_PREFIX$it" },
                favorites = dtos.filter { it.isFavorite }.map { "$REMOTE_ID_PREFIX${it.id}" },
                known = existing.values.filter { it.isFavorite }.associate { it.id to it.favoritedAt },
                nowMs = System.currentTimeMillis(),
            )

            val inserts = ArrayList<TrackEntity>()
            val updates = ArrayList<RemoteTrackUpdate>()
            for (dto in dtos) {
                val fields = dto.toUpdate()
                val plays = dto.playCount + (unsyncedPlays[dto.id] ?: 0)
                val favoritedAt = favoriteTimes[fields.id] ?: 0L
                val row = existing[fields.id]
                if (row == null) {
                    inserts += newTrack(fields, dto.isFavorite, favoritedAt, plays)
                    continue
                }
                if (row.serverFields() != fields) updates += fields
                if (row.playCount != plays) dao.setPlayCount(row.id, plays)
                if (!row.pendingFavoriteSync && (row.isFavorite != dto.isFavorite || row.favoritedAt != favoritedAt)) {
                    dao.setFavoriteFromServer(row.id, dto.isFavorite, favoritedAt)
                }
                if (!row.offlinePath.isNullOrBlank() && !File(row.offlinePath).isFile) {
                    dao.setOfflineFile(row.id, null, null)
                }
                if (!dto.hasCover && row.coverPath != null) {
                    dao.setCoverPath(row.id, null)
                    lostCovers += row.coverPath
                }
            }
            if (inserts.isNotEmpty()) dao.insertTracks(inserts)
            if (updates.isNotEmpty()) dao.updateRemoteTracks(updates)
            gone.mapNotNullTo(removed) { existing[it] }
            removed.map { it.id }.chunked(MAX_SQL_IDS).forEach { dao.deleteTracksByIds(it) }
        }
        // Files go last: a failed transaction must not leave rows without their files.
        removed.forEach { offline.deleteFiles(it) }
        lostCovers.forEach { offline.deleteCover(it) }
    }

    /**
     * A listing read page by page can skip a track when the library changes meanwhile, so tracks
     * that were saved on this device are only given up after the server confirms they are gone.
     */
    private suspend fun findRemovedTracks(
        dtos: List<RemoteTrackDto>,
        unavailableLibraries: Set<String>,
    ): List<String> {
        val listed = dtos.mapTo(HashSet()) { it.id }
        var isReachable = true
        return dao.getTracksBySourceWithMissing("remote").filter { row ->
            val remoteId = row.remoteId
            when {
                remoteId == null -> true
                remoteId in listed || row.libraryId in unavailableLibraries -> false
                row.offlinePath.isNullOrBlank() -> true
                else -> isReachable && resultOf { !api.trackExists(remoteId) }
                    .onFailure { if (it.isTransient()) isReachable = false }
                    .getOrDefault(false)
            }
        }.map { it.id }
    }

    private fun newTrack(fields: RemoteTrackUpdate, favorite: Boolean, favoritedAt: Long, plays: Int) = TrackEntity(
        id = fields.id,
        source = "remote",
        remoteId = fields.remoteId,
        libraryId = fields.libraryId,
        relPath = fields.relPath,
        format = fields.format,
        durationMs = fields.durationMs,
        bitrateKbps = fields.bitrateKbps,
        title = fields.title,
        artist = fields.artist,
        albumArtist = fields.albumArtist,
        album = fields.album,
        trackNumber = fields.trackNumber,
        discNumber = fields.discNumber,
        year = fields.year,
        genre = fields.genre,
        hasCover = fields.hasCover,
        coverHash = fields.coverHash,
        publicCoverUrl = fields.publicCoverUrl,
        replayGainDb = fields.replayGainDb,
        isFavorite = favorite,
        favoritedAt = favoritedAt,
        playCount = plays,
        fileSize = fields.fileSize,
        createdAt = fields.createdAt,
        updatedAt = System.currentTimeMillis() / 1000L,
    )

    /** Playlists with changes that have not reached the server yet are left alone. */
    private suspend fun applyPlaylists(
        remote: List<RemotePlaylistDto>,
        details: List<PlaylistDetailDto>,
    ) = db.withTransaction {
        val edits = dao.getPlaylistEdits()
        val pending = edits.map { it.playlistId }.toSet()
        val deleted = edits.filter { it.kind == PlaylistEditKind.DELETE }.mapNotNull { it.remoteId }.toSet()
        val existing = dao.getPlaylists().filter { it.source == "remote" }
        val byRemoteId = existing.filter { it.remoteId != null }.associateBy { it.remoteId }
        val detailById = details.associateBy { it.playlist.id }
        // Shown behind the others until the order of all is known below.
        var last = dao.getPlaylists().maxOfOrNull { it.sortOrder } ?: -1
        val ids = mutableListOf<String>()

        for (p in remote) {
            if (p.id in deleted) continue
            val id = byRemoteId[p.id]?.id ?: "remote_pl_${p.id}"
            ids += id
            if (id in pending) continue
            val row = PlaylistEntity(
                id = id,
                source = "remote",
                remoteId = p.id,
                name = p.name,
                sortOrder = byRemoteId[p.id]?.sortOrder ?: ++last,
                updatedAt = p.updatedAt,
            )
            if (byRemoteId[p.id] != row) dao.upsertPlaylist(row)
            val detail = detailById[p.id] ?: continue
            val current = dao.getPlaylistEntries(id)
            // On-device songs exist only in the local copy of the playlist.
            val order = mergePlaylistOrder(
                current = current.map { it.trackId },
                incoming = detail.tracks.map { "$REMOTE_ID_PREFIX${it.id}" },
                isKept = { !it.startsWith(REMOTE_ID_PREFIX) },
            )
            playlistEdits.replaceEntries(id, current, order)
        }

        val listed = remote.mapTo(HashSet()) { it.id }
        for (playlist in existing) {
            if (playlist.remoteId == null || playlist.remoteId in listed || playlist.id in pending) continue
            dao.clearPlaylistTracks(playlist.id)
            dao.deletePlaylist(playlist.id)
        }
        // Playlists of this device keep their place between those of the server.
        if (edits.none { it.kind == PlaylistEditKind.ORDER }) {
            playlistEdits.saveOrder(mergePlaylistOrder(dao.getPlaylists().map { it.id }, ids) { true })
        }
    }

    private suspend fun pushPlaysLocked() {
        while (true) {
            val pending = dao.getUnsyncedRemotePlays()
            if (pending.isEmpty()) return
            api.recordPlays(
                pending.map { ev ->
                    PlayEventUploadDto(
                        id = ev.id,
                        trackId = ev.remoteTrackId!!,
                        startedAt = ev.startedAt,
                        listenedMs = ev.listenedMs,
                        durationMs = ev.durationMs,
                        completed = ev.completed,
                        skipped = ev.skipped,
                        source = "android",
                    )
                },
            )
            dao.markPlaysSynced(pending.map { it.id })
        }
    }

    private suspend fun pushFavoritesLocked() {
        for (track in dao.getPendingFavoriteTracks()) {
            val remoteId = track.remoteId ?: continue
            try {
                api.setFavorite(remoteId, track.isFavorite)
            } catch (e: ApiHttpException) {
                if (e.isTransient()) throw e
                // The server refuses this one for good, the next sync brings its own state back.
                onMessage("${track.title}: ${e.readableMessage()}")
            }
            dao.clearPendingFavoriteSync(track.id, track.isFavorite)
        }
    }

    /** Edits of songs on this phone from the time before the server's copy was known. */
    private suspend fun pushTagEditsLocked() {
        for (song in dao.getUnsentTagEdits()) {
            val twin = dao.getTrackById(song.twinId ?: continue) ?: continue
            val merged = song.editedFrom?.let { mergeTags(it, song.tags, twin.tags) } ?: twin.tags
            if (merged != twin.tags) {
                try {
                    applyEditedTrackLocked(api.patchTrack(twin.remoteId ?: continue, MusicRepository.tagPatch(twin, merged)))
                } catch (e: ApiHttpException) {
                    if (e.isTransient()) throw e
                    // The library is not there right now.
                    if (e.statusCode == 409) continue
                    onMessage("${song.title}: ${e.readableMessage()}")
                }
            }
            dao.setTagsBefore(song.id, null)
        }
    }

    private suspend fun pushPlaylistEditsLocked() {
        while (true) {
            val edit = dao.getNextPlaylistEdit() ?: return
            val error = resultOf { sendPlaylistEdit(edit) }.exceptionOrNull()
            if (error == null) {
                dao.deletePlaylistEdit(edit.id)
                continue
            }
            val stuck = error is ApiHttpException && error.statusCode >= 500 && edit.attempts >= MAX_SERVER_ERRORS
            if (error.isTransient() && !stuck) {
                dao.addPlaylistEditAttempt(edit.id)
                throw error
            }
            dropPlaylistEdit(edit, error)
        }
    }

    private suspend fun sendPlaylistEdit(edit: PendingPlaylistEditEntity) {
        if (edit.kind == PlaylistEditKind.DELETE) {
            edit.remoteId?.let { deleteOnServer(it) }
            return
        }
        if (edit.kind == PlaylistEditKind.ORDER) {
            api.reorderPlaylists(dao.getPlaylists().mapNotNull { it.remoteId })
            return
        }
        val playlist = dao.getPlaylistById(edit.playlistId) ?: return
        if (edit.kind == PlaylistEditKind.CREATE) {
            createOnServer(edit, playlist)
            return
        }
        val remoteId = playlist.remoteId ?: return
        val trackIds = edit.trackIds.split(',').filter { it.isNotEmpty() }
        when (edit.kind) {
            PlaylistEditKind.RENAME -> api.renamePlaylist(remoteId, edit.name.orEmpty())
            PlaylistEditKind.ADD -> api.appendPlaylistTracks(remoteId, trackIds)
            PlaylistEditKind.REMOVE -> api.removePlaylistTracks(remoteId, trackIds)
            PlaylistEditKind.REORDER -> reorderOnServer(remoteId, trackIds)
        }
    }

    /**
     * The server takes a list as the whole playlist, so an old order must not undo what another
     * device added or removed since.
     */
    private suspend fun reorderOnServer(remoteId: String, wanted: List<String>) {
        val present = api.getPlaylist(remoteId).tracks.map { it.id }
        val known = present.toHashSet()
        val order = mergePlaylistOrder(present, wanted.filter { it in known }) { true }
        if (order != present) api.replacePlaylistTracks(remoteId, order)
    }

    private suspend fun createOnServer(edit: PendingPlaylistEditEntity, playlist: PlaylistEntity) {
        val name = edit.name ?: playlist.name
        // An earlier attempt may have arrived although its answer got lost.
        val earlier = if (edit.attempts > 0) {
            val known = dao.getPlaylists().mapNotNull { it.remoteId }.toSet()
            api.playlists().playlists.firstOrNull { it.name == name && it.trackCount == 0 && it.id !in known }
        } else {
            null
        }
        val remoteId = earlier?.id ?: api.createPlaylist(name).id
        if (dao.setPlaylistRemoteId(playlist.id, remoteId) == 0) deleteOnServer(remoteId)
    }

    private suspend fun deleteOnServer(remoteId: String) {
        try {
            api.deletePlaylist(remoteId)
        } catch (e: ApiHttpException) {
            if (e.statusCode != 404) throw e
        }
    }

    private suspend fun dropPlaylistEdit(edit: PendingPlaylistEditEntity, error: Throwable) {
        val name = dao.getPlaylistById(edit.playlistId)?.name ?: edit.name ?: "Playlists"
        val playlistGone = error is ApiHttpException && error.statusCode == 404
        when {
            edit.kind == PlaylistEditKind.CREATE -> {
                dao.deletePlaylistEditsOf(edit.playlistId)
                dao.makePlaylistLocal(edit.playlistId)
            }
            playlistGone -> dao.deletePlaylistEditsOf(edit.playlistId)
            else -> dao.deletePlaylistEdit(edit.id)
        }
        onMessage("$name: ${error.readableMessage()}")
    }

    private companion object {
        const val PAGE_SIZE = 1000
        const val MAX_SERVER_ERRORS = 5
    }
}
