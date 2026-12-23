package app.onritsu.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.AudioMath
import app.onritsu.android.data.api.SyncedLineDto
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.PlaybackUiState
import app.onritsu.android.player.RepeatMode
import coil.compose.AsyncImage
import java.util.Locale

private enum class PlayerTab(val label: String) {
    PLAYER("Play"),
    LYRICS("Lyrics"),
    QUEUE("Queue"),
    AUDIO("EQ"),
}

/** Also usable with an empty queue: every tab then shows its own empty state. */
@Composable
fun NowPlayingSheet(model: MainViewModel, onClose: () -> Unit) {
    val state by model.playback.state.collectAsStateWithLifecycle()
    var subTab by rememberSaveable { mutableStateOf(PlayerTab.PLAYER) }

    val gradient = Brush.verticalGradient(
        colors = listOf(
            MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
            MaterialTheme.colorScheme.background,
        ),
    )

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(gradient)
                .safeDrawingPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Close player")
                }
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                ) {
                    PlayerTab.entries.forEach { t ->
                        FilterChip(selected = subTab == t, onClick = { subTab = t }, label = { Text(t.label) })
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (subTab) {
                    PlayerTab.PLAYER -> PlayerPage(model, state)
                    PlayerTab.LYRICS -> LyricsPage(model, state)
                    PlayerTab.QUEUE -> QueuePage(model, state, onClose)
                    PlayerTab.AUDIO -> AudioPage(model, state)
                }
            }
        }
    }
}

@Composable
private fun PlayerPage(model: MainViewModel, state: PlaybackUiState) {
    val track = state.currentTrack
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight) {
            val side = min(maxHeight, maxWidth * 0.42f)
            Row(
                Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                CoverArt(model, track, side)
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    if (track != null) TitleRow(model, track)
                    Spacer(Modifier.height(12.dp))
                    PlaybackScrubber(state.waveformPeaks, model.playback.position, onSeekMs = { model.playback.seekTo(it) })
                    Spacer(Modifier.height(8.dp))
                    PlayerControls(model, state)
                }
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                Column(
                    Modifier.weight(1f, fill = false),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(Modifier.height(10.dp))
                    BoxWithConstraints(
                        Modifier.weight(1f, fill = false).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CoverArt(model, track, min(maxWidth * 0.9f, maxHeight))
                    }
                    Spacer(Modifier.height(24.dp))
                    if (track != null) TitleRow(model, track)
                }
                Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 14.dp)) {
                    PlaybackScrubber(state.waveformPeaks, model.playback.position, onSeekMs = { model.playback.seekTo(it) })
                    Spacer(Modifier.height(16.dp))
                    PlayerControls(model, state)
                }
            }
        }
    }
}

@Composable
private fun CoverArt(model: MainViewModel, track: TrackEntity?, side: Dp) {
    val cover = remember(track) { track?.let { model.repository.resolveCoverModel(it) } }
    Box(
        modifier = Modifier
            .size(side)
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        if (cover != null) {
            AsyncImage(
                model = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                Icons.Default.MusicNote,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(min(72.dp, side)),
            )
        }
    }
}

