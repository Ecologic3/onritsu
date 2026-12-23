package app.onritsu.android.player

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaButtonReceiver
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.onritsu.android.MainActivity
import app.onritsu.android.OnritsuApp
import app.onritsu.android.R
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Hosts the player and its session. Media3 posts the notification and moves the service to the
 * foreground once a controller has connected, see [PlaybackManager].
 *
 * It is a library service only so the system's media controls can offer to resume after a restart.
 */
@OptIn(UnstableApi::class)
class OnritsuPlaybackService : MediaLibraryService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private val leaveForeground = Runnable {
        val player = mediaSession?.player ?: return@Runnable
        // Playback never started, or Media3 would have taken the foreground state over.
        if (player.mediaItemCount == 0 || (player.playbackState == Player.STATE_IDLE && !player.playWhenReady)) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }
    private var mediaSession: MediaLibrarySession? = null

    private val playbackManager: PlaybackManager
        get() = (application as OnritsuApp).playbackManager

    override fun onCreate() {
        super.onCreate()
        val app = application as OnritsuApp
        val okHttpFactory = OkHttpDataSource.Factory(app.repository.api.httpClient)
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)

        // Without it, raw AAC files and MP3s without a seek table cannot be seeked.
        val extractorsFactory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory))
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        val activityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        // Covers from the server need the same client as the audio: it signs in and trusts the
        // same certificates.
        val artworkLoader = DataSourceBitmapLoader.Builder(this)
            .setDataSourceFactory(dataSourceFactory)
            .build()

        mediaSession = MediaLibrarySession.Builder(this, player, SessionCallback())
            .setSessionActivity(activityIntent)
            .setBitmapLoader(CacheBitmapLoader(artworkLoader))
            .build()

        setListener(
            object : Listener {
                override fun onForegroundServiceStartNotAllowedException() = playbackManager.onForegroundDenied()
            },
        )
        playbackManager.bindService(this, player)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaSession

    /**
     * Shows a plain media notification and enters the foreground before playback starts, because
     * Android 15 refuses audio focus to background apps. Media3 replaces the notification as soon
     * as the player runs. Does nothing where Android does not allow the start.
     */
    internal fun enterForeground() {
        val session = mediaSession ?: return
        // isPlaybackOngoing would not do: it stays true after Media3 has left the foreground.
        if (Build.VERSION.SDK_INT >= 29 && foregroundServiceType != ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE) return
        Util.ensureNotificationChannel(
            getSystemService(NotificationManager::class.java),
            DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID,
            getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID),
        )
        val notification = NotificationCompat.Builder(this, DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.media3_notification_small_icon)
            .setContentTitle(playbackManager.state.value.currentTrack?.title ?: getString(R.string.app_name))
            .setContentText(playbackManager.state.value.currentTrack?.artist)
            .setContentIntent(session.sessionActivity)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(session))
            .setSilent(true)
            .build()
        val started = runCatching {
            ServiceCompat.startForeground(
                this,
                DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        }.isSuccess
        if (started) {
            handler.removeCallbacks(leaveForeground)
            handler.postDelayed(leaveForeground, FOREGROUND_GRACE_MS)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(leaveForeground)
        scope.cancel()
        playbackManager.unbindService()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    private inner class SessionCallback : MediaLibrarySession.Callback {
        /**
         * Without the timeline command here Media3 does not mirror the whole queue to the platform
         * session. It would do so on the main thread for every track change, which takes a visible
         * pause with thousands of tracks.
         */
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            if (!session.isMediaNotificationController(controller)) return super.onConnect(session, controller)
            val commands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                .remove(Player.COMMAND_GET_TIMELINE)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(commands)
                .build()
        }

        @Deprecated("Media3 offers no other hook that runs before a controller's play command")
        override fun onPlayerCommandRequest(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            playerCommand: Int,
        ): Int = when (playerCommand) {
            // PlaybackManager owns the queue, other apps only control playback.
            Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS -> SessionError.ERROR_PERMISSION_DENIED
            Player.COMMAND_PLAY_PAUSE -> {
                if (!session.player.playWhenReady) enterForeground()
                SessionResult.RESULT_SUCCESS
            }
            else -> SessionResult.RESULT_SUCCESS
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            scope.launch {
                val items = playbackManager.resumptionItems(isForPlayback)
                if (items != null) result.set(items) else result.setException(IllegalStateException("Nothing to resume"))
            }
            return result
        }
    }

    companion object {
        private const val FOREGROUND_GRACE_MS = 15_000L
    }
}

/** Starts playback for a headset button while the service is not running. */
@OptIn(UnstableApi::class)
class PlaybackButtonReceiver : MediaButtonReceiver() {
    // A service started for a button must show a notification at once, so it needs a queue.
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean =
        PlaybackStore(context).hasQueue
}
