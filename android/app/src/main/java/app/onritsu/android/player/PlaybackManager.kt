package app.onritsu.android.player

import android.content.ComponentName
import android.content.Context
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
    val isPlaying: Boolean = false,
    val shuffle: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val speed: Float = 1.0f,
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
    private class Host(val service: OnritsuPlaybackService, val player: ExoPlayer)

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
    private var visibleActivities = 0

    /** The slot whose listening time is being counted. */
    private var heardEntry: QueueEntry? = null
    private var startedAtSec = 0L

    private val audible = MutableStateFlow(false)
    private val nowPlaying = MutableStateFlow<NowPlaying?>(null)

    private var loadJob: Job? = null
    private var retryJob: Job? = null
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
            nowPlaying.filterNotNull().collect {
                repository.reportNowPlaying(it.track, it.positionMs, it.speed, it.playing)
            }
        }
        scope.launch {
            restoreJob.join()
            state.map { WidgetState.of(it) }
                .distinctUntilChanged()
                .collect { OnritsuWidgetUpdater.refresh(context) }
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
            val completed = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            flushPlay(completed = completed, skipped = !completed)
            setQueue(queue.withCurrent(player.currentMediaItemIndex))
            beginTrack()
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
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            val speed = AudioMath.snapSpeed(playbackParameters.speed)
            repository.prefs.playbackSpeed = speed
            _state.update { it.copy(speed = speed) }
            publishPresence()
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (isLoaded && events.containsAny(
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
                )
            ) {
                setPlaying(!Util.shouldShowPlayButton(player))
            }
        }
    }

    // Service and connection

    internal fun bindService(service: OnritsuPlaybackService, player: ExoPlayer) {
        // The queue is shuffled by itself, so the player must play it in order: shuffling twice
        // would break "Play next" and the visible order.
        player.setShuffleOrder(ShuffleOrder.UnshuffledShuffleOrder(0))
        player.shuffleModeEnabled = queue.shuffle
        player.repeatMode = _state.value.repeatMode.toPlayerMode()
        player.playbackParameters = PlaybackParameters(_state.value.speed)
        player.pauseAtEndOfMediaItems = _state.value.sleepEndOfTrack
        player.addListener(listener)
        isLoaded = false
        host.value = Host(service, player)
        attachEffects(player.audioSessionId)
    }

    internal fun unbindService() {
        val player = host.value?.player ?: return
        if (isLoaded) {
            publishPosition()
            savePosition()
        }
        flushPlay(completed = false, skipped = false)
        heardEntry = null
        retryJob?.cancel()
        cancelPendingSeek()
        player.removeListener(listener)
        listenClock.pause()
        healthClock.pause()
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
        val saved = withContext(Dispatchers.IO) { store.readQueue() } ?: return
        val index = store.index
        val positionMs = store.positionMs
        val dao = repository.dao
        val byId = if (saved.trackIds.size <= SMALL_QUEUE) {
            saved.trackIds.distinct().mapNotNull { dao.getTrackById(it) }.associateBy { it.id }
        } else {
            (dao.getTracksBySource("local") + dao.getTracksBySource("remote")).associateBy { it.id }
        }
        val restored = PlayQueue.restore(saved.trackIds.map { byId[it] }, index, saved.sourceOrder)
        if (queue.entries.isNotEmpty()) return
        val current = restored.current
        if (current == null) {
            // Every track is gone, so there is nothing left to offer for resumption.
            queueToSave.value = restored
            return
        }
        setQueue(restored)
        _position.value = PlaybackPosition(
            positionMs = if (current.uid == index.toLong()) positionMs else 0L,
            durationMs = current.track.durationMs,
        )
        savePosition()
        loadDetails()
    }

    private fun savePosition() {
        val positionMs = pendingSeekMs ?: player?.currentPosition ?: _position.value.positionMs
        store.savePosition(queue.currentIndex, positionMs.coerceAtLeast(0L))
    }

    private fun setQueue(next: PlayQueue) {
        val edited = next.entries !== queue.entries
        queue = next
        _state.update {
            it.copy(
                queue = if (edited) next.entries.map { entry -> entry.track } else it.queue,
                currentIndex = next.currentIndex,
                shuffle = next.shuffle,
            )
        }
        if (edited) queueToSave.value = next
    }

    // Loading

    /** Starts [queue] at its current track, creating the service first when it is not running. */
    private fun startQueue(positionMs: Long) {
        val current = queue.current ?: return
        flushPlay(completed = false, skipped = true)
        heardEntry = null
        forgetFailures()
        cancelPendingSeek()
        isLoaded = false
        host.value?.player?.pause()
        playWhenLoaded = true
        _position.value = PlaybackPosition(positionMs, current.track.durationMs)
        setPlaying(true)
        loadDetails()

        loadJob?.cancel()
        loadJob = scope.launch {
            connect()
            var items = buildPlayableItems()
            val built = queue.entries
            val host = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { host.filterNotNull().first() }
            awaitSeekable(items.getOrNull(queue.currentIndex))
            // Edited while the service was starting.
            if (queue.entries !== built) items = buildPlayableItems()
            if (items.isEmpty() || host == null) {
                _errors.tryEmit(if (items.isEmpty()) "No playable tracks" else "Playback could not start")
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
        setPlaying(!Util.shouldShowPlayButton(host.player))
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

    /**
     * Playback resumption after the service or the process died: a headset button or the system's
     * media controls asked to play. For [forPlayback] Media3 loads and starts the returned items.
     */
    internal suspend fun resumptionItems(forPlayback: Boolean): MediaSession.MediaItemsWithStartPosition? {
        awaitRestored()
        if (!forPlayback) {
            val track = queue.current?.track ?: return null
            val item = withContext(Dispatchers.IO) { buildMediaItem(track) } ?: return null
            return MediaSession.MediaItemsWithStartPosition(listOf(item), 0, _position.value.positionMs)
        }
        loadJob?.cancel()
        val items = buildPlayableItems()
        if (items.isEmpty()) {
            setPlaying(false)
            return null
        }
        forgetFailures()
        val built = queue.entries
        awaitSeekable(items[queue.currentIndex])
        if (queue.entries !== built) return resumptionItems(forPlayback = true)
        isLoaded = true
        return MediaSession.MediaItemsWithStartPosition(items, queue.currentIndex, _position.value.positionMs)
    }

    // Track changes

    private fun beginTrack() {
        cancelPendingSeek()
        val entry = queue.current
        heardEntry = entry
        publishPosition()
        savePosition()
        applyOutput()
        loadDetails()
        publishPresence()

        // Loudness, tags and the offline copy may be newer than the row the queue was built with.
        rowJob?.cancel()
        if (entry == null) return
        rowJob = scope.launch {
            val fresh = repository.dao.getTrackById(entry.track.id) ?: return@launch
            if (fresh == entry.track || queue.current?.uid != entry.uid) return@launch
            setQueue(queue.withTrack(entry.uid, fresh))
            applyOutput()
        }
    }

    private fun flushPlay(completed: Boolean, skipped: Boolean) {
        val heardMs = listenClock.take()
        val started = startedAtSec
        startedAtSec = nowSec()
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

    private fun setPlaying(playing: Boolean) {
        if (_state.value.isPlaying == playing) return
        _state.update { it.copy(isPlaying = playing) }
        publishPresence()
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
        DiscordPresence.show(context, prefs.discordAppId, track, cover, playerPositionMs(), cur.speed)
        if (cover == null && prefs.discordCovers) findCover(track)
    }

    private fun findCover(track: TrackEntity) {
        if (coverTrackId == track.id && coverJob?.isActive == true) return
        coverJob?.cancel()
        coverTrackId = track.id
        foundCover = null
        if (!DiscordPresence.isAvailable(context, repository.prefs.discordAppId)) return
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
            if (recovery.isFirstFailure) _errors.tryEmit(messageFor(failure, entry.track))
            when (step) {
                is RecoveryStep.Retry -> {
                    delay(step.delayMs)
                    awaitSeekable(player.currentMediaItem)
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
            repository.dao.getTrackById(entry.track.id)?.let { buildMediaItem(it) }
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

    private fun messageFor(failure: PlaybackFailure, track: TrackEntity): String = when (failure) {
        PlaybackFailure.NETWORK -> "No connection to the server"
        PlaybackFailure.SIGNED_OUT -> "Server session expired"
        PlaybackFailure.CERTIFICATE -> "Server certificate not trusted"
        else -> "Can't play ${track.title}"
    }

    // Queue commands

    fun playList(tracks: List<TrackEntity>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        setQueue(PlayQueue.of(tracks, startIndex, queue.shuffle))
        startQueue(0L)
    }

    fun playShuffled(tracks: List<TrackEntity>) {
        if (tracks.isEmpty()) return
        store.shuffle = true
        setQueue(PlayQueue.of(tracks, tracks.indices.random(), shuffle = true))
        host.value?.player?.shuffleModeEnabled = true
        startQueue(0L)
    }

    fun clearQueue() {
        flushPlay(completed = false, skipped = false)
        heardEntry = null
        loadJob?.cancel()
        retryJob?.cancel()
        cancelPendingSeek()
        isLoaded = false
        host.value?.player?.run {
            stop()
            clearMediaItems()
        }
        setQueue(PlayQueue(shuffle = queue.shuffle))
        _position.value = PlaybackPosition()
        savePosition()
        loadDetails()
        setPlaying(false)
        publishPresence()
    }

    fun clearRemotePlayback() {
        if (queue.entries.any { it.track.source == "remote" }) clearQueue()
    }

    fun enqueue(track: TrackEntity) = insert(track) { queue.append(track) }

    fun playNext(track: TrackEntity) = insert(track) { queue.insertNext(track) }

    private fun insert(track: TrackEntity, edit: () -> PlayQueue) {
        if (queue.entries.isEmpty()) {
            playList(listOf(track), 0)
            return
        }
        val player = player
        if (player == null) {
            setQueue(edit())
            return
        }
        val item = buildMediaItem(track)
        if (item == null) {
            _errors.tryEmit("Can't play ${track.title}")
            return
        }
        val before = queue.entries
        setQueue(edit())
        val index = queue.entries.indices.first { before.getOrNull(it)?.uid != queue.entries[it].uid }
        player.addMediaItem(index, item)
        applyOutput()
    }

    fun moveQueueItem(from: Int, to: Int) {
        val moved = queue.move(from, to)
        if (moved === queue) return
        setQueue(moved)
        player?.moveMediaItem(from, to)
        savePosition()
    }

    fun removeFromQueue(index: Int) {
        if (index !in queue.entries.indices) return
        if (queue.entries.size == 1) {
            clearQueue()
            return
        }
        val removesCurrent = index == queue.currentIndex
        setQueue(queue.remove(index))
        val player = player
        if (player != null) {
            // Removing the current item makes the listener start the next track.
            player.removeMediaItem(index)
            savePosition()
        } else if (removesCurrent) {
            _position.value = PlaybackPosition(0L, queue.current?.track?.durationMs ?: 0L)
            savePosition()
            loadDetails()
        }
    }

    fun toggleShuffle() = setShuffle(!queue.shuffle)

    private fun setShuffle(enabled: Boolean) {
        if (enabled == queue.shuffle) return
        store.shuffle = enabled
        val old = queue
        setQueue(old.withShuffle(enabled))
        host.value?.player?.shuffleModeEnabled = enabled
        player?.let { player ->
            // Swaps everything around the current item, which keeps playing.
            val itemByUid = old.entries.withIndex().associate { (i, entry) -> entry.uid to player.getMediaItemAt(i) }
            val items = queue.entries.map { itemByUid.getValue(it.uid) }
            player.replaceMediaItems(old.currentIndex + 1, items.size, items.subList(queue.currentIndex + 1, items.size))
            player.replaceMediaItems(0, old.currentIndex, items.subList(0, queue.currentIndex))
        }
        savePosition()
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
        if (Util.shouldShowPlayButton(host.player)) {
            forgetFailures()
            play(host)
        } else {
            host.player.pause()
        }
    }

    fun next() {
        val player = player
        if (player == null) {
            startAt(queue.nextIndex(wrap = _state.value.repeatMode == RepeatMode.ALL))
        } else if (player.hasNextMediaItem()) {
            navigate(player) { seekToNextMediaItem() }
        }
    }

    fun prev() {
        val player = player
        val restart = (player?.currentPosition ?: _position.value.positionMs) > RESTART_THRESHOLD_MS
        when {
            player == null && restart -> startAt(queue.currentIndex)
            player == null -> startAt(queue.previousIndex(wrap = _state.value.repeatMode == RepeatMode.ALL))
            restart || !player.hasPreviousMediaItem() -> navigate(player) { seekTo(0L) }
            else -> navigate(player) { seekToPreviousMediaItem() }
        }
    }

    fun jumpToQueueIndex(index: Int) {
        if (index !in queue.entries.indices) return
        val player = player
        if (player == null) {
            startAt(index)
        } else {
            navigate(player) { seekTo(index, 0L) }
            player.play()
        }
    }

    private fun startAt(index: Int?) {
        setQueue(queue.withCurrent(index ?: return))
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
        val title = queue.current?.track?.title
        seekJob = scope.launch {
            val isWhole = EncodedStream.awaitWholeFile(repository.api.httpClient, uri)
            ensureActive()
            val targetMs = pendingSeekMs ?: return@launch
            pendingSeekMs = null
            if (isWhole) {
                reloadCurrent(player, item.buildUpon().setUri(EncodedStream.whole(uri)).build(), targetMs)
            } else {
                _errors.tryEmit("Can't seek in $title")
                publishPosition()
            }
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

    // Sound

    private fun attachEffects(audioSessionId: Int) {
        effects.attach(audioSessionId)
        _state.update { it.copy(eqBands = effects.bands, eqAvailable = effects.isAvailable) }
        applyOutput()
    }

    /** Sets the Even Volume gain for the current track and keeps Wi-Fi awake only for streams. */
    private fun applyOutput() {
        val player = host.value?.player ?: return
        player.volume = effects.applyGain(queue.current?.track?.replayGainDb?.takeIf { _state.value.evenVolume })
        val upcoming = listOf(player.currentMediaItemIndex, player.nextMediaItemIndex)
            .filter { it in 0 until player.mediaItemCount }
            .map { player.getMediaItemAt(it).localConfiguration?.uri?.scheme }
        player.setWakeMode(
            if (upcoming.any { it == "http" || it == "https" }) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL,
        )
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
        setEvenVolume(prefs.evenVolume)
        setSpeed(prefs.playbackSpeed)
        setEqEnabled(prefs.eqEnabled)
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
        private const val WAVEFORM_ATTEMPTS = 3
        private const val WAVEFORM_RETRY_MS = 15_000L
        private const val SMALL_QUEUE = 100
    }
}
