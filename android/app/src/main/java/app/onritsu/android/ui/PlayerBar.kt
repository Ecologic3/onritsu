package app.onritsu.android.ui

import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.PlaybackManager
import app.onritsu.android.player.PlaybackPosition
import app.onritsu.android.player.PlaybackUiState
import app.onritsu.android.player.RepeatMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.animation.core.RepeatMode as AnimationRepeat

private val SLIDER_FROM = 1100.dp
private val SLIDER_WIDTH = 92.dp

/** The seven buttons of 44, the one to close and the gaps between the groups. */
private val BUTTONS_WIDTH = 396.dp
private val WAVE_MIN_WIDTH = 160.dp

@Composable
internal fun PlayerBar(shell: Shell, track: TrackEntity, onOpenEqualizer: () -> Unit) {
    if (LocalWide.current) WideBar(shell, track, onOpenEqualizer) else NarrowBar(shell, track)
}

@Composable
private fun NarrowBar(shell: Shell, track: TrackEntity) {
    val playback = shell.model.playback
    val state by playback.state.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth()) {
        ProgressLine(playback.position)
        val taps = remember { MutableInteractionSource() }
        Row(Modifier.heightIn(min = 60.dp).indication(taps, LocalIndication.current), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .clickable(taps, indication = null, onClickLabel = "Now playing", role = Role.Button, onClick = shell::showNowPlaying)
                    .heightIn(min = 60.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Cover(remember(track) { shell.model.repository.resolveCoverModel(track) }, Modifier.size(44.dp))
                TrackText(track, Modifier.weight(1f))
            }
            IconAction(Glyph.PREV, "Previous", onClick = playback::prev, tint = colors.text)
            PlayAction(state, playback)
            IconAction(Glyph.NEXT, "Next", onClick = playback::next, tint = colors.text)
            CloseAction(playback)
        }
    }
}

