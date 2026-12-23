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

    override fun onCreate() {
        super.onCreate()
        repository = MusicRepository(this)
        playbackManager = PlaybackManager(this, repository)
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) = playbackManager.onUiStarted()
                override fun onActivityStopped(activity: Activity) = playbackManager.onUiStopped()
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
