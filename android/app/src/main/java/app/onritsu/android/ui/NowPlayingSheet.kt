package app.onritsu.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.player.PlaybackManager
import app.onritsu.android.player.PlaybackUiState
import app.onritsu.android.player.RepeatMode
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

private enum class PlayerTab { PLAYER, LYRICS, QUEUE, AUDIO }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NowPlayingSheet(
    state: PlaybackUiState,
    repository: MusicRepository,
    playback: PlaybackManager,
    onClose: () -> Unit,
    onStatus: (String) -> Unit = {},
) {
    val track = state.currentTrack ?: return
    val position by playback.position.collectAsState()
    val scope = rememberCoroutineScope()
    var subTab by remember { mutableStateOf(PlayerTab.PLAYER) }
    var allowLrclib by remember { mutableStateOf(repository.prefs.allowLrclib) }
    var activeEqPreset by remember { mutableStateOf<String?>(null) }
    var isFav by remember(track.id) { mutableStateOf(track.isFavorite) }
    var showSaveQueueDialog by remember { mutableStateOf(false) }
    var saveQueueName by remember { mutableStateOf("Queued Mix") }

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
                .systemBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Close player")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PlayerTab.entries.forEach { t ->
                        FilterChip(
                            selected = subTab == t,
                            onClick = { subTab = t },
                            label = {
                                Text(
                                    when (t) {
                                        PlayerTab.PLAYER -> "Play"
                                        PlayerTab.LYRICS -> "Lyrics"
                                        PlayerTab.QUEUE -> "Queue"
                                        PlayerTab.AUDIO -> "EQ"
                                    },
                                )
                            },
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            when (subTab) {
                PlayerTab.PLAYER -> {
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Spacer(Modifier.height(10.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.9f)
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(18.dp))
                                .background(MaterialTheme.colorScheme.surface),
                            contentAlignment = Alignment.Center,
                        ) {
                            val cover = repository.resolveCoverModel(track)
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
                                    modifier = Modifier.size(72.dp),
                                )
                            }
                        }

                        Spacer(Modifier.height(24.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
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
                            IconButton(onClick = {
                                isFav = !isFav
                                scope.launch { repository.toggleFavorite(track.copy(isFavorite = !isFav)) }
                            }) {
                                Icon(
                                    imageVector = if (isFav) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                    contentDescription = "Favorite",
                                    tint = if (isFav) Color(0xFFFB7185) else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        Spacer(Modifier.weight(1f))

                        Column(modifier = Modifier.fillMaxWidth()) {
                            WaveformBar(
                                peaks = state.waveformPeaks,
                                positionMs = position.positionMs,
                                durationMs = position.durationMs,
                                onSeekMs = { playback.seekTo(it) },
                            )
                            Spacer(Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(formatMs(position.positionMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(formatMs(position.durationMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }

                        Spacer(Modifier.height(16.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { playback.toggleShuffle() }) {
                                Icon(
                                    Icons.Default.Shuffle,
                                    contentDescription = "Shuffle",
                                    tint = if (state.shuffle) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { playback.prev() }) {
                                Icon(Icons.Default.SkipPrevious, contentDescription = "Previous", modifier = Modifier.size(34.dp))
                            }
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                                    .clickable { playback.togglePlayPause() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = "Play or pause",
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(34.dp),
                                )
                            }
                            IconButton(onClick = { playback.next() }) {
                                Icon(Icons.Default.SkipNext, contentDescription = "Next", modifier = Modifier.size(34.dp))
                            }
                            IconButton(onClick = { playback.cycleRepeat() }) {
                                Icon(
                                    imageVector = if (state.repeatMode == RepeatMode.ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                                    contentDescription = "Repeat",
                                    tint = if (state.repeatMode != RepeatMode.OFF) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                PlayerTab.LYRICS -> {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Online lyrics (LRCLIB)", fontWeight = FontWeight.Medium)
                            Switch(
                                checked = allowLrclib,
                                onCheckedChange = { enabled ->
                                    allowLrclib = enabled
                                    repository.prefs.allowLrclib = enabled
                                    playback.reloadLyrics()
                                },
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        val lyr = state.lyrics
                        if (state.lyricsLoading) {
                            Text("Loading lyrics...", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else if (lyr?.instrumental == true) {
                            Text("Instrumental track", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else if (lyr != null && lyr.synced.isNotEmpty()) {
                            val curSec = position.positionMs / 1000.0
                            val activeIdx = lyr.synced.indexOfLast { it.t <= curSec + 0.15 }
                            val lyricsListState = rememberLazyListState()
                            LaunchedEffect(activeIdx) {
                                if (activeIdx >= 0) {
                                    lyricsListState.animateScrollToItem((activeIdx - 2).coerceAtLeast(0))
                                }
                            }
                            LazyColumn(
                                state = lyricsListState,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                itemsIndexed(lyr.synced) { idx, line ->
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
                                            .clickable { playback.seekTo((line.t * 1000.0).toLong()) }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        } else if (!lyr?.plain.isNullOrBlank()) {
                            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                                Text(lyr!!.plain!!, style = MaterialTheme.typography.bodyMedium)
                            }
                        } else {
                            Text(
                                "No lyrics.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                PlayerTab.QUEUE -> {
                    Column(modifier = Modifier.weight(1f)) {
                        if (state.queue.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(onClick = {
                                    saveQueueName = "Queued Mix"
                                    showSaveQueueDialog = true
                                }) {
                                    Text("Save as Playlist")
                                }
                                TextButton(onClick = {
                                    playback.clearQueue()
                                    onClose()
                                    onStatus("Queue cleared")
                                }) {
                                    Text("Clear Queue")
                                }
                            }
                        }
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            itemsIndexed(state.queue) { idx, item ->
                                val current = idx == state.currentIndex
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (current) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent)
                                        .clickable { playback.jumpToQueueIndex(idx) }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            item.title,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                            fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                                        )
                                        Text(
                                            item.artist,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(
                                        onClick = { playback.moveQueueItem(idx, idx - 1) },
                                        enabled = idx > 0,
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.KeyboardArrowUp,
                                            contentDescription = "Move up",
                                            modifier = Modifier.size(18.dp),
                                            tint = if (idx > 0) MaterialTheme.colorScheme.onSurfaceVariant else Color.Transparent,
                                        )
                                    }
                                    IconButton(
                                        onClick = { playback.moveQueueItem(idx, idx + 1) },
                                        enabled = idx < state.queue.lastIndex,
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.KeyboardArrowDown,
                                            contentDescription = "Move down",
                                            modifier = Modifier.size(18.dp),
                                            tint = if (idx < state.queue.lastIndex) MaterialTheme.colorScheme.onSurfaceVariant else Color.Transparent,
                                        )
                                    }
                                    IconButton(
                                        onClick = { playback.removeFromQueue(idx) },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = "Remove from queue", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                PlayerTab.AUDIO -> {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column {
                                Text("Even Volume (EBU R128)", fontWeight = FontWeight.Medium)
                                val g = track.replayGainDb
                                Text(
                                    text = if (g != null) "Track gain: ${if (g > 0) "+" else ""}${"%.2f".format(g)} dB" else "Pending loudness measurement",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(checked = state.evenVolume, onCheckedChange = { playback.setEvenVolume(it) })
                        }

                        Column {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Playback Speed")
                                Text(String.format(Locale.US, "%.2fx", state.speed), color = MaterialTheme.colorScheme.primary)
                            }
                            Slider(
                                value = state.speed,
                                onValueChange = { playback.setSpeed(it) },
                                valueRange = 0.5f..2.0f,
                            )
                        }

                        Column {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Sleep Timer")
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

                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("Equalizer", fontWeight = FontWeight.Medium)
                                Switch(checked = state.eqEnabled, onCheckedChange = { playback.setEqEnabled(it) })
                            }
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
                            state.eqBands.forEach { band ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (band.centerFreqHz >= 1000) "${band.centerFreqHz / 1000}k" else "${band.centerFreqHz}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.width(34.dp),
                                    )
                                    Slider(
                                        value = band.levelMb.toFloat(),
                                        onValueChange = {
                                            activeEqPreset = null
                                            playback.setEqBand(band.index, it.toInt())
                                        },
                                        valueRange = band.minMb.toFloat()..band.maxMb.toFloat(),
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = String.format(Locale.US, "%+.1fdB", band.levelMb / 100f),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.End,
                                        modifier = Modifier.width(52.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSaveQueueDialog) {
        AlertDialog(
            onDismissRequest = { showSaveQueueDialog = false },
            title = { Text("Save Queue as Playlist") },
            text = {
                OutlinedTextField(
                    value = saveQueueName,
                    onValueChange = { saveQueueName = it },
                    label = { Text("Playlist name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val name = saveQueueName.trim()
                        val items = state.queue
                        if (name.isNotEmpty() && items.isNotEmpty()) {
                            showSaveQueueDialog = false
                            scope.launch {
                                repository.createPlaylistWithTracks(name, items)
                                    .onSuccess { onStatus("Saved ${items.size} tracks to \"${it.name}\"") }
                                    .onFailure { onStatus("Save failed: ${it.message}") }
                            }
                        }
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showSaveQueueDialog = false }) { Text("Cancel") }
            },
        )
    }
}
