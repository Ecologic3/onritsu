package app.onritsu.android.player

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.onritsu.android.data.AudioMath
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.TrackGrouping
import app.onritsu.android.data.api.LyricsResponseDto
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.rpc.DiscordPresence
import app.onritsu.android.widget.OnritsuWidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class RepeatMode { OFF, ALL, ONE }

data class PlaybackUiState(
    val queue: List<TrackEntity> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffle: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val speed: Float = 1.0f,
    val evenVolume: Boolean = true,
    val eqEnabled: Boolean = false,
    val eqBands: List<EqBandInfo> = emptyList(),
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

class PlaybackManager(
    private val context: Context,
    private val repository: MusicRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val effects = AudioEffectsManager()

    private val _state = MutableStateFlow(
        PlaybackUiState(
            speed = repository.prefs.playbackSpeed,
            evenVolume = repository.prefs.evenVolume,
            eqEnabled = repository.prefs.eqEnabled,
        ),
    )
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    val position: StateFlow<PlaybackPosition> = _state
        .map { PlaybackPosition(it.positionMs, it.durationMs) }
        .stateIn(scope, SharingStarted.Eagerly, PlaybackPosition())

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Playback failures, one short line each. */
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    private var exoPlayer: ExoPlayer? = null
    private var pendingQueue: Pair<List<TrackEntity>, Int>? = null
    private var tickerJob: Job? = null
    private var sleepJob: Job? = null

    private var playStartedAtSec: Long = 0L
    private var listenedMs: Long = 0L
    private var lastTickMs: Long = 0L

    private fun publishPresenceAndNowPlaying() {
        val cur = _state.value
        val track = cur.currentTrack
        if (cur.isPlaying && track != null && repository.prefs.discordRpcEnabled) {
            DiscordPresence.show(context, repository.prefs.discordAppId, track, cur.positionMs, cur.speed)
        } else {
            DiscordPresence.clear(context)
        }
        scope.launch {
            repository.reportNowPlaying(track, cur.positionMs, cur.speed, cur.isPlaying)
            OnritsuWidgetUpdater.refresh(context)
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.update { it.copy(isPlaying = isPlaying) }
            if (isPlaying) {
                lastTickMs = System.currentTimeMillis()
                startTicker()
            } else {
                lastTickMs = 0L
            }
            publishPresenceAndNowPlaying()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val player = exoPlayer ?: return
            val prevTrack = _state.value.currentTrack
            if (prevTrack != null) {
                val completed = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                val skipped = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                flushPlayEvent(prevTrack, completed, skipped)
            }

            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && _state.value.sleepEndOfTrack) {
                player.pause()
                _state.update { it.copy(sleepEndOfTrack = false) }
            }

            val newIdx = player.currentMediaItemIndex
            _state.update {
                it.copy(
                    currentIndex = newIdx,
                    positionMs = 0L,
                    durationMs = it.queue.getOrNull(newIdx)?.durationMs ?: player.duration.coerceAtLeast(0L),
                )
            }
            playStartedAtSec = System.currentTimeMillis() / 1000L
            listenedMs = 0L
            onTrackChanged(_state.value.currentTrack)
            publishPresenceAndNowPlaying()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val player = exoPlayer ?: return
            if (playbackState == Player.STATE_READY) {
                attachEffects(player)
                val dur = player.duration.takeIf { it > 0L } ?: _state.value.currentTrack?.durationMs ?: 0L
                _state.update { it.copy(durationMs = dur) }
            } else if (playbackState == Player.STATE_ENDED) {
                _state.value.currentTrack?.let { flushPlayEvent(it, completed = true, skipped = false) }
                publishPresenceAndNowPlaying()
            }
        }
    }

    @OptIn(UnstableApi::class)
    internal fun bindServicePlayer(player: ExoPlayer) {
        exoPlayer = player
        player.addListener(listener)
        player.playbackParameters = PlaybackParameters(_state.value.speed)
        attachEffects(player)

        pendingQueue?.let { (tracks, startIdx) ->
            pendingQueue = null
            loadIntoExoPlayer(player, tracks, startIdx, autoplay = true)
        }
    }

    internal fun unbindServicePlayer() {
        tickerJob?.cancel()
        exoPlayer?.removeListener(listener)
        exoPlayer = null
        effects.release()
    }

    @OptIn(UnstableApi::class)
    private fun attachEffects(player: ExoPlayer) {
        val bands = effects.attach(
            audioSessionId = player.audioSessionId,
            eqEnabled = _state.value.eqEnabled,
            savedLevelsMb = repository.prefs.eqBandLevelsMb,
        )
        _state.update { it.copy(eqBands = bands) }
        val scale = effects.applyEvenVolume(_state.value.evenVolume, _state.value.currentTrack?.replayGainDb)
        player.volume = scale
    }

    private fun ensureServiceStarted() {
        runCatching {
            context.startService(Intent(context, OnritsuPlaybackService::class.java))
        }
    }

    private fun buildMediaItem(track: TrackEntity): MediaItem? {
        val uri = repository.resolveAudioSourceUri(track) ?: return null
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
        repository.resolveArtworkUri(track)?.let { metaBuilder.setArtworkUri(it) }
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(uri)
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    fun playList(tracks: List<TrackEntity>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        val safeIdx = startIndex.coerceIn(0, tracks.lastIndex)
        _state.value.currentTrack?.let { flushPlayEvent(it, completed = false, skipped = true) }
        ensureServiceStarted()
        val player = exoPlayer
        if (player == null) {
            pendingQueue = tracks to safeIdx
            _state.update { it.copy(queue = tracks, currentIndex = safeIdx) }
            return
        }
        loadIntoExoPlayer(player, tracks, safeIdx, autoplay = true)
    }

    fun playShuffled(tracks: List<TrackEntity>) {
        if (tracks.isEmpty()) return
        val shuffled = tracks.shuffled()
        exoPlayer?.shuffleModeEnabled = true
        _state.update { it.copy(shuffle = true) }
        playList(shuffled, 0)
    }

    fun clearQueue() {
        _state.value.currentTrack?.let { flushPlayEvent(it, completed = false, skipped = false) }
        pendingQueue = null
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        DiscordPresence.clear(context)
        _state.update {
            it.copy(
                queue = emptyList(),
                currentIndex = -1,
                isPlaying = false,
                positionMs = 0L,
                durationMs = 0L,
                waveformPeaks = null,
                lyrics = null,
                lyricsLoading = false,
            )
        }
        scope.launch {
            repository.reportNowPlaying(null, 0L, _state.value.speed, false)
            OnritsuWidgetUpdater.refresh(context)
        }
    }

    private fun loadIntoExoPlayer(
        player: ExoPlayer,
        tracks: List<TrackEntity>,
        startIndex: Int,
        autoplay: Boolean,
    ) {
        val validPairs = tracks.mapNotNull { track ->
            val item = buildMediaItem(track) ?: return@mapNotNull null
            track to item
        }
        if (validPairs.isEmpty()) return

        val filteredTracks = validPairs.map { it.first }
        val items = validPairs.map { it.second }
        val targetIdx = TrackGrouping.mapStartIndexAfterFilter(tracks, filteredTracks, startIndex)

        _state.update {
            it.copy(
                queue = filteredTracks,
                currentIndex = targetIdx,
                positionMs = 0L,
                durationMs = filteredTracks[targetIdx].durationMs,
            )
        }
        playStartedAtSec = System.currentTimeMillis() / 1000L
        listenedMs = 0L

        player.setMediaItems(items, targetIdx, 0L)
        player.playbackParameters = PlaybackParameters(_state.value.speed)
        player.prepare()
        if (autoplay) player.play()
        onTrackChanged(filteredTracks[targetIdx])
        publishPresenceAndNowPlaying()
    }

    fun enqueue(track: TrackEntity) {
        val player = exoPlayer
        if (player == null) {
            val pending = pendingQueue
            if (pending != null) {
                val updated = pending.first + track
                pendingQueue = updated to pending.second
                _state.update { it.copy(queue = updated) }
            } else {
                playList(listOf(track), 0)
            }
            return
        }
        if (_state.value.queue.isEmpty()) {
            playList(listOf(track), 0)
            return
        }
        val item = buildMediaItem(track) ?: return
        player.addMediaItem(item)
        _state.update { it.copy(queue = it.queue + track) }
    }

    fun playNext(track: TrackEntity) {
        val player = exoPlayer
        val cur = _state.value
        if (player == null || cur.queue.isEmpty() || cur.currentIndex !in cur.queue.indices) {
            playList(listOf(track), 0)
            return
        }
        val item = buildMediaItem(track) ?: return
        val insertAt = (cur.currentIndex + 1).coerceIn(0, cur.queue.size)
        player.addMediaItem(insertAt, item)
        _state.update { s ->
            val next = s.queue.toMutableList().apply { add(insertAt.coerceIn(0, size), track) }
            s.copy(queue = next)
        }
    }

    fun moveQueueItem(from: Int, to: Int) {
        val player = exoPlayer ?: return
        val cur = _state.value
        if (from == to || from !in cur.queue.indices || to !in cur.queue.indices) return
        player.moveMediaItem(from, to)
        _state.update { s ->
            val next = s.queue.toMutableList()
            val moved = next.removeAt(from)
            next.add(to, moved)
            s.copy(queue = next, currentIndex = player.currentMediaItemIndex)
        }
    }

    fun jumpToQueueIndex(index: Int) {
        val player = exoPlayer ?: return
        if (index !in _state.value.queue.indices) return
        player.seekTo(index, 0L)
        player.play()
    }

    fun removeFromQueue(index: Int) {
        val player = exoPlayer ?: return
        if (index !in _state.value.queue.indices) return
        player.removeMediaItem(index)
        _state.update { s ->
            val next = s.queue.filterIndexed { i, _ -> i != index }
            s.copy(queue = next, currentIndex = player.currentMediaItemIndex)
        }
    }

    fun togglePlayPause() {
        val player = exoPlayer
        if (player == null) {
            val q = _state.value.queue
            if (q.isNotEmpty()) {
                playList(q, _state.value.currentIndex.coerceAtLeast(0))
            }
            return
        }
        if (player.isPlaying) player.pause() else player.play()
    }

    fun next() {
        val player = exoPlayer ?: return
        if (player.hasNextMediaItem()) player.seekToNextMediaItem()
    }

    fun prev() {
        val player = exoPlayer ?: return
        if (player.currentPosition > 3_000L) {
            player.seekTo(0L)
            _state.update { it.copy(positionMs = 0L) }
            publishPresenceAndNowPlaying()
        } else if (player.hasPreviousMediaItem()) {
            player.seekToPreviousMediaItem()
        }
    }

    fun seekTo(ms: Long) {
        val player = exoPlayer ?: return
        val duration = _state.value.durationMs
        val clamped = if (duration > 0L) ms.coerceIn(0L, duration) else ms.coerceAtLeast(0L)
        player.seekTo(clamped)
        _state.update { it.copy(positionMs = clamped) }
        publishPresenceAndNowPlaying()
    }

    fun toggleShuffle() {
        val next = !_state.value.shuffle
        exoPlayer?.shuffleModeEnabled = next
        _state.update { it.copy(shuffle = next) }
    }

    fun cycleRepeat() {
        val next = when (_state.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        exoPlayer?.repeatMode = when (next) {
            RepeatMode.OFF -> Player.REPEAT_MODE_OFF
            RepeatMode.ALL -> Player.REPEAT_MODE_ALL
            RepeatMode.ONE -> Player.REPEAT_MODE_ONE
        }
        _state.update { it.copy(repeatMode = next) }
    }

    fun setSpeed(raw: Float) {
        val snapped = AudioMath.snapSpeed(raw)
        repository.prefs.playbackSpeed = snapped
        exoPlayer?.playbackParameters = PlaybackParameters(snapped)
        _state.update { it.copy(speed = snapped) }
        publishPresenceAndNowPlaying()
    }

    fun setEvenVolume(enabled: Boolean) {
        repository.prefs.evenVolume = enabled
        _state.update { it.copy(evenVolume = enabled) }
        val scale = effects.applyEvenVolume(enabled, _state.value.currentTrack?.replayGainDb)
        exoPlayer?.volume = scale
    }

    fun setEqEnabled(enabled: Boolean) {
        repository.prefs.eqEnabled = enabled
        effects.setEqEnabled(enabled)
        _state.update { it.copy(eqEnabled = enabled) }
    }

    fun setEqBand(index: Int, levelMb: Int) {
        val updated = effects.setBandLevel(index, levelMb)
        repository.prefs.eqBandLevelsMb = updated.map { it.levelMb }
        _state.update { it.copy(eqBands = updated) }
    }

    fun applyEqPreset(presetName: String) {
        val updated = effects.applyPreset(presetName)
        val enabled = presetName != "Flat"
        repository.prefs.eqEnabled = enabled
        repository.prefs.eqBandLevelsMb = updated.map { it.levelMb }
        _state.update { it.copy(eqEnabled = enabled, eqBands = updated) }
    }

    fun setSleepTimer(minutes: Int?, endOfTrack: Boolean = false) {
        sleepJob?.cancel()
        if (endOfTrack) {
            _state.update { it.copy(sleepRemainingSec = 0, sleepEndOfTrack = true, sleepPresetMins = null) }
            return
        }
        if (minutes == null || minutes <= 0) {
            _state.update { it.copy(sleepRemainingSec = 0, sleepEndOfTrack = false, sleepPresetMins = null) }
            return
        }
        val totalSecs = minutes * 60
        _state.update { it.copy(sleepRemainingSec = totalSecs, sleepEndOfTrack = false, sleepPresetMins = minutes) }
        sleepJob = scope.launch {
            var rem = totalSecs
            while (rem > 0) {
                delay(1_000L)
                rem--
                _state.update { it.copy(sleepRemainingSec = rem) }
            }
            exoPlayer?.pause()
            _state.update { it.copy(sleepRemainingSec = 0, sleepPresetMins = null) }
        }
    }

    fun onDiscordRpcSettingsChanged() {
        publishPresenceAndNowPlaying()
    }

    fun clearRemotePlayback() {
        val cur = _state.value
        val hasRemote = cur.queue.any { it.source == "remote" }
        if (!hasRemote) return
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        DiscordPresence.clear(context)
        _state.update {
            it.copy(
                queue = emptyList(),
                currentIndex = -1,
                isPlaying = false,
                positionMs = 0L,
                durationMs = 0L,
                waveformPeaks = null,
                lyrics = null,
            )
        }
        scope.launch { OnritsuWidgetUpdater.refresh(context) }
    }

    fun reloadLyrics() {
        val track = _state.value.currentTrack ?: return
        loadLyrics(track)
    }

    private fun onTrackChanged(track: TrackEntity?) {
        val scale = effects.applyEvenVolume(_state.value.evenVolume, track?.replayGainDb)
        exoPlayer?.volume = scale

        if (track == null) {
            _state.update { it.copy(waveformPeaks = null, lyrics = null, lyricsLoading = false) }
            return
        }

        _state.update { it.copy(waveformPeaks = null) }
        scope.launch {
            val peaks = repository.fetchWaveform(track)
            if (_state.value.currentTrack?.id == track.id) {
                _state.update { it.copy(waveformPeaks = peaks) }
            }
        }
        loadLyrics(track)
        scope.launch { OnritsuWidgetUpdater.refresh(context) }
    }

    private fun loadLyrics(track: TrackEntity) {
        _state.update { it.copy(lyrics = null, lyricsLoading = true) }
        scope.launch {
            val lyr = repository.fetchLyrics(track)
            if (_state.value.currentTrack?.id == track.id) {
                _state.update { it.copy(lyrics = lyr, lyricsLoading = false) }
            }
        }
    }

    private fun flushPlayEvent(track: TrackEntity, completed: Boolean, skipped: Boolean) {
        val listened = listenedMs
        listenedMs = 0L
        if (listened < 8_000L) return
        val started = playStartedAtSec.takeIf { it > 0L } ?: (System.currentTimeMillis() / 1000L)
        scope.launch {
            repository.recordPlay(
                track = track,
                startedAtSec = started,
                listenedMs = listened,
                durationMs = track.durationMs,
                completed = completed,
                skipped = skipped,
            )
        }
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (true) {
                val player = exoPlayer
                if (player == null || !player.isPlaying) break
                val now = System.currentTimeMillis()
                if (lastTickMs > 0L) {
                    listenedMs += (now - lastTickMs).coerceAtMost(2_000L)
                }
                lastTickMs = now
                val pos = player.currentPosition.coerceAtLeast(0L)
                val dur = player.duration.takeIf { it > 0L } ?: _state.value.durationMs
                _state.update { it.copy(positionMs = pos, durationMs = dur) }
                delay(400L)
            }
        }
    }
}
