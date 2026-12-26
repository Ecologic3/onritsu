package app.onritsu.android.player

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.service.media.MediaBrowserService
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaButtonReceiver
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.onritsu.android.MainActivity
import app.onritsu.android.OnritsuApp
import app.onritsu.android.R
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Hosts the player and its session. Media3 posts the notification and moves the service to the
 * foreground once a controller has connected, see [PlaybackManager].
 *
 * Only builds with Android Auto tell the system that there is a library to browse.
 */
@OptIn(UnstableApi::class)
class OnritsuPlaybackService : MediaLibraryService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private val leaveForeground = Runnable {
        val player = mediaSession?.player ?: return@Runnable
        // Playback never started, or Media3 would have taken the foreground state over.
        if (player.mediaItemCount == 0 || (player.playbackState == Player.STATE_IDLE && !player.playWhenReady)) {
            end()
        } else {
            // Refused, during a call for example. Brings back Media3's own notification with its buttons.
            triggerNotificationUpdate()
        }
    }
    private var mediaSession: MediaLibrarySession? = null
    private lateinit var mediaSources: MediaSource.Factory

    /** Shared, so that one player gives up the audio focus before the other one asks for it. */
    private val playbackThread by lazy { HandlerThread("playback", Process.THREAD_PRIORITY_AUDIO).apply { start() } }
    internal val sessionCallback: MediaLibrarySession.Callback = SessionCallback()
    private val library by lazy { CarLibrary(this, (application as OnritsuApp).repository) }

    /** Only in the notification's intent, which other apps cannot read. Kept, as the notification can outlive the process. */
    private val closeToken by lazy {
        val sp = getSharedPreferences("onritsu_notification", Context.MODE_PRIVATE)
        sp.getString(EXTRA_TOKEN, null)
            ?: UUID.randomUUID().toString().also { sp.edit().putString(EXTRA_TOKEN, it).apply() }
    }

    private val playbackManager: PlaybackManager
        get() = (application as OnritsuApp).playbackManager

    override fun onCreate() {
        super.onCreate()
        // Left behind by a process that was killed: its session is gone. For Android the service that
        // it starts again is still in the foreground, and such a notification cannot be cancelled.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        cancelNotification()
        val app = application as OnritsuApp
        val okHttpFactory = OkHttpDataSource.Factory(app.repository.api.httpClient)
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)

        // Without it, raw AAC files and MP3s without a seek table cannot be seeked.
        val extractorsFactory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        mediaSources = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
        val player = newPlayer()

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

        val closeButton = CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setCustomIconResId(R.drawable.ic_close)
            .setDisplayName(getString(R.string.close_player))
            .setSessionCommand(CLOSE)
            .build()
        setMediaNotificationProvider(OngoingNotificationProvider(NotificationProvider(this)))

        mediaSession = MediaLibrarySession.Builder(this, sessionPlayer(player), sessionCallback)
            .setMediaButtonPreferences(listOf(closeButton))
            .setSessionActivity(activityIntent)
            .setBitmapLoader(CacheBitmapLoader(artworkLoader))
            .build()

        setListener(
            object : Listener {
                override fun onForegroundServiceStartNotAllowedException() = playbackManager.onForegroundDenied()
            },
        )
        playbackManager.bindService(this, player)
        // The app shows them itself, a car only knows the session.
        scope.launch {
            playbackManager.errors.collect { mediaSession?.sendError(SessionError(SessionError.ERROR_IO, it)) }
        }
    }

    /** One plays, a second one is needed for crossfades. */
    internal fun newPlayer(): ExoPlayer = ExoPlayer.Builder(this)
        .setMediaSourceFactory(mediaSources)
        .setPlaybackLooper(playbackThread.looper)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build()
        .apply { setInCharge(true) }

    /** Makes the notification, headsets and everything else outside the app follow [player]. */
    internal fun show(player: ExoPlayer) {
        mediaSession?.player = sessionPlayer(player)
    }

    /** Runs enterForeground for every play command of a controller, and not for pause as the session callback does. */
    private fun sessionPlayer(player: ExoPlayer) = object : ForwardingPlayer(player) {
        override fun play() {
            if (!playWhenReady) enterForeground()
            super.play()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Any app can start this service, and Media3 would run its command with the rights of the notification.
        val result = super.onStartCommand(intent?.takeIf { it.action != MEDIA3_CUSTOM_ACTION }, flags, startId)
        if (intent?.action == ACTION_CLOSE && intent.getStringExtra(EXTRA_TOKEN) == closeToken) closePlayer()
        // Android was promised a foreground service, whatever the button turns out to do.
        if (isPlayButton(intent) && mediaSession?.player?.playWhenReady == false) {
            enterForeground()
            if (!playbackManager.canResume) end()
        }
        return result
    }

    private fun isPlayButton(intent: Intent?): Boolean {
        val key = intent?.let { IntentCompat.getParcelableExtra(it, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) }
        return key?.action == KeyEvent.ACTION_DOWN && key.keyCode in PLAY_KEYS
    }

    /** Waits for the saved queue, which would come back after the player was closed otherwise. */
    private fun closePlayer() {
        scope.launch {
            playbackManager.awaitRestored()
            playbackManager.clearQueue()
        }
    }

    /** Plays the saved queue. Another press while it is loading changes nothing. */
    private fun resume() {
        scope.launch {
            playbackManager.awaitRestored()
            if (!playbackManager.state.value.isPlaying) playbackManager.togglePlayPause()
        }
    }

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

    /** Takes the notification away and stops the service. */
    internal fun end() {
        handler.removeCallbacks(leaveForeground)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        cancelNotification()
        stopSelf()
    }

    private fun cancelNotification() =
        getSystemService(NotificationManager::class.java).cancel(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID)

    override fun onDestroy() {
        handler.removeCallbacks(leaveForeground)
        scope.cancel()
        playbackManager.unbindService()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        // After what the players still have to do on it.
        playbackThread.quitSafely()
        super.onDestroy()
        // Nobody can swipe it away, so it must not outlive the service.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        cancelNotification()
    }

    /** Only Close player takes the notification away. Media3 lets it be swiped away while paused. */
    private inner class OngoingNotificationProvider(
        private val provider: MediaNotification.Provider,
    ) : MediaNotification.Provider by provider {
        override fun createNotification(
            mediaSession: MediaSession,
            mediaButtonPreferences: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            onNotificationChangedCallback: MediaNotification.Provider.Callback,
        ): MediaNotification {
            // Covers arrive later, maybe after the service has ended.
            val onChanged = MediaNotification.Provider.Callback {
                if (this@OnritsuPlaybackService.mediaSession != null) {
                    onNotificationChangedCallback.onNotificationChanged(ongoing(it))
                }
            }
            val actions = CloseActionFactory(actionFactory)
            return ongoing(provider.createNotification(mediaSession, mediaButtonPreferences, actions, onChanged))
        }

        private fun ongoing(notification: MediaNotification) = notification.apply {
            this.notification.flags = this.notification.flags or Notification.FLAG_ONGOING_EVENT
        }
    }

    /** Media3's own intent for Close does nothing in a new process, as no controller is connected yet. */
    private inner class CloseActionFactory(
        private val factory: MediaNotification.ActionFactory,
    ) : MediaNotification.ActionFactory by factory {
        override fun createCustomActionFromCustomCommandButton(
            mediaSession: MediaSession,
            customCommandButton: CommandButton,
        ): NotificationCompat.Action {
            if (customCommandButton.sessionCommand != CLOSE) {
                return factory.createCustomActionFromCustomCommandButton(mediaSession, customCommandButton)
            }
            val service = this@OnritsuPlaybackService
            val intent = PendingIntent.getService(
                service,
                0,
                Intent(ACTION_CLOSE).setClass(service, OnritsuPlaybackService::class.java).putExtra(EXTRA_TOKEN, closeToken),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val icon = IconCompat.createWithResource(service, customCommandButton.iconResId)
            return NotificationCompat.Action(icon, customCommandButton.displayName, intent)
        }

        // Has a default in Java, which "by" does not pass on.
        override fun createNotificationDismissalIntent(mediaSession: MediaSession): PendingIntent =
            factory.createNotificationDismissalIntent(mediaSession)
    }

    /** The result of [block], which can take a while, for Media3. */
    private fun <T> answer(block: suspend () -> T): ListenableFuture<T> {
        val result = SettableFuture.create<T>()
        scope.launch {
            try {
                result.set(block())
            } catch (e: Exception) {
                result.setException(e)
            }
        }.invokeOnCompletion { result.cancel(false) }
        return result
    }

    private inner class SessionCallback : MediaLibrarySession.Callback {
        /** The lists that cars show, followed for changes. */
        private val followed = mutableMapOf<Pair<MediaSession.ControllerInfo, String>, Job>()

        /** What a car got when it last asked for a list. Not there once the car was told of a change. */
        private val given = mutableMapOf<Pair<MediaSession.ControllerInfo, String>, List<MediaItem>>()
        private val giving = Mutex()

        /**
         * Without the timeline command here Media3 does not mirror the whole queue to the platform
         * session. It would do so on the main thread for every track change, which takes a visible
         * pause with thousands of tracks.
         */
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val isCar = session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)
            val isNotification = session.isMediaNotificationController(controller)
            // With a library the system would offer to go on after the player was closed. Media3 gives
            // its interface the rights of the notification.
            val isForResumption = controller.connectionHints.getBoolean(MediaBrowserService.BrowserRoot.EXTRA_RECENT)
            val canBrowse = isCar || (controller.isTrusted && !isNotification && !isForResumption)
            val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            val commands = when {
                canBrowse -> MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                controller.isTrusted -> MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                else -> MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_SESSION_COMMANDS
            }
            if (isCar || controller.isTrusted) {
                result.setAvailableSessionCommands(commands.buildUpon().add(CLOSE).build())
                result.setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
            } else {
                result.setAvailableSessionCommands(commands)
            }
            if (canBrowse) CoverProvider.openTo(this@OnritsuPlaybackService, controller.packageName)
            if (isNotification) {
                result.setAvailablePlayerCommands(
                    MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .remove(Player.COMMAND_GET_TIMELINE)
                        .build(),
                )
            }
            return result.build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand != CLOSE) return super.onCustomCommand(session, controller, customCommand, args)
            closePlayer()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** A choice is on its way to [onSetMediaItems]. Play comes right behind it, before there are any songs. */
        private var isChoosing = false

        /** When a button started the saved queue. */
        private var resumedAtMs: Long? = null

        /** Media3 makes "next" out of two presses, which an empty player cannot do. */
        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            if (!isPlayButton(intent)) return false
            val now = SystemClock.elapsedRealtime()
            // The queue may be playing before the second press of a double press, which would pause it.
            if (resumedAtMs?.let { now - it < ViewConfiguration.getDoubleTapTimeout() } == true) return true
            if (session.player.mediaItemCount > 0 || !playbackManager.canResume) return false
            resumedAtMs = now
            resume()
            return true
        }

        @Deprecated("Media3 offers no other hook that can refuse a controller's command")
        override fun onPlayerCommandRequest(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            playerCommand: Int,
        ): Int = when (playerCommand) {
            // PlaybackManager owns the queue. Others only choose what to play, see onSetMediaItems.
            Player.COMMAND_CHANGE_MEDIA_ITEMS -> SessionError.ERROR_PERMISSION_DENIED
            Player.COMMAND_PLAY_PAUSE ->
                if (playbackManager.canResume || isChoosing) SessionResult.RESULT_SUCCESS else SessionError.ERROR_INVALID_STATE
            Player.COMMAND_SET_MEDIA_ITEM -> {
                isChoosing = true
                SessionResult.RESULT_SUCCESS
            }
            // Sent when the notification is swiped away or the system's media controls are hidden.
            // Media3 would show them again with the next change of an idle player.
            Player.COMMAND_STOP -> {
                playbackManager.stop()
                SessionResult.RESULT_SUCCESS
            }
            else -> SessionResult.RESULT_SUCCESS
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (isForPlayback) enterForeground()
            return answer { checkNotNull(playbackManager.resumptionItems()) { "Nothing to resume" } }
        }

        /** A song was chosen in the car, or asked for. */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = answer {
            try {
                val item = mediaItems.first()
                val items = if (item.requestMetadata.searchQuery?.isBlank() == true && playbackManager.canResume) {
                    playbackManager.resumptionItems()
                } else {
                    val songs = library.songsFor(item)
                    if (songs == null) mediaSession.sendError(controller, SessionError(SessionError.ERROR_BAD_VALUE, "No matches"))
                    songs?.let { playbackManager.itemsFor(it) }
                }
                checkNotNull(items) { "Nothing to play" }
            } finally {
                isChoosing = false
            }
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(library.root, params))

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = answer {
            library.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = answer {
            val items = giving.withLock {
                library.children(parentId).first().also { given[browser to parentId] = it.orEmpty() }
            }
            pageOf(items, page, pageSize, params)
        }

        override fun onSubscribe(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            val key = browser to parentId
            followed.remove(key)?.cancel()
            followed[key] = scope.launch {
                // Cars ask for a list and follow it at the same time. Without the wait they would often load it twice.
                giving.withLock {}
                library.children(parentId).map { it.orEmpty() }.distinctUntilChanged().collect {
                    if (given[key] != it) {
                        given.remove(key)
                        session.notifyChildrenChanged(browser, parentId, it.size, params)
                    }
                }
            }
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onUnsubscribe(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
        ): ListenableFuture<LibraryResult<Void>> {
            followed.remove(browser to parentId)?.cancel()
            given.remove(browser to parentId)
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            followed.keys.filter { it.first == controller }.forEach { followed.remove(it)?.cancel() }
            given.keys.removeAll { it.first == controller }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            scope.launch { session.notifySearchResultChanged(browser, query, library.search(query).size, params) }
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = answer {
            pageOf(library.search(query), page, pageSize, params)
        }

        private fun pageOf(
            items: List<MediaItem>?,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): LibraryResult<ImmutableList<MediaItem>> {
            if (items == null) return LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            val from = (page.toLong() * pageSize).coerceAtMost(items.size.toLong()).toInt()
            return LibraryResult.ofItemList(items.drop(from).take(pageSize), params)
        }
    }

    companion object {
        private const val FOREGROUND_GRACE_MS = 15_000L
        private const val MEDIA3_CUSTOM_ACTION = "androidx.media3.session.CUSTOM_NOTIFICATION_ACTION"
        private const val ACTION_CLOSE = "app.onritsu.android.CLOSE"
        private const val EXTRA_TOKEN = "closeToken"
        private val PLAY_KEYS =
            setOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)
        private val CLOSE = SessionCommand(ACTION_CLOSE, Bundle.EMPTY)
    }
}

/** Keeps Next in its place on the last song. Close player would move there, under the finger. */
@OptIn(UnstableApi::class)
private class NotificationProvider(context: Context) : DefaultMediaNotificationProvider(context) {
    override fun getMediaButtons(
        session: MediaSession,
        playerCommands: Player.Commands,
        mediaButtonPreferences: ImmutableList<CommandButton>,
        showPauseButton: Boolean,
    ): ImmutableList<CommandButton> = super.getMediaButtons(
        session,
        playerCommands.buildUpon().add(Player.COMMAND_SEEK_TO_NEXT).build(),
        mediaButtonPreferences,
        showPauseButton,
    )
}

/** Starts playback for a headset button while the service is not running. */
@OptIn(UnstableApi::class)
class PlaybackButtonReceiver : MediaButtonReceiver() {
    // A service started for a button must show a notification at once, so it needs a queue.
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean =
        PlaybackStore(context).hasQueue
}
