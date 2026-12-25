package app.onritsu.android.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        TrackEntity::class,
        PlaylistEntity::class,
        PlaylistTrackEntity::class,
        PlayEventEntity::class,
        PendingPlaylistEditEntity::class,
        LyricsCacheEntity::class,
        CoverCacheEntity::class,
    ],
    version = 6,
    exportSchema = false,
)
abstract class OnritsuDatabase : RoomDatabase() {
    abstract fun dao(): OnritsuDao

    companion object {
        @Volatile
        private var INSTANCE: OnritsuDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE tracks ADD COLUMN pendingFavoriteSync INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN coverHash TEXT")
                db.execSQL("ALTER TABLE tracks ADD COLUMN fileSize INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN fileModifiedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN offlineServerSize INTEGER")
                db.execSQL("ALTER TABLE tracks ADD COLUMN favoritedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN missingSince INTEGER")
                db.execSQL("ALTER TABLE tracks ADD COLUMN lyricsUri TEXT")
                db.execSQL("ALTER TABLE tracks ADD COLUMN loudnessFailures INTEGER NOT NULL DEFAULT 0")
                // Favorites were ordered by updatedAt so far.
                db.execSQL("UPDATE tracks SET favoritedAt = updatedAt * 1000 WHERE isFavorite = 1")
                // Skipped plays no longer count.
                db.execSQL(
                    "UPDATE tracks SET playCount = (SELECT COUNT(*) FROM play_events e " +
                        "WHERE e.trackId = tracks.id AND e.skipped = 0) WHERE source = 'local'",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_playlist_edits` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `playlistId` TEXT NOT NULL, " +
                        "`remoteId` TEXT, `kind` TEXT NOT NULL, `name` TEXT, `trackIds` TEXT NOT NULL, " +
                        "`attempts` INTEGER NOT NULL)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pending_playlist_edits_playlistId` " +
                        "ON `pending_playlist_edits` (`playlistId`)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `lyrics_cache` (`trackId` TEXT NOT NULL, " +
                        "`source` TEXT NOT NULL, `found` INTEGER NOT NULL, `instrumental` INTEGER NOT NULL, " +
                        "`syncedJson` TEXT, `plain` TEXT, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`trackId`))",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN publicCoverUrl TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cover_cache` (`key` TEXT NOT NULL, `url` TEXT, " +
                        "`fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))",
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN twinId TEXT")
                db.execSQL("ALTER TABLE tracks ADD COLUMN twinKey TEXT")
                // Android names the folder when a file has no album, so these are read once more.
                db.execSQL(
                    "UPDATE tracks SET fileModifiedAt = 0 WHERE source = 'local' AND " +
                        "localUri LIKE 'content://media/%' AND instr('/' || relPath, '/' || album || '/') > 0",
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN lastTwinId TEXT")
                db.execSQL("ALTER TABLE tracks ADD COLUMN tagsBefore TEXT")
            }
        }

        fun get(context: Context): OnritsuDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    OnritsuDatabase::class.java,
                    "onritsu_android.db",
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
