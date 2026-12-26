package app.onritsu.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.AudioMath
import app.onritsu.android.data.api.SyncedLineDto
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.EqBandInfo
import app.onritsu.android.player.EqModel
import app.onritsu.android.player.PlaybackUiState
import kotlin.math.roundToInt
import java.util.Locale
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withTimeoutOrNull

/** What is open below the tools of Now playing. */
enum class PlayerPanel { NONE, SPEED, EQUALIZER }

private val WIDE_GAP = 56.dp
private val KEY_SIZE = 52.dp
private const val EQ_STEP_MB = 50

@Composable
internal fun NowPlayingScreen(
    shell: Shell,
    track: TrackEntity,
    panel: PlayerPanel,
    onPanel: (PlayerPanel) -> Unit,
    showLyrics: Boolean,
    onLyrics: (Boolean) -> Unit,
) {
    val state by shell.model.playback.state.collectAsStateWithLifecycle()
    val queue = shell.queue
    val wide = LocalWide.current
    val colors = colors

    Column(
        Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(colors.bg)
                drawRect(Brush.verticalGradient(0f to colors.glow, 0.85f to colors.bg))
            }
            .safeDrawingPadding(),
    ) {
        TopRow(shell, track)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val scroll = rememberScrollState()
            LaunchedEffect(panel) {
                if (panel == PlayerPanel.NONE) return@LaunchedEffect
                // The panel has its height only after the next layout, the bands of the equalizer can take longer.
                withTimeoutOrNull(1_000) { snapshotFlow { scroll.maxValue }.collectLatest { scroll.animateScrollTo(it) } }
            }
            val size = LocalWindowInfo.current.containerSize
            val window = with(LocalDensity.current) { size.height.toDp() }
            val onItsSide = size.width > size.height && (!wide || window <= 480.dp)
            val cover: @Composable (Modifier) -> Unit = { modifier -> CoverArt(shell, track, state, showLyrics, modifier) }
            val controls: @Composable (Modifier) -> Unit = { modifier ->
                Controls(shell, track, state, queue, modifier, onItsSide, panel, onPanel, showLyrics, onLyrics)
            }
            val openPanel: @Composable () -> Unit = {
                when (panel) {
                    PlayerPanel.NONE -> Unit
                    PlayerPanel.SPEED -> SpeedPanel(state.speed, onSpeed = shell.model.playback::setSpeed)
                    PlayerPanel.EQUALIZER -> EqualizerPanel(shell.model, state)
                }
            }
            if (wide || onItsSide) {
                val side = if (onItsSide) min(maxWidth * 0.38f, maxHeight - 34.dp) else min(maxWidth * 0.46f, window * 0.64f)
                Row(
                    Modifier
                        .verticalScroll(scroll)
                        .heightIn(min = maxHeight)
                        .fillMaxWidth()
                        .padding(
                            if (onItsSide) PaddingValues(start = 20.dp, end = 20.dp, bottom = 14.dp) else PaddingValues(start = 32.dp, end = 32.dp, bottom = 40.dp),
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (onItsSide) 24.dp else WIDE_GAP, Alignment.CenterHorizontally),
                ) {
                    cover(Modifier.size(side))
                    Column(Modifier.weight(1f, fill = false).widthIn(max = 520.dp)) {
                        controls(Modifier)
                        openPanel()
                    }
                }
            } else {
                Upright(
                    height = maxHeight - 18.dp,
                    highestCover = window * 0.52f,
                    modifier = Modifier.verticalScroll(scroll).padding(start = 20.dp, top = 4.dp, end = 20.dp, bottom = 14.dp),
                    cover = cover,
                    controls = controls,
                    panel = openPanel,
                )
            }
        }
    }
}

/** The cover above the rest. It gets as small as it has to be for everything down to the tools to fit into [height]. */
@Composable
private fun Upright(
    height: Dp,
    highestCover: Dp,
    modifier: Modifier,
    cover: @Composable (Modifier) -> Unit,
    controls: @Composable (Modifier) -> Unit,
    panel: @Composable () -> Unit,
) {
    Layout(
        modifier = modifier,
        content = {
            cover(Modifier)
            controls(Modifier)
            Box { panel() }
        },
    ) { (coverPart, controlsPart, panelPart), constraints ->
        val width = constraints.maxWidth
        val wide = Constraints.fixedWidth(width)
        val below = controlsPart.measure(wide)
        val opened = panelPart.measure(wide)
        val gap = 20.dp.roundToPx()
        val room = height.roundToPx() - below.height - gap
        val side = minOf(width, highestCover.roundToPx(), room).coerceAtLeast(minOf(width, 120.dp.roundToPx()))
        val art = coverPart.measure(Constraints.fixed(side, side))
        val content = side + gap + below.height + opened.height
        val space = (height.roundToPx() - content).coerceAtLeast(0) / 3
        layout(width, maxOf(content, height.roundToPx())) {
            art.place((width - side) / 2, space)
            below.place(0, space * 2 + side + gap)
            opened.place(0, space * 2 + side + gap + below.height)
        }
    }
}