@Composable
private fun WideBar(shell: Shell, track: TrackEntity, onOpenEqualizer: () -> Unit) {
    val playback = shell.model.playback
    val state by playback.state.collectAsStateWithLifecycle()
    val scrub = rememberScrub(playback.position)
    val volume = rememberDeviceVolume()
    val colors = colors
    BoxWithConstraints(Modifier.fillMaxWidth().lineAbove(colors)) {
        val hasSlider = maxWidth > SLIDER_FROM
        val buttons = if (hasSlider) BUTTONS_WIDTH + SLIDER_WIDTH else BUTTONS_WIDTH
        val titleWidth = (maxWidth - buttons - WAVE_MIN_WIDTH).coerceIn(180.dp, 330.dp)
        Row(Modifier.fillMaxWidth().heightIn(min = 92.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .width(titleWidth)
                    .clickable(onClickLabel = "Now playing", role = Role.Button, onClick = shell::showNowPlaying)
                    .padding(end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Cover(remember(track) { shell.model.repository.resolveCoverModel(track) }, Modifier.size(92.dp), radius = 0.dp, glyphSize = 30.dp)
                TrackText(track, Modifier.weight(1f))
            }
            Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(Glyph.PREV, "Previous", onClick = playback::prev, tint = colors.text)
                PlayAction(state, playback)
                IconAction(Glyph.NEXT, "Next", onClick = playback::next, tint = colors.text)
            }
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PositionText(scrub)
                Waveform(state.waveformPeaks, scrub, onSeekMs = playback::seekTo, modifier = Modifier.weight(1f).height(56.dp))
                Line(formatMs(scrub.durationMs), size = 13.sp, color = colors.muted, digits = true)
            }
            Spacer(Modifier.width(10.dp))
            ShuffleAction(state.shuffle, playback)
            RepeatAction(state.repeatMode, playback)
            IconAction(Glyph.EQ, "Equalizer", onClick = onOpenEqualizer, active = state.eqEnabled)
            IconAction(
                if (volume.isMuted) Glyph.MUTE else Glyph.VOL,
                if (volume.isMuted) "Unmute" else "Mute",
                onClick = volume::toggleMute,
            )
            if (hasSlider) {
                RangeBar(
                    value = if (volume.isMuted) 0f else volume.level.toFloat(),
                    range = 0f..volume.highest.toFloat(),
                    onChange = { volume.change(it) },
                    label = "Volume",
                    text = "${volume.level * 100 / volume.highest.coerceAtLeast(1)}%",
                    modifier = Modifier.size(SLIDER_WIDTH, 44.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            CloseAction(playback)
        }
    }
}

@Composable
private fun TrackText(track: TrackEntity, modifier: Modifier) {
    Column(modifier) {
        Line(track.title, weight = FontWeight.Medium)
        Line(track.artist, size = 13.sp, color = colors.muted)
    }
}

@Composable
private fun PlayAction(state: PlaybackUiState, playback: PlaybackManager) {
    IconAction(
        if (state.isPlaying) Glyph.PAUSE else Glyph.PLAY,
        if (state.isPlaying) "Pause" else "Play",
        onClick = playback::togglePlayPause,
        modifier = Modifier.pulse(state.isBuffering),
        size = 32.dp,
        tint = colors.text,
    )
}

/** Fades out and in again while a song takes long to arrive. */
@Composable
internal fun Modifier.pulse(isWaiting: Boolean): Modifier {
    val opacity = remember { Animatable(1f) }
    LaunchedEffect(isWaiting) {
        opacity.snapTo(1f)
        // Without animations it would end at one of the two.
        if (!isWaiting || currentCoroutineContext()[MotionDurationScale]?.scaleFactor == 0f) return@LaunchedEffect
        delay(400)
        opacity.animateTo(0.35f, infiniteRepeatable(tween(1_000), AnimationRepeat.Reverse))
    }
    return graphicsLayer { alpha = opacity.value }
}

@Composable
private fun CloseAction(playback: PlaybackManager) {
    IconAction(Glyph.CLOSE, "Close player", onClick = playback::clearQueue, target = 48.dp)
}

@Composable
internal fun ShuffleAction(isOn: Boolean, playback: PlaybackManager, target: Dp = 44.dp) {
    IconAction(Glyph.SHUFFLE, if (isOn) "Shuffle on" else "Shuffle off", onClick = playback::toggleShuffle, target = target, active = isOn)
}

@Composable
internal fun RepeatAction(mode: RepeatMode, playback: PlaybackManager, target: Dp = 44.dp) {
    IconAction(
        if (mode == RepeatMode.ONE) Glyph.ONE else Glyph.REPEAT,
        when (mode) {
            RepeatMode.OFF -> "Repeat off"
            RepeatMode.ALL -> "Repeat all"
            RepeatMode.ONE -> "Repeat one"
        },
        onClick = playback::cycleRepeat,
        target = target,
        active = mode != RepeatMode.OFF,
    )
}

/** Reads the position while drawing, so a tick redraws two rectangles and recomposes nothing. */
@Composable
private fun ProgressLine(position: StateFlow<PlaybackPosition>) {
    val current = position.collectAsStateWithLifecycle()
    val colors = colors
    Spacer(
        Modifier.fillMaxWidth().height(2.dp).drawBehind {
            drawRect(colors.idle)
            val played = playedFraction(current.value.positionMs, current.value.durationMs)
            drawRect(colors.accent, size = Size(size.width * played, size.height))
        },
    )
}

/** The volume of the phone or tablet, which its own keys change as well. */
@Stable
private class DeviceVolume(context: Context) {
    private val audio = context.getSystemService<AudioManager>()
    val highest = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
    var level by mutableIntStateOf(0)
        private set
    var isMuted by mutableStateOf(false)
        private set

    init {
        refresh()
    }

    fun refresh() {
        level = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        isMuted = audio?.isStreamMute(AudioManager.STREAM_MUSIC) == true
    }

    fun change(target: Float) {
        val next = Math.round(target)
        // Do Not Disturb can forbid it.
        if (next != level || isMuted) runCatching { audio?.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0) }
        refresh()
    }

    fun toggleMute() {
        runCatching { audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0) }
        refresh()
    }
}

@Composable
private fun rememberDeviceVolume(): DeviceVolume {
    val context = LocalContext.current
    val volume = remember(context) { DeviceVolume(context) }
    DisposableEffect(volume) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = volume.refresh()
        }
        context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }
    return volume
}
