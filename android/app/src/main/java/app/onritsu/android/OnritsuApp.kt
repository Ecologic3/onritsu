package app.onritsu.android

import android.app.Application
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
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient { repository.api.httpClient }
            .crossfade(true)
            .build()
}
