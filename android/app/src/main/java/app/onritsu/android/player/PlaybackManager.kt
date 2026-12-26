package app.onritsu.android.player

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import app.onritsu.android.data.AudioMath
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.api.LyricsResponseDto
import app.onritsu.android.data.db.MAX_SQL_IDS
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.rpc.DiscordPresence
import app.onritsu.android.widget.OnritsuWidgetUpdater
import app.onritsu.android.widget.WidgetState
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

enum class RepeatMode { OFF, ALL, ONE }

data class PlaybackUiState(
    val queue: List<TrackEntity> = emptyList(),
    val currentIndex: Int = -1,
    /** Null when the queue was put together song by song. */
    val source: PlaySource? = null,
    val isPlaying: Boolean = false,
    /** Playback should run, but the song is still loading. Never true without [isPlaying]. */
    val isBuffering: Boolean = false,
    val shuffle: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val speed: Float = 1.0f,
    val crossfadeSecs: Int = 0,
    val evenVolume: Boolean = true,
    val eqEnabled: Boolean = false,
    val eqBands: List<EqBandInfo> = emptyList(),
    /** Whether this device has an equalizer, or null until a player was attached once. */
    val eqAvailable: Boolean? = null,
    val sleepRemainingSec: Int = 0,
    val sleepEndOfTrack: Boolean = false,
    val sleepPresetMins: Int? = null,
    val waveformPeaks: List<Float>? = null,
    val lyrics: LyricsResponseDto? = null,
    val lyricsLoading: Boolean = false,
) {
    val currentTrack: TrackEntity?
        get() = queue.getOrNull(currentIndex)
}

/** Kept apart from [PlaybackUiState] so the position tick redraws only the progress UI. */
data class PlaybackPosition(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)

/**
 * Owns the queue and drives the player that lives in [OnritsuPlaybackService].
 *
 * The service only exists while something plays or is about to: [connect] binds a
 * [MediaController], which makes Media3 create the service, register its session and post the media
 * notification. The queue itself outlives the service and the process, see [PlaybackStore].
 *
 * Everything here runs on the main thread.
 */
