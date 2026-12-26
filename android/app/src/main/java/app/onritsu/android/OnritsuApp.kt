package app.onritsu.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.player.PlaybackManager
import coil.ImageLoader
import coil.ImageLoaderFactory

class OnritsuApp : Application(), ImageLoaderFactory {
    lateinit var repository: MusicRepository
        private set
    lateinit var playbackManager: PlaybackManager
        private set
    private var visibleActivities = 0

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

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient { repository.api.httpClient }
            .crossfade(true)
            .build()
}
