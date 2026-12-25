package app.onritsu.android.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import app.onritsu.android.data.db.OnritsuDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Opens databases written with the released schemas. Room itself checks the migrated tables. */
class DatabaseMigrationTest : AndroidDataTest() {
    private val name = "migration-test.db"

    private fun createOldDatabase(version: Int, fill: SQLiteDatabase.() -> Unit) {
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val pending = if (version >= 2) "`pendingFavoriteSync` INTEGER NOT NULL, " else ""
            (listOf(V1_TRACKS.replace("{pending}", pending)) + V1_REST).forEach { db.execSQL(it) }
            db.version = version
            db.fill()
        }
    }

    private fun open(): OnritsuDatabase =
        Room.databaseBuilder(context, OnritsuDatabase::class.java, name)
            .addMigrations(
                OnritsuDatabase.MIGRATION_1_2,
                OnritsuDatabase.MIGRATION_2_3,
                OnritsuDatabase.MIGRATION_3_4,
                OnritsuDatabase.MIGRATION_4_5,
                OnritsuDatabase.MIGRATION_5_6,
            )
            .allowMainThreadQueries()
            .build()

    private fun SQLiteDatabase.addTrack(id: String, source: String, favorite: Int, updatedAt: Long, pending: String = "") =
        execSQL(
            "INSERT INTO tracks (id, source, remoteId, relPath, format, durationMs, title, artist, hasCover, " +
                "isFavorite, playCount, createdAt, updatedAt${if (pending.isEmpty()) "" else ", pendingFavoriteSync"}) " +
                "VALUES ('$id', '$source', NULL, '$id.mp3', 'mp3', 1000, '$id', 'Artist', 0, $favorite, 9, 1, " +
                "$updatedAt${if (pending.isEmpty()) "" else ", $pending"})",
        )

    @Test
    fun version2KeepsFavoritesPlaylistsAndHistory() = runBlocking {
        createOldDatabase(2) {
            addTrack("local_1", "local", favorite = 1, updatedAt = 10, pending = "0")
            addTrack("local_2", "local", favorite = 1, updatedAt = 20, pending = "0")
            addTrack("remote_x", "remote", favorite = 0, updatedAt = 30, pending = "1")
            execSQL("INSERT INTO playlists VALUES ('pl', 'local', NULL, 'Mix', 0, 1)")
            execSQL("INSERT INTO playlist_tracks VALUES ('pl', 'local_2', 0, 1), ('pl', 'local_1', 1, 1)")
            execSQL("INSERT INTO play_events VALUES ('e1', 'local_1', NULL, 5, 9000, 9000, 1, 0, 1)")
            execSQL("INSERT INTO play_events VALUES ('e2', 'local_1', NULL, 6, 9000, 9000, 0, 1, 1)")
        }
        val db = open()
        val dao = db.dao()
        assertEquals(listOf("local_2", "local_1"), dao.observeFavoriteTracks().first().map { it.id })
        assertEquals(listOf("local_2", "local_1"), dao.observePlaylistTracks("pl").first().map { it.id })
        assertEquals(1, dao.getTrackById("local_1")!!.playCount)
        assertEquals(9, dao.getTrackById("remote_x")!!.playCount)
        assertEquals(true, dao.getTrackById("remote_x")!!.pendingFavoriteSync)
        assertEquals(2, dao.getPlaysSince(0).size)
        assertNull(dao.getTrackById("local_1")!!.missingSince)
        assertEquals(0, dao.getPlaylistEdits().size)
        assertNull(dao.getCachedLyrics("local_1"))
        assertNull(dao.getTrackById("remote_x")!!.publicCoverUrl)
        assertNull(dao.getCachedCover("song"))
        assertNull(dao.getTrackById("local_1")!!.twinId)
        assertNull(dao.getTrackById("local_1")!!.tagsBefore)
        db.close()
    }

    @Test
    fun version1MigratesAllTheWay() = runBlocking {
        createOldDatabase(1) { addTrack("local_1", "local", favorite = 1, updatedAt = 10) }
        val db = open()
        assertEquals(10_000L, db.dao().getTrackById("local_1")!!.favoritedAt)
        db.close()
    }

    private companion object {
        const val V1_TRACKS = "CREATE TABLE `tracks` (`id` TEXT NOT NULL, `source` TEXT NOT NULL, `remoteId` TEXT, " +
            "`libraryId` TEXT, `localUri` TEXT, `offlinePath` TEXT, `relPath` TEXT NOT NULL, `format` TEXT NOT NULL, " +
            "`durationMs` INTEGER NOT NULL, `bitrateKbps` INTEGER, `title` TEXT NOT NULL, `artist` TEXT NOT NULL, " +
            "`albumArtist` TEXT, `album` TEXT, `trackNumber` INTEGER, `discNumber` INTEGER, `year` INTEGER, " +
            "`genre` TEXT, `hasCover` INTEGER NOT NULL, `coverPath` TEXT, `replayGainDb` REAL, " +
            "`isFavorite` INTEGER NOT NULL, {pending}`playCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
        val V1_REST = listOf(
            "CREATE INDEX `index_tracks_source` ON `tracks` (`source`)",
            "CREATE INDEX `index_tracks_artist` ON `tracks` (`artist`)",
            "CREATE INDEX `index_tracks_album` ON `tracks` (`album`)",
            "CREATE INDEX `index_tracks_remoteId` ON `tracks` (`remoteId`)",
            "CREATE TABLE `playlists` (`id` TEXT NOT NULL, `source` TEXT NOT NULL, `remoteId` TEXT, " +
                "`name` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            "CREATE TABLE `playlist_tracks` (`playlistId` TEXT NOT NULL, `trackId` TEXT NOT NULL, " +
                "`position` INTEGER NOT NULL, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`playlistId`, `trackId`))",
            "CREATE INDEX `index_playlist_tracks_playlistId` ON `playlist_tracks` (`playlistId`)",
            "CREATE INDEX `index_playlist_tracks_trackId` ON `playlist_tracks` (`trackId`)",
            "CREATE TABLE `play_events` (`id` TEXT NOT NULL, `trackId` TEXT NOT NULL, `remoteTrackId` TEXT, " +
                "`startedAt` INTEGER NOT NULL, `listenedMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, " +
                "`completed` INTEGER NOT NULL, `skipped` INTEGER NOT NULL, `synced` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            "CREATE INDEX `index_play_events_synced` ON `play_events` (`synced`)",
            "CREATE INDEX `index_play_events_startedAt` ON `play_events` (`startedAt`)",
            "CREATE INDEX `index_play_events_trackId` ON `play_events` (`trackId`)",
        )
    }
}
