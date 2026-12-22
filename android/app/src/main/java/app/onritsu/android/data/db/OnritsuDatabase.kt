package app.onritsu.android.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        TrackEntity::class,
        PlaylistEntity::class,
        PlaylistTrackEntity::class,
        PlayEventEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class OnritsuDatabase : RoomDatabase() {
    abstract fun dao(): OnritsuDao

    companion object {
        @Volatile
        private var INSTANCE: OnritsuDatabase? = null

        fun get(context: Context): OnritsuDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    OnritsuDatabase::class.java,
                    "onritsu_android.db",
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
    }
}