@Composable
private fun TopRow(shell: Shell, track: TrackEntity) {
    val source = shell.queue.source
    // A playlist can have a new name since.
    val name = shell.playlists?.firstOrNull { Page.Playlist(it.id).key == source?.key }?.name ?: source?.name ?: Page.Fixed.QUEUE.label
    Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconAction(Glyph.DOWN, "Close", onClick = shell::back, tint = colors.text)
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
            Line("Playing from", size = 13.sp, color = colors.muted, align = TextAlign.Center)
            Line(name, weight = FontWeight.Medium, align = TextAlign.Center)
        }
        MenuButton(Glyph.MORE, "More", tint = colors.text) { shell.songMenu(track) }
    }
}

@Composable
private fun CoverArt(shell: Shell, track: TrackEntity, state: PlaybackUiState, showLyrics: Boolean, modifier: Modifier) {
    val colors = colors
    BoxWithConstraints(modifier) {
        Cover(
            remember(track) { shell.model.repository.resolveCoverModel(track) },
            Modifier.fillMaxSize(),
            radius = 4.dp,
            glyphSize = maxWidth * 0.25f,
        )
        if (showLyrics) {
            Box(Modifier.fillMaxSize().drawBehind { drawRect(colors.bg.copy(alpha = 0.88f)) }) {
                Lyrics(shell.model, state)
            }
        }
    }
}

@Composable
private fun Lyrics(model: MainViewModel, state: PlaybackUiState) {
    val lyrics = state.lyrics
    val plain = lyrics?.plain
    when {
        state.lyricsLoading -> LyricLine("Loading", Modifier.padding(24.dp))
        lyrics?.instrumental == true -> LyricLine("Instrumental", Modifier.padding(24.dp))
        lyrics != null && lyrics.synced.isNotEmpty() -> SyncedLyrics(model, lyrics.synced)
        !plain.isNullOrBlank() -> Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { LyricLine(plain) }
        else -> LyricLine("No lyrics", Modifier.padding(24.dp))
    }
}

@Composable
private fun LyricLine(text: String, modifier: Modifier = Modifier, active: Boolean = false) {
    Line(
        text,
        modifier,
        size = 19.sp,
        color = if (active) colors.accent else colors.muted,
        weight = if (active) FontWeight.Bold else null,
        maxLines = Int.MAX_VALUE,
    )
}

