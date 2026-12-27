package app.onritsu.android.data

import androidx.room.withTransaction
import app.onritsu.android.data.db.MAX_SQL_IDS
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PendingPlaylistEditEntity
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.PlaylistTrackEntity
import java.util.UUID

object PlaylistEditKind {
    const val CREATE = "create"
    const val RENAME = "rename"
    const val ADD = "add"
    const val REMOVE = "remove"
    const val REORDER = "reorder"
    const val DELETE = "delete"

    /** The order of the playlists themselves. Belongs to no single playlist. */
    const val ORDER = "order"
}

const val REMOTE_ID_PREFIX = "remote_"

/**
 * Takes the order of [incoming] and puts those entries of [current] that it does not contain, but
 * that [isKept] wants to keep, back behind the entry they followed before.
 */
fun mergePlaylistOrder(
    current: List<String>,
    incoming: List<String>,
    isKept: (String) -> Boolean,
): List<String> {
    val order = incoming.distinct()
    val known = order.toHashSet()
    val keptAfter = HashMap<String?, MutableList<String>>()
    var previous: String? = null
    for (id in current) {
        if (id in known) {
            previous = id
        } else if (isKept(id)) {
            keptAfter.getOrPut(previous) { mutableListOf() } += id
        }
    }
    return buildList {
        keptAfter[null]?.let { addAll(it) }
        for (id in order) {
            add(id)
            keptAfter[id]?.let { addAll(it) }
        }
    }
}

/**
 * Applies playlist changes to the local database and, for server playlists, stores them for the
 * server in the same transaction. [ServerSync] sends them, now or whenever the server is back.
 */