@Composable
private fun TitleRow(model: MainViewModel, track: TrackEntity) {
    // The queue holds a snapshot of the track, so the favorite state comes from the library.
    val favorites by model.favorites.collectAsStateWithLifecycle()
    val isFavorite = remember(favorites, track) {
        favorites?.any { it.id == track.id } ?: track.isFavorite
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = buildString {
                    append(track.artist)
                    if (!track.album.isNullOrBlank()) {
                        append(" · ")
                        append(track.album)
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(
            onClick = { model.toggleFavorite(track.copy(isFavorite = isFavorite)) },
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                contentDescription = if (isFavorite) "Remove from favorites" else "Add to favorites",
                tint = if (isFavorite) Color(0xFFFB7185) else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PlayerControls(model: MainViewModel, state: PlaybackUiState) {
    val playback = model.playback
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { playback.toggleShuffle() }, modifier = Modifier.size(48.dp)) {
            Icon(
                Icons.Default.Shuffle,
                contentDescription = if (state.shuffle) "Shuffle on" else "Shuffle off",
                tint = if (state.shuffle) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = { playback.prev() }, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.SkipPrevious, contentDescription = "Previous", modifier = Modifier.size(34.dp))
        }
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .clickable(role = Role.Button) { playback.togglePlayPause() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = if (state.isPlaying) "Pause" else "Play",
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(34.dp),
            )
        }
        IconButton(onClick = { playback.next() }, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.SkipNext, contentDescription = "Next", modifier = Modifier.size(34.dp))
        }
        IconButton(onClick = { playback.cycleRepeat() }, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = if (state.repeatMode == RepeatMode.ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                contentDescription = when (state.repeatMode) {
                    RepeatMode.OFF -> "Repeat off"
                    RepeatMode.ALL -> "Repeat all"
                    RepeatMode.ONE -> "Repeat one"
                },
                tint = if (state.repeatMode != RepeatMode.OFF) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LyricsPage(model: MainViewModel, state: PlaybackUiState) {
    var allowLrclib by remember { mutableStateOf(model.repository.prefs.allowLrclib) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxSize()) {
        SwitchRow(
            label = "Online lyrics (LRCLIB)",
            checked = allowLrclib,
            onCheckedChange = { enabled ->
                allowLrclib = enabled
                model.repository.prefs.allowLrclib = enabled
                model.playback.reloadLyrics()
            },
        )
        Spacer(Modifier.height(4.dp))
        val lyrics = state.lyrics
        val plain = lyrics?.plain
        when {
            state.currentTrack == null -> Text("No lyrics", color = muted)
            state.lyricsLoading -> Text("Loading lyrics...", color = muted)
            lyrics?.instrumental == true -> Text("Instrumental track", color = muted)
            lyrics != null && lyrics.synced.isNotEmpty() -> SyncedLyrics(model, lyrics.synced)
            !plain.isNullOrBlank() -> Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(plain, style = MaterialTheme.typography.bodyMedium)
            }
            else -> Text("No lyrics", color = muted)
        }
    }
}

@Composable
private fun SyncedLyrics(model: MainViewModel, lines: List<SyncedLineDto>) {
    val position = model.playback.position.collectAsStateWithLifecycle()
    val activeIdx by remember(lines, position) {
        derivedStateOf { activeLyricIndex(lines, position.value.positionMs) }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(activeIdx, lines) {
        if (activeIdx >= 0 && !listState.isScrollInProgress) {
            listState.animateScrollToItem((activeIdx - 2).coerceAtLeast(0))
        }
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        itemsIndexed(lines) { idx, line ->
            val active = idx == activeIdx
            Text(
                text = line.text.ifBlank { "♪" },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
                    .clickable { model.playback.seekTo((line.t * 1000.0).toLong()) }
                    .heightIn(min = 48.dp)
                    .wrapContentHeight(Alignment.CenterVertically)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueuePage(model: MainViewModel, state: PlaybackUiState, onClose: () -> Unit) {
    val playback = model.playback
    var showSaveDialog by rememberSaveable { mutableStateOf(false) }
    var saveName by rememberSaveable { mutableStateOf("Queued Mix") }
    val keys = remember(state.queue) { occurrenceKeys(state.queue.map { it.id }) }

    Column(Modifier.fillMaxSize()) {
        if (state.queue.isEmpty()) {
            Text("Queue is empty", color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = {
                saveName = "Queued Mix"
                showSaveDialog = true
            }) {
                Text("Save as Playlist")
            }
            TextButton(onClick = {
                playback.clearQueue()
                onClose()
                model.show("Queue cleared")
            }) {
                Text("Clear Queue")
            }
        }
        LazyColumn(modifier = Modifier.weight(1f)) {
            itemsIndexed(state.queue, key = { idx, _ -> keys[idx] }) { idx, item ->
                QueueRow(
                    track = item,
                    isCurrent = idx == state.currentIndex,
                    onClick = { playback.jumpToQueueIndex(idx) },
                    onMoveUp = if (idx > 0) ({ playback.moveQueueItem(idx, idx - 1) }) else null,
                    onMoveDown = if (idx < state.queue.lastIndex) ({ playback.moveQueueItem(idx, idx + 1) }) else null,
                    onRemove = { playback.removeFromQueue(idx) },
                )
            }
        }
    }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("Save Queue as Playlist") },
            text = {
                OutlinedTextField(
                    value = saveName,
                    onValueChange = { saveName = it },
                    label = { Text("Playlist name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = saveName.isNotBlank() && state.queue.isNotEmpty(),
                    onClick = {
                        val name = saveName.trim()
                        val items = state.queue
                        showSaveDialog = false
                        model.launch {
                            model.repository.createPlaylistWithTracks(name, items)
                                .onSuccess { model.show("Saved ${countOf(items.size, "track")} to \"${it.name}\"") }
                                .onFailure { model.show("Playlist not saved: ${errorText(it)}") }
                        }
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun QueueRow(
    track: TrackEntity,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isCurrent) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(start = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                track.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
            )
            Text(
                track.artist,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (onMoveUp != null) {
            IconButton(onClick = onMoveUp, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Default.KeyboardArrowUp,
                    contentDescription = "Move up",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Spacer(Modifier.size(48.dp))
        }
        if (onMoveDown != null) {
            IconButton(onClick = onMoveDown, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Default.KeyboardArrowDown,
                    contentDescription = "Move down",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Spacer(Modifier.size(48.dp))
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.Close, contentDescription = "Remove from queue", modifier = Modifier.size(18.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AudioPage(model: MainViewModel, state: PlaybackUiState) {
    val playback = model.playback
    var activeEqPreset by rememberSaveable { mutableStateOf<String?>(null) }
    val gain = state.currentTrack?.replayGainDb

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SwitchRow(
            label = "Even Volume (EBU R128)",
            detail = when {
                state.currentTrack == null -> null
                gain != null -> String.format(Locale.US, "Track gain: %+.2f dB", gain)
                else -> "Pending loudness measurement"
            },
            checked = state.evenVolume,
            onCheckedChange = { playback.setEvenVolume(it) },
        )

        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Playback Speed", modifier = Modifier.weight(1f))
                Text(String.format(Locale.US, "%.2fx", state.speed), color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = state.speed,
                onValueChange = {
                    val next = AudioMath.snapSpeed(it)
                    if (next != state.speed) playback.setSpeed(next)
                },
                valueRange = 0.5f..2.0f,
                modifier = Modifier.semantics { contentDescription = "Playback speed" },
            )
        }

        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Sleep Timer", modifier = Modifier.weight(1f))
                Text(
                    when {
                        state.sleepEndOfTrack -> "End of track"
                        state.sleepRemainingSec > 0 -> formatMs(state.sleepRemainingSec * 1000L)
                        else -> "Off"
                    },
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(null to "Off", 15 to "15m", 30 to "30m", 60 to "60m").forEach { (mins, label) ->
                    FilterChip(
                        selected = (mins == null && !state.sleepEndOfTrack && state.sleepRemainingSec == 0) ||
                            (mins != null && state.sleepPresetMins == mins && state.sleepRemainingSec > 0),
                        onClick = { playback.setSleepTimer(mins) },
                        label = { Text(label) },
                    )
                }
                FilterChip(
                    selected = state.sleepEndOfTrack,
                    onClick = { playback.setSleepTimer(null, endOfTrack = true) },
                    label = { Text("Track end") },
                )
            }
        }

        // No bands means there is no equalizer to control: unsupported device, or nothing played yet.
        // Null until a player ran once, then the phone has told whether it has one.
        val hasEqualizer = state.eqAvailable != false
        Column {
            SwitchRow(
                label = "Equalizer",
                detail = if (hasEqualizer) null else "Not available",
                checked = hasEqualizer && state.eqEnabled,
                enabled = hasEqualizer,
                onCheckedChange = { playback.setEqEnabled(it) },
            )
            if (hasEqualizer) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Flat", "Bass Boost", "Vocal", "Treble", "Acoustic").forEach { preset ->
                        FilterChip(
                            selected = activeEqPreset == preset,
                            onClick = {
                                activeEqPreset = preset
                                playback.applyEqPreset(preset)
                            },
                            label = { Text(preset) },
                        )
                    }
                }
            }
            state.eqBands.forEach { band ->
                val label = if (band.centerFreqHz >= 1000) "${band.centerFreqHz / 1000}k" else "${band.centerFreqHz}"
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.widthIn(min = 34.dp),
                    )
                    Slider(
                        value = band.levelMb.toFloat(),
                        onValueChange = {
                            activeEqPreset = null
                            playback.setEqBand(band.index, it.toInt())
                        },
                        valueRange = band.minMb.toFloat()..band.maxMb.toFloat(),
                        modifier = Modifier.weight(1f).semantics { contentDescription = "$label Hz" },
                    )
                    Text(
                        text = String.format(Locale.US, "%+.1fdB", band.levelMb / 100f),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(min = 52.dp),
                    )
                }
            }
        }
    }
}