@Composable
private fun SyncedLyrics(model: MainViewModel, lines: List<SyncedLineDto>) {
    val position = model.playback.position.collectAsStateWithLifecycle()
    val activeIdx by remember(lines, position) {
        derivedStateOf { activeLyricIndex(lines, position.value.positionMs) }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(activeIdx, lines) {
        if (activeIdx >= 0 && !listState.isScrollInProgress) listState.animateScrollToCenter(activeIdx)
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(vertical = 16.dp)) {
        itemsIndexed(lines) { idx, line ->
            LyricLine(
                line.text.ifBlank { "♪" },
                Modifier
                    .fillMaxWidth()
                    .clickable { model.playback.seekTo((line.t * 1000.0).toLong()) }
                    .heightIn(min = 44.dp)
                    .wrapContentHeight(Alignment.CenterVertically)
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                active = idx == activeIdx,
            )
        }
    }
}

private suspend fun LazyListState.animateScrollToCenter(index: Int) {
    val visible = layoutInfo.visibleItemsInfo
    val line = visible.firstOrNull { it.index == index }?.size ?: visible.lastOrNull()?.size ?: 0
    animateScrollToItem(index, scrollOffset = -(layoutInfo.viewportSize.height - line) / 2)
}

@Composable
private fun Controls(
    shell: Shell,
    track: TrackEntity,
    state: PlaybackUiState,
    queue: PlayingQueue,
    modifier: Modifier,
    /** Less space and smaller parts, for a phone on its side. */
    isTight: Boolean,
    panel: PlayerPanel,
    onPanel: (PlayerPanel) -> Unit,
    showLyrics: Boolean,
    onLyrics: (Boolean) -> Unit,
) {
    val playback = shell.model.playback
    val scrub = rememberScrub(playback.position)
    val colors = colors
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Line(track.title, size = 25.sp, weight = FontWeight.Bold, lineHeight = 1.2.em)
                Line(track.artist, Modifier.padding(top = 3.dp), size = 17.sp, color = colors.accent)
                Line(track.album.orEmpty(), size = 14.sp, color = colors.muted)
            }
            IconAction(
                if (track.isFavorite) Glyph.FAVORITE else Glyph.HEART,
                if (track.isFavorite) "Remove from favorites" else "Add to favorites",
                onClick = { shell.model.toggleFavorite(track) },
                tint = if (track.isFavorite) colors.heart else colors.muted,
            )
        }
        Waveform(state.waveformPeaks, scrub, onSeekMs = playback::seekTo, modifier = Modifier.padding(top = if (isTight) 4.dp else 18.dp).fillMaxWidth().height(if (isTight) 40.dp else 56.dp))
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            PositionText(scrub)
            Line(formatMs(scrub.durationMs), size = 13.sp, color = colors.muted, digits = true)
        }
        Row(
            Modifier.fillMaxWidth().padding(top = if (isTight) 0.dp else 10.dp, bottom = if (isTight) 4.dp else 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ShuffleAction(state.shuffle, playback, target = KEY_SIZE)
            IconAction(Glyph.PREV, "Previous", onClick = playback::prev, size = 28.dp, target = KEY_SIZE, tint = colors.text)
            Box(
                Modifier
                    .size(if (isTight) 56.dp else 68.dp)
                    .clip(CircleShape)
                    .drawBehind { drawRect(colors.accent) }
                    .clickable(role = Role.Button, onClick = playback::togglePlayPause),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(
                    if (state.isPlaying) Glyph.PAUSE else Glyph.PLAY,
                    Modifier.pulse(state.isBuffering),
                    size = 36.dp,
                    tint = colors.onAccent,
                    label = if (state.isPlaying) "Pause" else "Play",
                )
            }
            IconAction(Glyph.NEXT, "Next", onClick = playback::next, size = 28.dp, target = KEY_SIZE, tint = colors.text)
            RepeatAction(state.repeatMode, playback, target = KEY_SIZE)
        }
        Tools(shell, state, queue, panel, onPanel, showLyrics, onLyrics)
    }
}

@Composable
private fun Tools(
    shell: Shell,
    state: PlaybackUiState,
    queue: PlayingQueue,
    panel: PlayerPanel,
    onPanel: (PlayerPanel) -> Unit,
    showLyrics: Boolean,
    onLyrics: (Boolean) -> Unit,
) {
    fun toggle(wanted: PlayerPanel) = onPanel(if (panel == wanted) PlayerPanel.NONE else wanted)
    val anchor = remember { MenuAnchor() }
    Row(Modifier.fillMaxWidth().lineAbove(colors)) {
        Tool(
            Glyph.SPEED,
            speedText(state.speed),
            isOn = state.speed != 1f || panel == PlayerPanel.SPEED,
            onClick = { toggle(PlayerPanel.SPEED) },
            name = "Speed",
            isOpen = panel == PlayerPanel.SPEED,
        )
        Tool(
            Glyph.SLEEP,
            sleepText(state),
            isOn = state.sleepEndOfTrack || state.sleepRemainingSec > 0,
            onClick = { shell.menus.show(anchor) { sleepMenu(shell.model) } },
            modifier = Modifier.menuAnchor(anchor),
            name = "Sleep",
        )
        Tool(Glyph.LYRICS, "Lyrics", isOn = showLyrics, onClick = { onLyrics(!showLyrics) }, isOpen = showLyrics)
        Tool(
            Glyph.EQ,
            "Equalizer",
            isOn = state.eqEnabled || panel == PlayerPanel.EQUALIZER,
            onClick = { toggle(PlayerPanel.EQUALIZER) },
            isOpen = panel == PlayerPanel.EQUALIZER,
        )
        Tool(Glyph.QUEUE, queue.place, isOn = false, onClick = { shell.open(Page.Fixed.QUEUE) }, name = "Queue")
    }
}