@OptIn(UnstableApi::class)
class PlaybackManager(
    private val context: Context,
    private val repository: MusicRepository,
) {
    private class Host(val service: OnritsuPlaybackService, val player: ExoPlayer, val crossfade: Crossfade)

    private data class NowPlaying(
        val track: TrackEntity?,
        val positionMs: Long,
        val speed: Float,
        val playing: Boolean,
        /** Makes a repeat of the same track a new report. */
        val atMs: Long = SystemClock.elapsedRealtime(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = PlaybackStore(context)
    private val effects = AudioEffectsManager(repository.prefs.eqBandLevelsMb, repository.prefs.eqEnabled)
    private val recovery = PlaybackRecovery()
    private val listenClock = ListenClock(SystemClock::elapsedRealtime)
    private val healthClock = ListenClock(SystemClock::elapsedRealtime)

    private val _state = MutableStateFlow(
        PlaybackUiState(
            shuffle = store.shuffle,
            repeatMode = store.repeatMode,
            speed = repository.prefs.playbackSpeed,
            crossfadeSecs = repository.prefs.crossfadeSecs,
            evenVolume = repository.prefs.evenVolume,
            eqEnabled = repository.prefs.eqEnabled,
        ),
    )
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private val _position = MutableStateFlow(PlaybackPosition())

    /** Position and duration of the current track. Ticks only while playing and being watched. */
    val position: StateFlow<PlaybackPosition> = _position.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Playback failures, one short line each. */
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    private var queue = PlayQueue(shuffle = store.shuffle)
    private val queueToSave = MutableStateFlow<PlayQueue?>(null)

    private val host = MutableStateFlow<Host?>(null)
    private var controller: ListenableFuture<MediaController>? = null

    /** True once the service's player holds [queue], in the same order. */
    private var isLoaded = false
    private var playWhenLoaded = false

    /** Where a stream that cannot seek yet has to go. Shown as the position until it is there. */
    private var pendingSeekMs: Long? = null
    private var isReloading = false

    /** What Even Volume makes of the current song. */
    private var songVolume = 1f
    private var visibleActivities = 0

    /** The last track of the round for which [planNextRound] has chosen. */
    private var plannedAfter: Long? = null

    /** The slot whose listening time is being counted. Outlives the service, as the play goes on later. */
    private var heardEntry: QueueEntry? = null
    private var startedAtSec = 0L

    private val audible = MutableStateFlow(false)
    private val nowPlaying = MutableStateFlow<NowPlaying?>(null)

    private var loadJob: Job? = null
    private var retryJob: Job? = null
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val retryLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "onritsu:retry")
        .apply { setReferenceCounted(false) }
    private var seekJob: Job? = null
    private var releaseJob: Job? = null
    private var rowJob: Job? = null
    private var waveformJob: Job? = null
    private var lyricsJob: Job? = null
    private var sleepJob: Job? = null
    private var detailsTrackId: String? = null

    /** The song [coverJob] looks up, and what it found. */
    private var coverTrackId: String? = null
    private var foundCover: String? = null
    private var coverJob: Job? = null

    private val player: ExoPlayer?
        get() = host.value?.player?.takeIf { isLoaded && it.mediaItemCount > 0 }

    private val restoreJob: Job = scope.launch { restoreSavedQueue() }

    init {
        scope.launch {
            queueToSave.filterNotNull().collectLatest { snapshot ->
                delay(SAVE_DELAY_MS)
                withContext(Dispatchers.IO) { store.writeQueue(snapshot) }
                store.hasQueue = snapshot.entries.isNotEmpty()
            }
        }
        scope.launch {
            combine(audible, _position.subscriptionCount.map { it > 0 }) { playing, watched -> playing to watched }
                .distinctUntilChanged()
                .collectLatest { (playing, watched) ->
                    if (watched) publishPosition()
                    while (playing && watched) {
                        delay(POSITION_TICK_MS)
                        publishPosition()
                    }
                }
        }
        scope.launch {
            audible.collectLatest { playing ->
                while (playing) {
                    delay(POSITION_SAVE_MS)
                    savePosition()
                }
            }
        }
        scope.launch {
            combine(audible, _state.map { it.crossfadeSecs > 0 }) { playing, isOn -> playing && isOn }
                .distinctUntilChanged()
                .collectLatest { while (it) delay(crossfadeWhenDue()) }
        }
        scope.launch { repository.replacedTracks.collect { replaceTracks(it) } }
        scope.launch {
            nowPlaying.filterNotNull().collect {
                repository.reportNowPlaying(it.track, it.positionMs, it.speed, it.playing)
            }
        }
        scope.launch {
            restoreJob.join()
            WidgetState.of(state, repository).collect { OnritsuWidgetUpdater.refresh(context) }
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                if (listenClock.heardMs < 1_000L) startedAtSec = nowSec()
                listenClock.start()
                healthClock.start()
            } else {
                listenClock.pause()
                healthClock.pause()
            }
            audible.value = isPlaying
            if (!isPlaying && isLoaded) {
                publishPosition()
                savePosition()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val player = player ?: return
            if (mediaItem == null || isReloading) return
            host.value?.crossfade?.end()
            val index = player.currentMediaItemIndex
            val completed = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            // The saved queue comes back with the track that was being heard, and that play goes on.
            if (completed || queue.entries.getOrNull(index)?.uid != heardEntry?.uid) {
                flushPlay(completed = completed, skipped = !completed)
            }
            arriveAt(player, index)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val player = player ?: return
            when (playbackState) {
                Player.STATE_READY -> {
                    // A stream that cannot seek yet starts at 0:00, wherever it was told to start.
                    val wantedMs = _position.value.positionMs
                    if (mustWaitToSeek(player) && player.currentPosition < wantedMs - RESTART_THRESHOLD_MS) {
                        seekWhenEncoded(player, wantedMs)
                    }
                    publishPosition()
                }
                Player.STATE_ENDED -> {
                    flushPlay(completed = true, skipped = false)
                    // Back to the start, paused, so Play works from the app, headset and notification.
                    player.pause()
                    player.seekTo(0, 0L)
                }
                else -> Unit
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) return
            flushPlay(completed = true, skipped = false)
            setSleepTimer(null)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val player = player ?: return
            // A live transcode that lost its connection is loaded again from 0:00.
            if (reason == Player.DISCONTINUITY_REASON_INTERNAL && mustWaitToSeek(player) &&
                newPosition.positionMs < oldPosition.positionMs - RESTART_THRESHOLD_MS
            ) {
                seekWhenEncoded(player, pendingSeekMs ?: oldPosition.positionMs)
            }
            if (isReloading || reason != Player.DISCONTINUITY_REASON_SEEK) return
            cancelPendingSeek()
            publishPosition()
            savePosition()
            publishPresence()
        }

        override fun onPlayerError(error: PlaybackException) = recoverFrom(error)

        override fun onAudioSessionIdChanged(audioSessionId: Int) = attachEffects(audioSessionId)

        // Shuffle, repeat and speed can also be changed by a watch, a car or the assistant.
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = setShuffle(shuffleModeEnabled)

        override fun onRepeatModeChanged(repeatMode: Int) {
            val mode = when (repeatMode) {
                Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                Player.REPEAT_MODE_ONE -> RepeatMode.ONE
                else -> RepeatMode.OFF
            }
            store.repeatMode = mode
            _state.update { it.copy(repeatMode = mode) }
            planNextRound()
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            val speed = AudioMath.snapSpeed(playbackParameters.speed)
            repository.prefs.playbackSpeed = speed
            _state.update { it.copy(speed = speed) }
            publishPresence()
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED)) {
                runCrossfade(player)
            }
            if (isLoaded && events.containsAny(
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
                )
            ) {
                setPlaying(!showsPlay(player))
            }
        }
    }

    // Service and connection

    internal fun bindService(service: OnritsuPlaybackService, player: ExoPlayer) {
        setUp(player)
        isLoaded = false
        val crossfade = Crossfade(
            scope = scope,
            newPlayer = { service.newPlayer().also { effects.attach(it.audioSessionId) } },
            onLevelChanged = ::applyVolume,
        )
        host.value = Host(service, player, crossfade)
        attachEffects(player.audioSessionId)
    }

    private fun setUp(player: ExoPlayer) {
        // The queue is shuffled by itself, so the player must play it in order: shuffling twice
        // would break "Play next" and the visible order.
        player.setShuffleOrder(ShuffleOrder.UnshuffledShuffleOrder(player.mediaItemCount))
        player.shuffleModeEnabled = queue.shuffle
        player.repeatMode = _state.value.repeatMode.toPlayerMode()
        player.playbackParameters = PlaybackParameters(_state.value.speed)
        player.pauseAtEndOfMediaItems = _state.value.sleepEndOfTrack
        player.addListener(listener)
    }

    internal fun unbindService() {
        val (player, crossfade) = host.value?.let { it.player to it.crossfade } ?: return
        listenClock.pause()
        healthClock.pause()
        if (isLoaded) {
            publishPosition()
            savePosition()
        }
        retryJob?.cancel()
        cancelPendingSeek()
        player.removeListener(listener)
        crossfade.release()
        audible.value = false
        isLoaded = false
        host.value = null
        effects.release()
        releaseController()
        setPlaying(false)
    }

    /** Android refused the foreground service, so playback would be frozen within seconds. */
    internal fun onForegroundDenied() {
        host.value?.player?.pause()
    }

    fun onUiStarted() {
        visibleActivities++
        releaseJob?.cancel()
        if (host.value != null) connect()
        loadDetails()
    }

    fun onUiStopped() {
        visibleActivities = (visibleActivities - 1).coerceAtLeast(0)
        if (visibleActivities == 0) scheduleRelease()
    }

    private fun connect() {
        releaseJob?.cancel()
        if (controller == null) {
            val token = SessionToken(context, ComponentName(context, OnritsuPlaybackService::class.java))
            val future = MediaController.Builder(context, token)
                .setListener(
                    object : MediaController.Listener {
                        override fun onDisconnected(controller: MediaController) = releaseController()
                    },
                )
                .buildAsync()
            controller = future
            future.addListener(
                { if (controller === future && runCatching { future.get() }.isFailure) controller = null },
                ContextCompat.getMainExecutor(context),
            )
        }
        if (visibleActivities == 0) scheduleRelease()
    }

    /**
     * Unbinds a while after the last screen closed. By then playback has made the service a
     * foreground service of its own, or nothing plays and the service may go.
     */
    private fun scheduleRelease() {
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(RELEASE_DELAY_MS)
            loadJob?.join()
            releaseController()
        }
    }

    private fun releaseController() {
        val future = controller ?: return
        controller = null
        MediaController.releaseFuture(future)
    }

    // Queue persistence

    /** Waits until the queue of the previous process is back. */
    suspend fun awaitRestored() = restoreJob.join()

    private suspend fun restoreSavedQueue() {
        val saved = withContext(Dispatchers.IO) { store.readQueue() }
        if (saved == null) {
            // The file is lost, so there is nothing to offer for resumption either.
            if (queue.entries.isEmpty()) store.hasQueue = false
            return
        }
        val index = store.index
        val positionMs = store.positionMs
        val heardMs = store.heardMs
        val startedAt = store.startedAtSec
        val dao = repository.dao
        val byId = if (saved.trackIds.size <= SMALL_QUEUE) {
            saved.trackIds.distinct().mapNotNull { dao.getTrackById(it) }.associateBy { it.id }
        } else {
            (dao.getTracksBySource("local") + dao.getTracksBySource("remote")).associateBy { it.id }
        }
        val twins = byId.values.mapNotNull { it.twinId }.distinct().chunked(MAX_SQL_IDS)
            .flatMap { dao.getTracksByIds(it) }.associateBy { it.id }
        val tracks = saved.trackIds.map { id -> byId[id]?.let { twins[it.twinId] ?: it } }
        val restored = PlayQueue.restore(tracks, index, saved.sourceOrder, saved.played)
        if (queue.entries.isNotEmpty()) return
        val current = restored.current
        if (current == null) {
            // Every track is gone, so there is nothing left to offer for resumption.
            queueToSave.value = restored
            return
        }
        setQueue(restored)
        _state.update { it.copy(source = store.source) }
        val isSameTrack = current.uid == index.toLong()
        if (isSameTrack) {
            heardEntry = current
            listenClock.resumeFrom(heardMs)
            startedAtSec = startedAt
        }
        _position.value = PlaybackPosition(
            positionMs = if (isSameTrack) positionMs else 0L,
            durationMs = current.track.durationMs,
        )
        savePosition()
        loadDetails()
    }

    /** The same songs under another row, because they were found on the server or left it. */
    private suspend fun replaceTracks(replaced: Map<String, String>) {
        restoreJob.join()
        val rows = queue.entries.mapNotNull { replaced[it.track.id] }.distinct().chunked(MAX_SQL_IDS)
            .flatMap { repository.dao.getTracksByIds(it) }.associateBy { it.id }
        if (rows.isEmpty()) return
        val current = queue.current?.track?.id
        setQueue(queue.withTracks { rows[replaced[it.id]] ?: it })
        heardEntry = heardEntry?.let { entry -> entry.copy(track = rows[replaced[entry.track.id]] ?: entry.track) }
        if (queue.current?.track?.id == current) return
        if (detailsTrackId == current) detailsTrackId = queue.current?.track?.id
        publishPresence()
    }

    private fun savePosition() {
        val positionMs = pendingSeekMs ?: player?.currentPosition ?: _position.value.positionMs
        store.savePosition(queue.currentIndex, positionMs.coerceAtLeast(0L), listenClock.heardMs, startedAtSec)
    }

    private fun setQueue(next: PlayQueue) {
        val edited = next.entries !== queue.entries
        val changed = edited || next.played != queue.played
        queue = next
        _state.update {
            it.copy(
                queue = if (edited) next.entries.map { entry -> entry.track } else it.queue,
                currentIndex = next.currentIndex,
                shuffle = next.shuffle,
            )
        }
        if (changed) queueToSave.value = next
    }

    // Loading

    /**
     * Starts [queue] at its current track, creating the service first when it is not running. A
     * track that was being heard goes on as the same play.
     */
    private fun startQueue(positionMs: Long) {
        val current = queue.current ?: return
        forgetFailures()
        cancelPendingSeek()
        isLoaded = false
        host.value?.player?.pause()
        host.value?.crossfade?.reset()
        playWhenLoaded = true
        _position.value = PlaybackPosition(positionMs, current.track.durationMs)
        setPlaying(true)
        loadDetails()

        loadJob?.cancel()
        loadJob = scope.launch {
            connect()
            val host = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { host.filterNotNull().first() }
            // Before the waiting below: a tap on a widget only allows this for a few seconds.
            if (visibleActivities == 0) host?.service?.enterForeground()
            var items = buildPlayableItems()
            val built = queue.entries
            awaitSeekable(items.getOrNull(queue.currentIndex))
            // Edited while the service was starting.
            if (queue.entries !== built) items = buildPlayableItems()
            if (items.isEmpty() || host == null) {
                _errors.tryEmit(if (items.isEmpty()) unplayable(built.size) else "Playback could not start")
                host?.player?.stop()
                host?.player?.clearMediaItems()
                setPlaying(false)
                return@launch
            }
            host.player.setMediaItems(items, queue.currentIndex, _position.value.positionMs)
            host.player.prepare()
            isLoaded = true
            beginTrack()
            if (playWhenLoaded) play(host) else host.player.pause()
        }
    }

    private fun play(host: Host) {
        // Android 15 gives audio focus only to the top app or a running foreground service.
        if (visibleActivities == 0) host.service.enterForeground()
        Util.handlePlayButtonAction(host.player)
        setPlaying(!showsPlay(host.player))
    }

    /** Builds the items off the main thread and drops tracks that have no source right now. */
    private suspend fun buildPlayableItems(): List<MediaItem> {
        while (true) {
            val entries = queue.entries
            val items = withContext(Dispatchers.IO) {
                entries.mapNotNull { entry -> buildMediaItem(entry.track)?.let { entry.uid to it } }
            }
            // Edited while building: build again, so the player and the queue match.
            if (queue.entries !== entries) continue
            if (items.isEmpty()) return emptyList()
            val wanted = queue.current?.uid
            setQueue(queue.retain(items.mapTo(HashSet()) { it.first }))
            queue.current?.let {
                if (it.uid != wanted) _position.value = PlaybackPosition(0L, it.track.durationMs)
            }
            return items.map { it.second }
        }
    }

    private fun buildMediaItem(track: TrackEntity): MediaItem? {
        val uri = repository.resolveAudioSourceUri(track) ?: return null
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setArtworkUri(repository.resolveArtworkUri(track))
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(uri)
            .setMediaMetadata(metadata)
            .build()
    }

    /** False once the player was closed. True while the saved queue is still being read. */
    internal val canResume: Boolean
        get() = queue.entries.isNotEmpty() || store.hasQueue

    /**
     * Playback resumption after the service or the process died, for example with a headset button.
     * Media3 loads and starts the returned items.
     */
    internal suspend fun resumptionItems(): MediaSession.MediaItemsWithStartPosition? {
        awaitRestored()
        if (isLoaded) publishPosition()
        loadJob?.cancel()
        val items = buildPlayableItems()
        if (items.isEmpty()) {
            setPlaying(false)
            return null
        }
        forgetFailures()
        val built = queue.entries
        awaitSeekable(items[queue.currentIndex])
        if (queue.entries !== built) return resumptionItems()
        isLoaded = true
        return MediaSession.MediaItemsWithStartPosition(items, queue.currentIndex, _position.value.positionMs)
    }

    /** Like [playList] and [playShuffled] for a car. Media3 loads and starts the returned items. */
    internal suspend fun itemsFor(songs: CarLibrary.Songs): MediaSession.MediaItemsWithStartPosition? {
        awaitRestored()
        endListen(skipped = true)
        setSource(songs.source)
        val player = host.value?.player
        isLoaded = false
        player?.pause()
        host.value?.crossfade?.reset()
        cancelPendingSeek()
        val start = if (songs.isShuffled) songs.tracks.indices.random() else songs.index
        setQueue(PlayQueue.of(songs.tracks, start, queue.shuffle || songs.isShuffled))
        if (songs.isShuffled) {
            store.shuffle = true
            player?.shuffleModeEnabled = true
        }
        _position.value = PlaybackPosition(0L, songs.tracks[start].durationMs)
        resumptionItems()?.let { return it }
        _errors.tryEmit(unplayable(songs.tracks.size))
        player?.stop()
        player?.clearMediaItems()
        return null
    }

    // Track changes

    /** [player] went on to another song by itself. */
    private fun arriveAt(player: ExoPlayer, index: Int) {
        if (index == 0 && queue.currentIndex > 0 && queue.currentIndex == queue.entries.lastIndex) {
            startNewRound(player)
        } else {
            setQueue(queue.withCurrent(index))
        }
        beginTrack()
    }

    private fun beginTrack() {
        cancelPendingSeek()
        val entry = queue.current
        // Only differs here when the track that was being heard has no source any more.
        if (heardEntry?.uid != entry?.uid) flushPlay(completed = false, skipped = false)
        heardEntry = entry
        planNextRound()
        publishPosition()
        savePosition()
        applyOutput()
        loadDetails()
        publishPresence()

        // Tags and the offline copy may be newer than the row the queue was built with, and the
        // server may have measured the loudness by now.
        rowJob?.cancel()
        if (entry == null) return
        rowJob = scope.launch {
            val row = repository.dao.getTrackById(entry.track.id) ?: return@launch
            updateRow(entry.uid, row)
            if (row.replayGainDb == null) repository.askForLoudness(row)?.let { updateRow(entry.uid, it) }
        }
    }

    private fun updateRow(uid: Long, row: TrackEntity) {
        val entry = queue.current
        if (entry?.uid != uid || entry.track == row) return
        setQueue(queue.withTrack(uid, row))
        applyOutput()
    }

    private fun flushPlay(completed: Boolean, skipped: Boolean, stillHeardMs: Long = 0L) {
        val heardMs = listenClock.take() + stillHeardMs
        val started = startedAtSec
        startedAtSec = nowSec()
        store.clearHeard()
        val track = heardEntry?.track ?: return
        if (heardMs < MIN_PLAY_MS) return
        scope.launch {
            repository.recordPlay(
                track = track,
                startedAtSec = started,
                listenedMs = heardMs,
                durationMs = track.durationMs,
                completed = completed,
                skipped = skipped,
            )
        }
    }

    private fun publishPosition() {
        val track = queue.current?.track
        val player = player
        _position.value = PlaybackPosition(
            positionMs = when {
                track == null -> 0L
                else -> (pendingSeekMs ?: player?.currentPosition ?: _position.value.positionMs).coerceAtLeast(0L)
            },
            durationMs = player?.duration?.takeIf { it > 0L } ?: track?.durationMs ?: 0L,
        )
    }

    /** Waiting for a lost server counts as playing: the music comes back by itself, and Pause has to end that. */
    private fun showsPlay(player: Player): Boolean {
        val isWaiting = retryJob?.isActive == true && player.playWhenReady && player.playbackState == Player.STATE_IDLE
        return !isWaiting && Util.shouldShowPlayButton(player)
    }

    private fun setPlaying(playing: Boolean) {
        val playbackState = player?.playbackState
        val buffering = playing && playbackState != Player.STATE_READY
        val old = _state.value
        if (old.isPlaying == playing && old.isBuffering == buffering) return
        _state.update { it.copy(isPlaying = playing, isBuffering = buffering) }
        if (old.isPlaying != playing) publishPresence()
    }

    private fun publishPresence() {
        val cur = _state.value
        showOnDiscord()
        nowPlaying.value = NowPlaying(cur.currentTrack, playerPositionMs(), cur.speed, cur.isPlaying)
    }

    private fun playerPositionMs(): Long = player?.currentPosition?.coerceAtLeast(0L) ?: _position.value.positionMs

    private fun showOnDiscord() {
        val cur = _state.value
        val prefs = repository.prefs
        val track = cur.currentTrack
        if (!cur.isPlaying || track == null || !prefs.discordRpcEnabled) {
            DiscordPresence.clear(context)
            return
        }
        val cover = track.publicCoverUrl ?: foundCover.takeIf { prefs.discordCovers && coverTrackId == track.id }
        DiscordPresence.show(context, track, cover, playerPositionMs(), cur.speed)
        if (cover == null && prefs.discordCovers) findCover(track)
    }

    private fun findCover(track: TrackEntity) {
        if (coverTrackId == track.id && coverJob?.isActive == true) return
        coverJob?.cancel()
        coverTrackId = track.id
        foundCover = null
        if (!DiscordPresence.isInstalled(context)) return
        coverJob = scope.launch {
            foundCover = repository.findPublicCover(track) ?: return@launch
            showOnDiscord()
        }
    }

    // Waveform and lyrics are only worth loading while a screen can show them.
    private fun loadDetails() {
        val track = queue.current?.track
        if (track?.id == detailsTrackId) return
        waveformJob?.cancel()
        lyricsJob?.cancel()
        detailsTrackId = null
        _state.update { it.copy(waveformPeaks = null, lyrics = null, lyricsLoading = false) }
        if (track == null || visibleActivities == 0) return
        detailsTrackId = track.id
        waveformJob = scope.launch {
            // A server that is busy analysing has it a moment later.
            for (attempt in 1..WAVEFORM_ATTEMPTS) {
                val peaks = repository.fetchWaveform(track)
                ensureActive()
                _state.update { it.copy(waveformPeaks = peaks) }
                if (peaks != null || track.remoteId == null) break
                delay(WAVEFORM_RETRY_MS)
            }
        }
        loadLyrics(track)
    }

    private fun loadLyrics(track: TrackEntity) {
        lyricsJob?.cancel()
        _state.update { it.copy(lyrics = null, lyricsLoading = true) }
        lyricsJob = scope.launch {
            val lyrics = repository.fetchLyrics(track)
            ensureActive()
            _state.update { it.copy(lyrics = lyrics, lyricsLoading = false) }
        }
    }

    fun reloadLyrics() {
        loadLyrics(queue.current?.track ?: return)
    }

    // Errors

    private fun recoverFrom(error: PlaybackException) {
        val player = player ?: return
        val entry = queue.current ?: return
        val failure = failureOf(error)
        retryJob?.cancel()
        retryJob = scope.launch {
            // The file may have moved: a deleted offline copy streams again, a new one plays locally.
            if (failure == PlaybackFailure.TRACK && replaceMovedSource(player, entry)) return@launch
            val step = recovery.onFailure(
                failure = failure,
                playedMs = healthClock.take(),
                hasNext = player.hasNextMediaItem(),
                queueSize = queue.entries.size,
            )
            if (recovery.isFirstFailure) _errors.tryEmit(messageFor(failure))
            when (step) {
                is RecoveryStep.Retry -> {
                    // With the screen off the phone would fall asleep and forget the time. Lets go by itself.
                    retryLock.acquire(step.delayMs + 1_000L)
                    delay(step.delayMs)
                    awaitSeekable(player.currentMediaItem)
                    // The player gave up the audio meanwhile, and another app may use it by now.
                    if (audioManager.isMusicActive) player.pause()
                    if (player.playWhenReady && player.playbackState == Player.STATE_IDLE) player.prepare()
                }
                RecoveryStep.Skip -> {
                    player.seekToNextMediaItem()
                    player.prepare()
                }
                RecoveryStep.Stop -> player.pause()
            }
        }
    }

    private suspend fun replaceMovedSource(player: ExoPlayer, entry: QueueEntry): Boolean {
        val failedUri = player.currentMediaItem?.localConfiguration?.uri?.buildUpon()?.fragment(null)?.build()
        val item = withContext(Dispatchers.IO) {
            repository.withoutLostFile(entry.track, failedUri)?.let { buildMediaItem(it) }
        } ?: return false
        if (item.localConfiguration?.uri == failedUri || !isLoaded || queue.current?.uid != entry.uid) return false
        reloadCurrent(player, item, player.currentPosition)
        return true
    }

    private fun failureOf(error: PlaybackException): PlaybackFailure {
        val causes = generateSequence(error.cause) { it.cause }.take(8).toList()
        return PlaybackFailure.of(
            errorCode = error.errorCode,
            httpStatus = causes.firstNotNullOfOrNull { (it as? HttpDataSource.InvalidResponseCodeException)?.responseCode },
            certificateRejected = causes.any {
                it is SSLHandshakeException || it is SSLPeerUnverifiedException || it is CertificateException
            },
        )
    }

    private fun messageFor(failure: PlaybackFailure): String = when (failure) {
        PlaybackFailure.NETWORK -> "Server unreachable"
        PlaybackFailure.SIGNED_OUT -> "Session expired"
        PlaybackFailure.CERTIFICATE -> "Server certificate not trusted"
        else -> unplayable(1)
    }

    private fun unplayable(songs: Int): String = if (songs == 1) "This song cannot be played" else "These songs cannot be played"

    // Queue commands

    fun playList(tracks: List<TrackEntity>, startIndex: Int = 0, source: PlaySource? = null) {
        if (tracks.isEmpty()) return
        endListen(skipped = true)
        setSource(source)
        setQueue(PlayQueue.of(tracks, startIndex, queue.shuffle))
        startQueue(0L)
    }

    fun playShuffled(tracks: List<TrackEntity>, source: PlaySource? = null) {
        if (tracks.isEmpty()) return
        endListen(skipped = true)
        setSource(source)
        store.shuffle = true
        setQueue(PlayQueue.of(tracks, tracks.indices.random(), shuffle = true))
        host.value?.player?.shuffleModeEnabled = true
        startQueue(0L)
    }

    /** Records the play of a track that is left for good. */
    private fun endListen(skipped: Boolean) {
        flushPlay(completed = false, skipped = skipped)
        heardEntry = null
    }

    private fun setSource(source: PlaySource?) {
        store.source = source
        _state.update { it.copy(source = source) }
    }

    /** Closes the player. Nothing is left that could bring it back before something is played again. */
    fun clearQueue() {
        setSleepTimer(null)
        endListen(skipped = false)
        unload()
        store.hasQueue = false
        setSource(null)
        setQueue(PlayQueue(shuffle = queue.shuffle))
        _position.value = PlaybackPosition()
        savePosition()
        loadDetails()
        _state.update { it.copy(isPlaying = false, isBuffering = false) }
        publishPresence()
    }

    /** Pauses and takes the media controls away. The queue stays, to go on from the app or a headset. */
    internal fun stop() {
        publishPosition()
        unload()
        savePosition()
        setPlaying(false)
    }

    private fun unload() {
        loadJob?.cancel()
        retryJob?.cancel()
        cancelPendingSeek()
        listenClock.pause()
        isLoaded = false
        host.value?.let { host ->
            host.crossfade.reset()
            host.player.pause()
            host.player.stop()
            host.player.clearMediaItems()
            host.service.end()
        }
        releaseController()
    }

    /** Songs that are on this phone anyway go on. */
    fun clearRemotePlayback() {
        if (queue.entries.any { it.track.source == "remote" && it.track.localUri.isNullOrBlank() }) clearQueue()
    }

    fun enqueue(tracks: List<TrackEntity>) = insert(tracks) { queue.append(it) }

    fun playNext(tracks: List<TrackEntity>) = insert(tracks) { queue.insertNext(it) }

    private fun insert(tracks: List<TrackEntity>, edit: (List<TrackEntity>) -> PlayQueue) {
        if (tracks.isEmpty()) return
        if (queue.entries.isEmpty()) {
            playList(tracks, 0)
            return
        }
        if (tracks.size <= SMALL_QUEUE) {
            insertItems(tracks, tracks.map { buildMediaItem(it) }, edit)
            return
        }
        scope.launch {
            val items = withContext(Dispatchers.IO) { tracks.map { buildMediaItem(it) } }
            // Otherwise the player was closed in the meantime.
            if (queue.entries.isNotEmpty()) insertItems(tracks, items, edit)
        }
    }

    /** [items] holds null for songs that have no source right now. */
    private fun insertItems(tracks: List<TrackEntity>, items: List<MediaItem?>, edit: (List<TrackEntity>) -> PlayQueue) {
        val player = player
        if (player == null) {
            setQueue(edit(tracks))
            return
        }
        val playable = tracks.filterIndexed { i, _ -> items[i] != null }
        if (playable.isEmpty()) {
            _errors.tryEmit(unplayable(tracks.size))
            return
        }
        val before = queue.entries
        setQueue(edit(playable))
        val index = queue.entries.indices.first { before.getOrNull(it)?.uid != queue.entries[it].uid }
        player.addMediaItems(index, items.filterNotNull())
        planNextRound()
        applyOutput()
    }

    fun moveQueueItem(from: Int, to: Int) {
        val moved = queue.move(from, to)
        if (moved === queue) return
        setQueue(moved)
        player?.moveMediaItem(from, to)
        planNextRound()
        savePosition()
    }

    fun removeFromQueue(index: Int) {
        if (index !in queue.entries.indices) return
        if (queue.entries.size == 1) {
            clearQueue()
            return
        }
        val uid = queue.entries[index].uid
        val removesCurrent = index == queue.currentIndex
        val player = player
        if (removesCurrent && index == queue.entries.lastIndex) {
            leaveLastTrack(player)
        } else if (removesCurrent && player == null) {
            endListen(skipped = true)
        }
        // A new round may have moved it.
        val at = queue.entries.indexOfFirst { it.uid == uid }
        setQueue(queue.remove(at))
        if (player != null) {
            // Removing the current item makes the listener start the next track.
            player.removeMediaItem(at)
            planNextRound()
            savePosition()
        } else if (removesCurrent) {
            _position.value = PlaybackPosition(0L, queue.current?.track?.durationMs ?: 0L)
            savePosition()
            loadDetails()
        }
    }

    /** The last track is about to be removed: back to the first one, which only Repeat all plays on. */
    private fun leaveLastTrack(player: ExoPlayer?) {
        if (player == null) {
            endListen(skipped = true)
            setQueue(queue.newRound(reshuffle = repeatsAll))
            if (!repeatsAll) {
                playWhenLoaded = false
                setPlaying(false)
            }
            return
        }
        if (!repeatsAll) player.pause()
        player.seekTo(0, 0L)
    }

    private val repeatsAll: Boolean
        get() = _state.value.repeatMode == RepeatMode.ALL

    fun toggleShuffle() = setShuffle(!queue.shuffle)

    private fun setShuffle(enabled: Boolean) {
        if (enabled == queue.shuffle) return
        store.shuffle = enabled
        val old = queue
        setQueue(old.withShuffle(enabled))
        host.value?.player?.shuffleModeEnabled = enabled
        player?.let { rearrange(it, old) }
        planNextRound()
        savePosition()
    }

    /** Swaps everything around the current item of [player], which keeps playing. */
    private fun rearrange(player: ExoPlayer, old: PlayQueue) {
        val itemByUid = old.entries.withIndex().associate { (i, entry) -> entry.uid to player.getMediaItemAt(i) }
        val items = queue.entries.map { itemByUid.getValue(it.uid) }
        player.replaceMediaItems(old.currentIndex + 1, items.size, items.subList(queue.currentIndex + 1, items.size))
        player.replaceMediaItems(0, old.currentIndex, items.subList(0, queue.currentIndex))
    }

    /** The last track of a shuffled round decides which one the next round starts with. */
    private fun planNextRound() {
        val last = queue.current?.uid?.takeIf { queue.shuffle && repeatsAll && queue.currentIndex == queue.entries.lastIndex }
        if (last == plannedAfter) return
        plannedAfter = last
        if (last == null) return
        val first = queue.withNextRoundPlanned()
        val from = queue.entries.indexOf(first.entries.first())
        if (from == 0) return
        setQueue(first)
        player?.moveMediaItem(from, 0)
    }

    /** [player] went from the last track to the first one. */
    private fun startNewRound(player: ExoPlayer) {
        val old = queue.newRound(reshuffle = false)
        setQueue(old.newRound(reshuffle = repeatsAll))
        if (queue.entries !== old.entries) rearrange(player, old)
    }

    fun cycleRepeat() {
        val next = when (_state.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        store.repeatMode = next
        _state.update { it.copy(repeatMode = next) }
        host.value?.player?.repeatMode = next.toPlayerMode()
        planNextRound()
    }

    // Transport

    fun togglePlayPause() {
        val host = host.value
        if (host == null || !isLoaded) {
            if (loadJob?.isActive == true) {
                playWhenLoaded = !playWhenLoaded
                setPlaying(playWhenLoaded)
            } else {
                startQueue(_position.value.positionMs)
            }
            return
        }
        if (showsPlay(host.player)) {
            forgetFailures()
            play(host)
        } else {
            host.player.pause()
            setPlaying(false)
        }
    }

    fun next() {
        val player = player
        if (player == null) {
            startAt(queue.nextIndex(wrap = repeatsAll) ?: return)
        } else if (player.hasNextMediaItem()) {
            // Repeat all with a single song would count it as completed.
            flushPlay(completed = false, skipped = true)
            navigate(player) { seekToNextMediaItem() }
            startPlaying()
        }
    }

    /** Next, Previous and a tap in the queue also start a paused player. */
    private fun startPlaying() {
        val host = host.value ?: return
        if (Util.shouldShowPlayButton(host.player)) play(host)
    }

    fun prev() {
        val player = player
        val restart = (player?.currentPosition ?: _position.value.positionMs) > RESTART_THRESHOLD_MS
        // The end of a shuffled round was not heard yet, so there is no way around to it.
        val previous = if (restart) null else queue.previousIndex(wrap = repeatsAll && !queue.shuffle)
        if (player == null) {
            startAt(previous ?: queue.currentIndex)
            return
        }
        navigate(player) { if (previous == null) seekTo(0L) else seekTo(previous, 0L) }
        startPlaying()
    }

    fun jumpToQueueIndex(index: Int) {
        if (index !in queue.entries.indices) return
        val player = player
        if (index != queue.currentIndex) endListen(skipped = true)
        val jumped = queue.jumpTo(index)
        setQueue(jumped)
        if (player == null) {
            startQueue(0L)
            return
        }
        if (jumped.currentIndex != index) player.moveMediaItem(index, jumped.currentIndex)
        navigate(player) { seekTo(jumped.currentIndex, 0L) }
        startPlaying()
    }

    private fun startAt(index: Int) {
        if (index != queue.currentIndex) endListen(skipped = true)
        if (index == 0 && queue.currentIndex > 1 && queue.currentIndex == queue.entries.lastIndex) {
            setQueue(queue.newRound(reshuffle = repeatsAll))
        } else {
            setQueue(queue.withCurrent(index))
        }
        startQueue(0L)
    }

    /** Moves within the loaded queue, and prepares again when an error had stopped the player. */
    private fun navigate(player: ExoPlayer, move: ExoPlayer.() -> Unit) {
        forgetFailures()
        cancelPendingSeek()
        player.move()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    private fun forgetFailures() {
        retryJob?.cancel()
        recovery.reset()
    }

    fun seekTo(ms: Long) {
        val durationMs = _position.value.durationMs
        val clamped = if (durationMs > 0L) ms.coerceIn(0L, durationMs) else ms.coerceAtLeast(0L)
        val player = player
        when {
            player == null -> {
                _position.update { it.copy(positionMs = clamped) }
                savePosition()
            }
            clamped > 0L && mustWaitToSeek(player) -> seekWhenEncoded(player, clamped)
            else -> {
                // The listener does not hear of a seek to where the player already is.
                cancelPendingSeek()
                player.seekTo(clamped)
                publishPosition()
            }
        }
    }

    // Seeking in a stream the server is still encoding

    /** The player would send any seek in such a stream back to 0:00. */
    private fun mustWaitToSeek(player: ExoPlayer): Boolean {
        val timeline = player.currentTimeline
        if (timeline.isEmpty || !EncodedStream.matches(player.currentMediaItem?.localConfiguration?.uri)) return false
        val window = timeline.getWindow(player.currentMediaItemIndex, Timeline.Window())
        return !window.isPlaceholder && !window.isSeekable
    }

    /** Plays on and loads the track again at [positionMs] as soon as the server has all of it. */
    private fun seekWhenEncoded(player: ExoPlayer, positionMs: Long) {
        pendingSeekMs = positionMs
        publishPosition()
        savePosition()
        // Already waiting for this track: only the target changes.
        if (seekJob?.isActive == true) return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        seekJob = scope.launch {
            val isWhole = EncodedStream.awaitWholeFile(repository.api.httpClient, uri)
            ensureActive()
            val targetMs = pendingSeekMs ?: return@launch
            pendingSeekMs = null
            if (isWhole) {
                reloadCurrent(player, item.buildUpon().setUri(EncodedStream.whole(uri)).build(), targetMs)
            } else {
                _errors.tryEmit("Position not changed")
                publishPosition()
            }
        }
    }

    /** Songs that are streamed go on in the new quality. The current one plays on until it can change over. */
    fun onStreamQualityChanged() {
        val player = player ?: return
        scope.launch {
            val entries = queue.entries
            val items = withContext(Dispatchers.IO) { entries.map { buildMediaItem(it.track) } }
            if (!isLoaded) return@launch
            // Edited while building.
            if (queue.entries !== entries) return@launch onStreamQualityChanged()
            val current = queue.currentIndex
            items.forEachIndexed { i, item ->
                if (i != current && item != null && item.isOtherSourceThan(player.getMediaItemAt(i))) player.replaceMediaItem(i, item)
            }
            val item = items[current] ?: return@launch
            if (item.isOtherSourceThan(player.getMediaItemAt(current))) changeSource(player, item)
        }
    }

    private fun MediaItem.isOtherSourceThan(other: MediaItem): Boolean =
        localConfiguration?.uri != other.localConfiguration?.uri?.buildUpon()?.fragment(null)?.build()

    private fun changeSource(player: ExoPlayer, item: MediaItem) {
        val uri = item.localConfiguration?.uri ?: return
        seekJob?.cancel()
        seekJob = scope.launch {
            val encoded = EncodedStream.matches(uri)
            if (encoded && !EncodedStream.awaitWholeFile(repository.api.httpClient, uri)) return@launch
            ensureActive()
            val targetMs = pendingSeekMs ?: player.currentPosition
            pendingSeekMs = null
            reloadCurrent(player, if (encoded) item.buildUpon().setUri(EncodedStream.whole(uri)).build() else item, targetMs)
        }
    }

    private fun cancelPendingSeek() {
        seekJob?.cancel()
        pendingSeekMs = null
    }

    /** Swaps the source of the current track. The play being counted goes on. */
    private fun reloadCurrent(player: ExoPlayer, item: MediaItem, positionMs: Long) {
        val index = queue.currentIndex
        isReloading = true
        player.replaceMediaItem(index, item)
        player.seekTo(index, positionMs)
        isReloading = false
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        publishPosition()
        publishPresence()
    }

    /** Before starting in the middle: gives the server some time to finish encoding the track. */
    private suspend fun awaitSeekable(item: MediaItem?) {
        val uri = item?.localConfiguration?.uri ?: return
        if (_position.value.positionMs == 0L || !EncodedStream.matches(uri)) return
        withTimeoutOrNull(ENCODE_WAIT_MS) { EncodedStream.awaitWholeFile(repository.api.httpClient, uri) }
    }

    // Crossfade

    /** Gets the next song ready, and lets it in when the current one is about to end. Returns when to look again. */
    private fun crossfadeWhenDue(): Long {
        val host = host.value ?: return CROSSFADE_TICK_MS
        val player = player ?: return CROSSFADE_TICK_MS
        val state = _state.value
        val next = player.nextMediaItemIndex
        val durationMs = player.duration.takeIf { it > 0L } ?: state.currentTrack?.durationMs ?: 0L
        val restMs = ((durationMs - player.currentPosition) / state.speed).toLong()
        if (next == C.INDEX_UNSET || restMs !in MIN_CROSSFADE_MS..CROSSFADE_PRELOAD_MS || pendingSeekMs != null ||
            state.repeatMode == RepeatMode.ONE || state.sleepEndOfTrack || host.crossfade.isRunning
        ) {
            return CROSSFADE_TICK_MS
        }
        host.crossfade.prepare(player.getMediaItemAt(next))
        val waitMs = restMs - state.crossfadeSecs * 1_000L
        if (waitMs > 0L) return waitMs.coerceAtMost(CROSSFADE_TICK_MS)
        if (host.crossfade.isPrepared) startCrossfade(host, next, restMs)
        return CROSSFADE_RETRY_MS
    }

    /** The next song takes over, with a player of its own. The rest of the current one is still heard. */
    private fun startCrossfade(host: Host, index: Int, restMs: Long) {
        host.player.removeListener(listener)
        val player = host.crossfade.start(host.player, restMs)
        setUp(player)
        this.host.value = Host(host.service, player, host.crossfade)
        flushPlay(completed = true, skipped = false, stillHeardMs = restMs)
        arriveAt(player, index)
        player.play()
        host.service.show(player)
        runCrossfade(player)
    }

    private fun runCrossfade(player: Player) {
        val isPlaying = player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        host.value?.crossfade?.run(isPlaying)
    }

    fun setCrossfade(secs: Int) {
        repository.prefs.crossfadeSecs = secs
        _state.update { it.copy(crossfadeSecs = repository.prefs.crossfadeSecs) }
    }

    // Sound

    private fun attachEffects(audioSessionId: Int) {
        effects.attach(audioSessionId)
        _state.update { it.copy(eqBands = effects.bands, eqAvailable = effects.isAvailable) }
        applyOutput()
    }

    /** Sets the Even Volume gain for the current track and keeps Wi-Fi awake only for streams. */
    private fun applyOutput() {
        val player = host.value?.player ?: return
        val gainDb = queue.current?.track?.replayGainDb?.takeIf { _state.value.evenVolume }
        songVolume = effects.applyGain(player.audioSessionId, gainDb)
        applyVolume()
        val upcoming = listOf(player.currentMediaItemIndex, player.nextMediaItemIndex)
            .filter { it in 0 until player.mediaItemCount }
            .map { player.getMediaItemAt(it).localConfiguration?.uri?.scheme }
        player.setWakeMode(
            if (upcoming.any { it == "http" || it == "https" }) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL,
        )
    }

    private fun applyVolume() {
        val host = host.value ?: return
        host.player.volume = songVolume * host.crossfade.level
    }

    fun setSpeed(raw: Float) {
        val snapped = AudioMath.snapSpeed(raw)
        repository.prefs.playbackSpeed = snapped
        _state.update { it.copy(speed = snapped) }
        host.value?.player?.playbackParameters = PlaybackParameters(snapped)
    }

    fun setEvenVolume(enabled: Boolean) {
        repository.prefs.evenVolume = enabled
        _state.update { it.copy(evenVolume = enabled) }
        applyOutput()
    }

    fun setEqEnabled(enabled: Boolean) {
        repository.prefs.eqEnabled = enabled
        effects.setEqEnabled(enabled)
        _state.update { it.copy(eqEnabled = enabled) }
        applyOutput()
    }

    fun setEqBand(index: Int, levelMb: Int) {
        effects.setBandLevel(index, levelMb)
        saveBands()
    }

    fun applyEqPreset(presetName: String) {
        effects.applyPreset(presetName)
        setEqEnabled(presetName != "Flat")
        saveBands()
    }

    /** Applies the sound settings an imported backup has written to the preferences. */
    fun onSettingsImported() {
        val prefs = repository.prefs
        effects.restoreLevels(prefs.eqBandLevelsMb)
        _state.update { it.copy(eqBands = effects.bands) }
        setCrossfade(prefs.crossfadeSecs)
        setEvenVolume(prefs.evenVolume)
        setSpeed(prefs.playbackSpeed)
        setEqEnabled(prefs.eqEnabled)
        onStreamQualityChanged()
        publishPresence()
    }

    private fun saveBands() {
        val bands = effects.bands
        // No bands means no equalizer was seen yet, not that every level is gone.
        if (bands.isEmpty()) return
        repository.prefs.eqBandLevelsMb = bands.map { it.levelMb }
        _state.update { it.copy(eqBands = bands) }
        applyOutput()
    }

    fun setSleepTimer(minutes: Int?, endOfTrack: Boolean = false) {
        sleepJob?.cancel()
        val totalSecs = if (endOfTrack) 0 else (minutes ?: 0).coerceAtLeast(0) * 60
        _state.update {
            it.copy(
                sleepRemainingSec = totalSecs,
                sleepEndOfTrack = endOfTrack,
                sleepPresetMins = minutes.takeIf { totalSecs > 0 },
            )
        }
        host.value?.player?.pauseAtEndOfMediaItems = endOfTrack
        if (totalSecs == 0) return
        val endsAtMs = SystemClock.elapsedRealtime() + totalSecs * 1_000L
        sleepJob = scope.launch {
            while (true) {
                val leftMs = endsAtMs - SystemClock.elapsedRealtime()
                if (leftMs <= 0L) break
                _state.update { it.copy(sleepRemainingSec = ((leftMs + 999L) / 1_000L).toInt()) }
                delay(minOf(leftMs, 1_000L))
            }
            _state.update { it.copy(sleepRemainingSec = 0, sleepPresetMins = null) }
            playWhenLoaded = false
            if (isLoaded) player?.pause() else setPlaying(false)
        }
    }

    fun onDiscordRpcSettingsChanged() = publishPresence()

    private fun RepeatMode.toPlayerMode(): Int = when (this) {
        RepeatMode.OFF -> Player.REPEAT_MODE_OFF
        RepeatMode.ALL -> Player.REPEAT_MODE_ALL
        RepeatMode.ONE -> Player.REPEAT_MODE_ONE
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    companion object {
        private const val MIN_PLAY_MS = 8_000L
        private const val RESTART_THRESHOLD_MS = 3_000L
        private const val POSITION_TICK_MS = 400L
        private const val POSITION_SAVE_MS = 10_000L
        private const val SAVE_DELAY_MS = 300L
        private const val RELEASE_DELAY_MS = 5_000L
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val ENCODE_WAIT_MS = 8_000L
        private const val CROSSFADE_TICK_MS = 1_000L
        private const val CROSSFADE_RETRY_MS = 100L
        private const val CROSSFADE_PRELOAD_MS = 20_000L
        private const val MIN_CROSSFADE_MS = 300L
        private const val WAVEFORM_ATTEMPTS = 3
        private const val WAVEFORM_RETRY_MS = 15_000L
        private const val SMALL_QUEUE = 100
    }
}