class PlaylistEdits(
    private val db: OnritsuDatabase,
    private val hasServer: () -> Boolean,
) {
    private val dao = db.dao()

    suspend fun create(name: String, id: String = "local_pl_${UUID.randomUUID()}"): PlaylistEntity = db.withTransaction {
        val onServer = hasServer()
        val playlist = PlaylistEntity(
            id = id,
            source = if (onServer) "remote" else "local",
            name = requirePlaylistName(name),
            sortOrder = (dao.getPlaylists().maxOfOrNull { it.sortOrder } ?: -1) + 1,
            updatedAt = nowSec(),
        )
        dao.upsertPlaylist(playlist)
        queue(playlist, PlaylistEditKind.CREATE, name = playlist.name)
        playlist
    }

    suspend fun rename(playlistId: String, name: String) = db.withTransaction {
        val playlist = requirePlaylist(playlistId)
        val clean = requirePlaylistName(name)
        dao.renamePlaylist(playlist.id, clean, nowSec())
        queue(playlist, PlaylistEditKind.RENAME, name = clean)
    }

    /** Returns how many tracks were not in the playlist before. */
    suspend fun add(playlistId: String, trackIds: List<String>): Int = db.withTransaction {
        val playlist = requirePlaylist(playlistId)
        val entries = dao.getPlaylistEntries(playlist.id)
        val present = entries.mapTo(HashSet()) { it.trackId }
        val shownAs = trackIds.chunked(MAX_SQL_IDS).flatMap { dao.getTracksByIds(it) }.associate { it.id to it.twinId }
        val added = trackIds.map { shownAs[it] ?: it }.distinct().filter { it !in present }
        if (added.isNotEmpty()) {
            val start = (entries.maxOfOrNull { it.position } ?: -1) + 1
            dao.upsertPlaylistTracks(
                added.mapIndexed { idx, id -> PlaylistTrackEntity(playlist.id, id, start + idx, nowSec()) },
            )
            queue(playlist, PlaylistEditKind.ADD, remoteTrackIds = serverIds(added))
        }
        added.size
    }

    suspend fun remove(playlistId: String, trackId: String) = db.withTransaction {
        val playlist = requirePlaylist(playlistId)
        if (dao.removeTrackFromPlaylist(playlist.id, trackId) > 0) {
            queue(playlist, PlaylistEditKind.REMOVE, remoteTrackIds = serverIds(listOf(trackId)))
        }
    }

    /** [orderedIds] is what the user sees, so entries whose file is currently missing are kept. */
    suspend fun reorder(playlistId: String, orderedIds: List<String>) = db.withTransaction {
        val playlist = requirePlaylist(playlistId)
        val entries = dao.getPlaylistEntries(playlist.id)
        val hidden = entries.map { it.trackId }.toHashSet()
        entries.map { it.trackId }.chunked(MAX_SQL_IDS).forEach { ids ->
            dao.getTracksByIds(ids).filter { it.missingSince == null }.forEach { hidden -= it.id }
        }
        val order = mergePlaylistOrder(entries.map { it.trackId }, orderedIds) { it in hidden }
        replaceEntries(playlist.id, entries, order)
        queue(playlist, PlaylistEditKind.REORDER, remoteTrackIds = serverIds(order))
    }

    /** Puts [newId] in the place of [oldId] in every playlist, because both are the same song. */
    suspend fun replaceTrack(oldId: String, newId: String) = db.withTransaction {
        for (playlistId in dao.getPlaylistsWith(oldId)) {
            val playlist = dao.getPlaylistById(playlistId) ?: continue
            val entries = dao.getPlaylistEntries(playlistId)
            val isNew = entries.none { it.trackId == newId }
            val renamed = entries.mapNotNull {
                if (it.trackId != oldId) it else it.copy(trackId = newId).takeIf { isNew }
            }
            replaceEntries(playlistId, renamed, renamed.map { it.trackId }, force = true)
            val onServer = serverIds(listOf(newId))
            if (!isNew || onServer.isEmpty()) continue
            queue(playlist, PlaylistEditKind.ADD, remoteTrackIds = onServer)
            queue(playlist, PlaylistEditKind.REORDER, remoteTrackIds = serverIds(renamed.map { it.trackId }))
        }
    }

    /** Orders the playlists. The server gets the order as it is by the time the change is sent. */
    suspend fun orderPlaylists(orderedIds: List<String>) = db.withTransaction {
        saveOrder(mergePlaylistOrder(dao.getPlaylists().map { it.id }, orderedIds) { true })
        dao.deletePlaylistEditsOfKind(PlaylistEditKind.ORDER)
        if (hasServer()) dao.insertPlaylistEdit(PendingPlaylistEditEntity(playlistId = "", kind = PlaylistEditKind.ORDER))
    }

    suspend fun saveOrder(orderedIds: List<String>) {
        val current = dao.getPlaylists().associate { it.id to it.sortOrder }
        orderedIds.forEachIndexed { idx, id -> if (current[id] != idx) dao.setPlaylistOrder(id, idx) }
    }

    suspend fun delete(playlistId: String) = db.withTransaction {
        val playlist = requirePlaylist(playlistId)
        dao.clearPlaylistTracks(playlist.id)
        dao.deletePlaylist(playlist.id)
        dao.deletePlaylistEditsOf(playlist.id)
        // Without a server id the playlist never got there, so there is nothing to delete.
        if (playlist.remoteId != null) queue(playlist, PlaylistEditKind.DELETE)
    }

    suspend fun replaceEntries(
        playlistId: String,
        current: List<PlaylistTrackEntity>,
        order: List<String>,
        force: Boolean = false,
    ) {
        if (!force && current.map { it.trackId } == order) return
        val addedAt = current.associate { it.trackId to it.addedAt }
        dao.clearPlaylistTracks(playlistId)
        if (order.isNotEmpty()) {
            dao.upsertPlaylistTracks(
                order.mapIndexed { idx, id ->
                    PlaylistTrackEntity(playlistId, id, idx, addedAt[id] ?: nowSec())
                },
            )
        }
    }

    private suspend fun queue(
        playlist: PlaylistEntity,
        kind: String,
        name: String? = null,
        remoteTrackIds: List<String>? = null,
    ) {
        if (playlist.source != "remote") return
        val last = dao.getLastPlaylistEdit(playlist.id)
        // Nothing for the server when only on-device tracks were added or removed.
        if (remoteTrackIds != null && remoteTrackIds.isEmpty() && kind != PlaylistEditKind.REORDER) return
        // A new order replaces the previous one, so dragging does not pile up requests.
        if (kind == PlaylistEditKind.REORDER && last?.kind == PlaylistEditKind.REORDER) {
            dao.deletePlaylistEdit(last.id)
        }
        dao.insertPlaylistEdit(
            PendingPlaylistEditEntity(
                playlistId = playlist.id,
                remoteId = playlist.remoteId,
                kind = kind,
                name = name,
                trackIds = remoteTrackIds.orEmpty().joinToString(","),
            ),
        )
    }

    /** On-device songs stay local entries, the server never hears of them. */
    private fun serverIds(trackIds: List<String>): List<String> =
        trackIds.filter { it.startsWith(REMOTE_ID_PREFIX) }.map { it.removePrefix(REMOTE_ID_PREFIX) }

    private suspend fun requirePlaylist(id: String): PlaylistEntity =
        dao.getPlaylistById(id) ?: throw UserMessageException("Playlist no longer exists")

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L
}

/** The limits of the server, so that no playlist stays behind on the phone. */
internal fun requirePlaylistName(name: String): String = name.trim().also {
    if (it.codePointCount(0, it.length) !in 1..120) throw UserMessageException("Playlist name must be 1 to 120 characters")
}