/** [name] is read out in front of a [text] that only shows a value, [isOpen] for tools that open something in place. */
@Composable
private fun RowScope.Tool(
    glyph: Glyph,
    text: String,
    isOn: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    name: String? = null,
    isOpen: Boolean? = null,
) {
    val color = if (isOn) colors.accent else colors.muted
    Column(
        modifier
            .weight(1f)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { if (isOpen != null) stateDescription = if (isOpen) "On" else "Off" }
            .padding(top = 11.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        GlyphIcon(glyph, tint = color, label = name?.takeIf { it != text })
        Line(text, size = 12.5.sp, color = color, digits = true, align = TextAlign.Center)
    }
}

private fun sleepText(state: PlaybackUiState): String = when {
    state.sleepEndOfTrack -> "End of song"
    state.sleepRemainingSec > 0 -> formatMs(state.sleepRemainingSec * 1000L)
    else -> "Sleep"
}

private fun sleepMenu(model: MainViewModel): ActionMenu {
    val state = model.playback.state.value
    val isOff = !state.sleepEndOfTrack && state.sleepRemainingSec == 0
    return ActionMenu(
        "Sleep timer",
        listOf(MenuEntry(null, "Off", isOff) { model.playback.setSleepTimer(null) }) +
            listOf(15, 30, 60).map { mins ->
                MenuEntry(null, "$mins min", !isOff && state.sleepPresetMins == mins) { model.playback.setSleepTimer(mins) }
            } +
            MenuEntry(null, "End of song", state.sleepEndOfTrack) { model.playback.setSleepTimer(null, endOfTrack = true) },
    )
}

@Composable
private fun SpeedPanel(speed: Float, onSpeed: (Float) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Line("0.5x", size = 14.sp, color = colors.muted, digits = true)
        RangeBar(
            value = speed,
            range = 0.5f..2f,
            onChange = {
                val next = AudioMath.snapSpeed(it)
                if (next != speed) onSpeed(next)
            },
            label = "Speed",
            text = speedText(speed),
            modifier = Modifier.weight(1f).height(44.dp),
        )
        Line("2x", size = 14.sp, color = colors.muted, digits = true)
    }
}

@Composable
private fun EqualizerPanel(model: MainViewModel, state: PlaybackUiState) {
    val playback = model.playback
    // Null until a player ran once, then the phone has told whether it has one.
    val isAvailable = state.eqAvailable != false
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        SwitchRow(
            label = "Equalizer",
            detail = if (isAvailable) null else "Not available",
            checked = isAvailable && state.eqEnabled,
            enabled = isAvailable,
            onCheckedChange = playback::setEqEnabled,
            sides = 0.dp,
        )
        if (!isAvailable) return@Column
        ChoiceRow(
            label = "Preset",
            options = EqModel.PRESETS.map { it to it },
            chosen = remember(state.eqBands) { state.eqBands.takeIf { it.isNotEmpty() }?.let { EqModel.presetOf(it) } },
            onChoose = playback::applyEqPreset,
            otherwise = if (state.eqBands.isEmpty()) "" else "Custom",
            sides = 0.dp,
        )
        if (state.eqBands.isEmpty()) return@Column
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            state.eqBands.forEach { band -> BandSlider(band, isMuted = !state.eqEnabled, onChange = { playback.setEqBand(band.index, it) }) }
        }
    }
}

@Composable
private fun RowScope.BandSlider(band: EqBandInfo, isMuted: Boolean, onChange: (Int) -> Unit) {
    val name = frequencyLabel(band.centerFreqHz)
    val level = levelLabel(band.levelMb)
    Column(
        Modifier.weight(1f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Line(level, size = 11.5.sp, color = colors.muted, digits = true)
        RangeBar(
            value = band.levelMb.toFloat(),
            range = band.minMb.toFloat()..band.maxMb.toFloat(),
            onChange = { onChange(((it / EQ_STEP_MB).roundToInt() * EQ_STEP_MB).coerceIn(band.minMb, band.maxMb)) },
            label = "$name Hz",
            text = "$level dB",
            modifier = Modifier.fillMaxWidth().height(110.dp),
            vertical = true,
            isMuted = isMuted,
        )
        Line(name, size = 11.5.sp, color = colors.muted, digits = true)
    }
}

/** For example "1.0x" or "1.25x". */
internal fun speedText(speed: Float): String = String.format(Locale.US, "%.2f", speed).removeSuffix("0") + "x"

/** For example "+3" or "-1.5". */
internal fun levelLabel(millibels: Int): String =
    if (millibels == 0) "0" else String.format(Locale.US, "%+.1f", millibels / 100f).removeSuffix(".0")

/** For example "230" or "3.6k". */
internal fun frequencyLabel(hz: Int): String =
    if (hz < 1000) "$hz" else String.format(Locale.US, "%.1f", hz / 1000f).removeSuffix(".0") + "k"
