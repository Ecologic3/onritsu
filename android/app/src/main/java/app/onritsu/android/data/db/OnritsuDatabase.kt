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
    ],
    version = 2,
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

        fun get(context: Context): OnritsuDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    OnritsuDatabase::class.java,
                    "onritsu_android.db",
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
