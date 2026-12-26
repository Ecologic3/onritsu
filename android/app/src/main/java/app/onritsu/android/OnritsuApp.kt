package app.onritsu.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import androidx.work.Configuration
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.player.PlaybackManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import java.io.File
import java.io.IOException

class OnritsuApp : Application(), ImageLoaderFactory, Configuration.Provider {
    lateinit var repository: MusicRepository
        private set
    lateinit var playbackManager: PlaybackManager
        private set
    private var visibleActivities = 0

    /** Without a few free kilobytes no database opens. */
    internal var hasRoomToStart: () -> Boolean = { cacheDir.takesData() }

    /** An update would be noticed. */
    val isInUse: Boolean
        get() = visibleActivities > 0 || playbackManager.state.value.isPlaying || repository.isTransferring

    override fun onCreate() {
        super.onCreate()
        repository = MusicRepository(this)
        playbackManager = PlaybackManager(this, repository)
        if (repository.updates != null) UpdateJobService.schedule(this)
        if (repository.hasServerWork()) KeepJobService.update(this, isOn = true)
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    visibleActivities++
                    playbackManager.onUiStarted()
                }

                override fun onActivityStopped(activity: Activity) {
                    visibleActivities--
                    playbackManager.onUiStopped()
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    /** The widgets work with it. Without a handler it ends the app when the storage is full. */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setInitializationExceptionHandler { Log.w("Onritsu", "No background work", it) }
            .build()

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient { repository.api.httpClient }
            .crossfade(true)
            .build()

    private companion object {
        const val PLENTY = 256L * 1024 * 1024
        const val NEEDED = 128 * 1024

        /** Tries it when little is left: a file system may report megabytes that it does not give to apps. */
        fun File.takesData(): Boolean {
            if (usableSpace > PLENTY) return true
            val probe = File(this, "room")
            return try {
                probe.writeBytes(ByteArray(NEEDED))
                true
            } catch (_: IOException) {
                false
            } finally {
                probe.delete()
            }
        }
    }
}
