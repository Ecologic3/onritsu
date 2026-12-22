package app.onritsu.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.PlaybackManager
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    allTracks: List<TrackEntity>,
    offlineTracks: List<TrackEntity>,
    playlists: List<PlaylistEntity>,
    currentTrackId: String?,
    repository: MusicRepository,
    playback: PlaybackManager,
    onSelectPlaylistPicker: (TrackEntity) -> Unit,
    onEditTags: (TrackEntity) -> Unit,
    onStatus: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Text("Onritsu 音律", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("Tracks", allTracks.size.toString(), Modifier.weight(1f))
                StatTile("On Phone", offlineTracks.size.toString(), Modifier.weight(1f))
                StatTile("Playlists", playlists.size.toString(), Modifier.weight(1f))
            }
            Spacer(Modifier.height(14.dp))
            Text("Quick Play", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }

        if (allTracks.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("No tracks yet", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Scan local device folders or connect an Onritsu server in the Settings tab.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            val recent = allTracks.take(25)
            itemsIndexed(recent, key = { _, t -> t.id }) { idx, track ->
                TrackRow(
                    track = track,
                    coverModel = repository.resolveCoverModel(track),
                    isPlaying = track.id == currentTrackId,
                    onClick = { playback.playList(recent, idx) },
                    onToggleFavorite = { scope.launch { repository.toggleFavorite(track) } },
                    onAddToQueue = {
                        playback.enqueue(track)
                        onStatus("Added to queue")
                    },
                    onAddToPlaylist = { onSelectPlaylistPicker(track) },
                    onDownloadOffline = {
                        scope.launch {
                            onStatus("Downloading ${track.title}...")
                            repository.downloadTrackOffline(track)
                                .onSuccess { onStatus("Saved offline: ${track.title}") }
                                .onFailure { onStatus("Download failed: ${it.message}") }
                        }
                    },
                    onRemoveOffline = {
                        scope.launch {
                            repository.removeOfflineCopy(track)
                            onStatus("Removed offline copy")
                        }
                    },
                    onEditTags = { onEditTags(track) },
                )
            }
        }
        item { Spacer(Modifier.height(84.dp)) }
    }
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        }
    }
}

private enum class BrowseMode { SONGS, ARTISTS, ALBUMS, FOLDERS, OFFLINE }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryBrowseScreen(
    allTracks: List<TrackEntity>,
    offlineTracks: List<TrackEntity>,
    currentTrackId: String?,
    repository: MusicRepository,
    playback: PlaybackManager,
    onSelectPlaylistPicker: (TrackEntity) -> Unit,
    onEditTags: (TrackEntity) -> Unit,
    onStatus: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(BrowseMode.SONGS) }
    var query by remember { mutableStateOf("") }
    var selectedArtist by remember { mutableStateOf<String?>(null) }
    var selectedAlbum by remember { mutableStateOf<String?>(null) }
    var folderPath by remember { mutableStateOf("") }

    val baseList = if (mode == BrowseMode.OFFLINE) offlineTracks else allTracks
    val filtered = remember(baseList, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) baseList
        else baseList.filter {
            it.title.lowercase().contains(q) ||
                it.artist.lowercase().contains(q) ||
                (it.album?.lowercase()?.contains(q) == true)
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search songs, artists, albums...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BrowseMode.entries.forEach { m ->
                FilterChip(
                    selected = mode == m,
                    onClick = {
                        mode = m
                        selectedArtist = null
                        selectedAlbum = null
                        folderPath = ""
                    },
                    label = {
                        Text(
                            when (m) {
                                BrowseMode.SONGS -> "Songs"
                                BrowseMode.ARTISTS -> "Artists"
                                BrowseMode.ALBUMS -> "Albums"
                                BrowseMode.FOLDERS -> "Folders"
                                BrowseMode.OFFLINE -> "On Phone"
                            },
                        )
                    },
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        when (mode) {
            BrowseMode.SONGS, BrowseMode.OFFLINE -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    itemsIndexed(filtered, key = { _, t -> t.id }) { idx, track ->
                        TrackRow(
                            track = track,
                            coverModel = repository.resolveCoverModel(track),
                            isPlaying = track.id == currentTrackId,
                            onClick = { playback.playList(filtered, idx) },
                            onToggleFavorite = { scope.launch { repository.toggleFavorite(track) } },
                            onAddToQueue = {
                                playback.enqueue(track)
                                onStatus("Added to queue")
                            },
                            onAddToPlaylist = { onSelectPlaylistPicker(track) },
                            onDownloadOffline = {
                                scope.launch {
                                    repository.downloadTrackOffline(track)
                                        .onSuccess { onStatus("Saved offline") }
                                        .onFailure { onStatus("Download failed") }
                                }
                            },
                            onRemoveOffline = { scope.launch { repository.removeOfflineCopy(track) } },
                            onEditTags = { onEditTags(track) },
                        )
                    }
                    item { Spacer(Modifier.height(84.dp)) }
                }
            }

            BrowseMode.ARTISTS -> {
                if (selectedArtist != null) {
                    val artistTracks = filtered.filter { it.artist == selectedArtist }
                    TextButton(onClick = { selectedArtist = null }) { Text("← All Artists") }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        itemsIndexed(artistTracks, key = { _, t -> t.id }) { idx, track ->
                            TrackRow(
                                track = track,
                                coverModel = repository.resolveCoverModel(track),
                                isPlaying = track.id == currentTrackId,
                                onClick = { playback.playList(artistTracks, idx) },
                                onToggleFavorite = { scope.launch { repository.toggleFavorite(track) } },
                                onAddToQueue = { playback.enqueue(track) },
                                onAddToPlaylist = { onSelectPlaylistPicker(track) },
                                onEditTags = { onEditTags(track) },
                            )
                        }
                        item { Spacer(Modifier.height(84.dp)) }
                    }
                } else {
                    val grouped = filtered.groupBy { it.artist }.entries.sortedBy { it.key.lowercase() }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(grouped, key = { it.key }) { (artist, list) ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .clickable { selectedArtist = artist }
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(artist, fontWeight = FontWeight.Medium)
                                Text("${list.size} tracks", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        item { Spacer(Modifier.height(84.dp)) }
                    }
                }
            }

            BrowseMode.ALBUMS -> {
                if (selectedAlbum != null) {
                    val albumTracks = filtered.filter { (it.album ?: "Singles") == selectedAlbum }
                    TextButton(onClick = { selectedAlbum = null }) { Text("← All Albums") }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        itemsIndexed(albumTracks, key = { _, t -> t.id }) { idx, track ->
                            TrackRow(
                                track = track,
                                coverModel = repository.resolveCoverModel(track),
                                isPlaying = track.id == currentTrackId,
                                onClick = { playback.playList(albumTracks, idx) },
                                onToggleFavorite = { scope.launch { repository.toggleFavorite(track) } },
                                onAddToQueue = { playback.enqueue(track) },
                                onAddToPlaylist = { onSelectPlaylistPicker(track) },
                                onEditTags = { onEditTags(track) },
                            )
                        }
                        item { Spacer(Modifier.height(84.dp)) }
                    }
                } else {
                    val grouped = filtered.groupBy { it.album?.ifBlank { null } ?: "Singles" }.entries.sortedBy { it.key.lowercase() }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(grouped, key = { it.key }) { (album, list) ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .clickable { selectedAlbum = album }
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(album, fontWeight = FontWeight.Medium)
                                    Text(list.first().artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("${list.size} tracks", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        item { Spacer(Modifier.height(84.dp)) }
                    }
                }
            }

            BrowseMode.FOLDERS -> {
                val prefix = if (folderPath.isEmpty()) "" else "$folderPath/"
                val subFolders = linkedMapOf<String, Int>()
                val direct = mutableListOf<TrackEntity>()
                for (t in filtered) {
                    val norm = t.relPath.replace('\\', '/').trimStart('/')
                    if (prefix.isNotEmpty() && !norm.startsWith(prefix)) continue
                    val rem = norm.removePrefix(prefix)
                    val slash = rem.indexOf('/')
                    if (slash >= 0) {
                        val sub = rem.substring(0, slash)
                        subFolders[sub] = (subFolders[sub] ?: 0) + 1
                    } else {
                        direct += t
                    }
                }

                if (folderPath.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            folderPath = folderPath.substringBeforeLast('/', "")
                        },
                    ) { Text("← Up from /$folderPath") }
                }

                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(subFolders.entries.sortedBy { it.key.lowercase() }, key = { it.key }) { (name, count) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surface)
                                .clickable { folderPath = if (folderPath.isEmpty()) name else "$folderPath/$name" }
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("📁 $name", fontWeight = FontWeight.Medium)
                            Text("$count tracks", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    itemsIndexed(direct, key = { _, t -> t.id }) { idx, track ->
                        TrackRow(
                            track = track,
                            coverModel = repository.resolveCoverModel(track),
                            isPlaying = track.id == currentTrackId,
                            onClick = { playback.playList(direct, idx) },
                            onToggleFavorite = { scope.launch { repository.toggleFavorite(track) } },
                            onAddToQueue = { playback.enqueue(track) },
                            onAddToPlaylist = { onSelectPlaylistPicker(track) },
                            onEditTags = { onEditTags(track) },
                        )
                    }
                    item { Spacer(Modifier.height(84.dp)) }
                }
            }
        }
    }
}

@Composable
fun PlaylistsScreen(
    playlists: List<PlaylistEntity>,
    favorites: List<TrackEntity>,
    mostPlayed: List<TrackEntity>,
    recentlyAdded: List<TrackEntity>,
    neverPlayed: List<TrackEntity>,
    currentTrackId: String?,
    repository: MusicRepository,
    playback: PlaybackManager,
    onSelectPlaylistPicker: (TrackEntity) -> Unit,
    onEditTags: (TrackEntity) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var newName by remember { mutableStateOf("") }
    var activeSmart by remember { mutableStateOf<String?>(null) }
    var activeCustom by remember { mutableStateOf<PlaylistEntity?>(null) }

    val customTracks by (activeCustom?.let { repository.observePlaylistTracks(it.id) }
        ?.collectAsState(initial = emptyList()) ?: remember { mutableStateOf(emptyList()) })

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (activeSmart != null || activeCustom != null) {
            val title = activeCustom?.name ?: when (activeSmart) {
                "favorites" -> "Favorites"
                "most-played" -> "Most Played"
                "recently-added" -> "Recently Added"
                else -> "Never Played"
            }
            val list = activeCustom?.let { customTracks } ?: when (activeSmart) {
                "favorites" -> favorites
                "most-played" -> mostPlayed
                "recently-added" -> recentlyAdded
                else -> neverPlayed
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { activeSmart = null; activeCustom = null }) { Text("← Playlists") }
                if (list.isNotEmpty()) {
                    Button(onClick = { playback.playList(list, 0) }) { Text("Play All") }
                }
            }
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(list, key = { _, t -> t.id }) { idx, track ->
                    TrackRow(
                        track = track,
                        coverModel = repository.resolveCoverModel(track),
                        isPlaying = track.id == currentTrackId,
                        onClick = { playback.playList(list, idx) },
                        onToggleFavorite = { scope.launch { repository.toggleFavorite(track) } },
                        onAddToQueue = { playback.enqueue(track) },
                        onAddToPlaylist = { onSelectPlaylistPicker(track) },
                        onEditTags = { onEditTags(track) },
                    )
                }
                item { Spacer(Modifier.height(84.dp)) }
            }
        } else {
            Spacer(Modifier.height(8.dp))
            Text("Smart Playlists", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            val smart = listOf(
                Triple("favorites", "Favorites", favorites.size),
                Triple("most-played", "Most Played", mostPlayed.size),
                Triple("recently-added", "Recently Added", recentlyAdded.size),
                Triple("never-played", "Never Played", neverPlayed.size),
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(smart, key = { it.first }) { (key, label, count) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                            .clickable { activeSmart = key }
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(label, fontWeight = FontWeight.SemiBold)
                        Text("$count tracks", color = MaterialTheme.colorScheme.primary)
                    }
                }
                item {
                    Spacer(Modifier.height(8.dp))
                    Text("Your Playlists", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newName,
                            onValueChange = { newName = it },
                            placeholder = { Text("New playlist name") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = {
                                if (newName.isNotBlank()) {
                                    val name = newName
                                    newName = ""
                                    scope.launch { repository.createPlaylist(name) }
                                }
                            },
                        ) { Text("Add") }
                    }
                }
                items(playlists, key = { it.id }) { pl ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .clickable { activeCustom = pl }
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(pl.name, fontWeight = FontWeight.Medium)
                        TextButton(onClick = { scope.launch { repository.deletePlaylist(pl) } }) {
                            Text("Delete", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                item { Spacer(Modifier.height(84.dp)) }
            }
        }
    }
}

@Composable
fun StatsScreen(repository: MusicRepository) {
    var range by remember { mutableStateOf("month") }
    var stats by remember { mutableStateOf<StatsResponseDto?>(null) }

    LaunchedEffect(range) {
        stats = repository.fetchStats(range)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Listening Stats", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("week", "month", "year", "all").forEach { r ->
                FilterChip(
                    selected = range == r,
                    onClick = { range = r },
                    label = { Text(r.replaceFirstChar { it.uppercase() }) },
                )
            }
        }

        val s = stats
        if (s != null) {
            val mins = s.totalListenedMs / 60_000L
            val hrs = mins / 60L
            val rem = mins % 60L
            val timeLabel = if (hrs > 0) "${hrs}h ${rem}m" else "${rem}m"

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("Plays", s.totalPlays.toString(), Modifier.weight(1f))
                StatTile("Time", timeLabel, Modifier.weight(1f))
                StatTile("Done", s.completedPlays.toString(), Modifier.weight(1f))
            }

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Top Tracks", fontWeight = FontWeight.SemiBold)
                    if (s.topTracks.isEmpty()) {
                        Text("No plays recorded yet.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    } else {
                        s.topTracks.forEachIndexed { idx, t ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${idx + 1}. ${t.title} — ${t.artist}", modifier = Modifier.weight(1f), maxLines = 1)
                                Text("${t.plays}", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Top Artists", fontWeight = FontWeight.SemiBold)
                    if (s.topArtists.isEmpty()) {
                        Text("No artist stats yet.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    } else {
                        s.topArtists.forEachIndexed { idx, a ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${idx + 1}. ${a.artist}", modifier = Modifier.weight(1f), maxLines = 1)
                                Text("${a.plays} plays", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(84.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    repository: MusicRepository,
    onRequestAudioPermission: () -> Unit,
    onPickLocalFolder: () -> Unit,
    onStatus: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var serverUrl by remember { mutableStateOf(repository.prefs.serverUrl) }
    var username by remember { mutableStateOf(repository.prefs.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var connected by remember { mutableStateOf(repository.isServerConnected()) }
    var quality by remember { mutableStateOf(repository.prefs.streamQuality) }
    var discordEnabled by remember { mutableStateOf(repository.prefs.discordRpcEnabled) }
    var discordAppId by remember { mutableStateOf(repository.prefs.discordAppId) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Local Music (Standalone Mode)", fontWeight = FontWeight.SemiBold)
                Text(
                    "Works 100% offline with zero server. Scan device storage, pick custom folders, or share audio files into Onritsu.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        onRequestAudioPermission()
                        scope.launch {
                            val n = repository.scanLocalLibrary()
                            onStatus("Scanned $n local tracks")
                        }
                    }) { Text("Scan Device") }
                    OutlinedButton(onClick = onPickLocalFolder) { Text("Add Folder") }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Onritsu Server Sync (Optional)", fontWeight = FontWeight.SemiBold)
                if (connected) {
                    Text(
                        "Connected to ${repository.prefs.serverUrl} as ${repository.prefs.username}",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            scope.launch {
                                repository.syncFromServer()
                                    .onSuccess { onStatus("Synced $it remote tracks") }
                                    .onFailure { onStatus("Sync failed: ${it.message}") }
                            }
                        }) { Text("Sync Now") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                repository.disconnectServer()
                                connected = false
                                onStatus("Disconnected from server")
                            }
                        }) { Text("Disconnect") }
                    }
                } else {
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = { Text("Server URL (e.g. https://music.example.com)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = {
                        scope.launch {
                            repository.loginServer(serverUrl, username, password)
                                .onSuccess {
                                    password = ""
                                    connected = true
                                    onStatus("Signed in as $it")
                                }
                                .onFailure { onStatus("Sign in failed: ${it.message}") }
                        }
                    }) { Text("Connect & Sync") }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Mobile Stream Quality", fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("original" to "Original", "high" to "192k Opus", "medium" to "128k Opus", "low" to "64k Opus").forEach { (k, label) ->
                        FilterChip(
                            selected = quality == k,
                            onClick = {
                                quality = k
                                repository.prefs.streamQuality = k
                            },
                            label = { Text(label) },
                        )
                    }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Discord Rich Presence", fontWeight = FontWeight.SemiBold)
                    Switch(
                        checked = discordEnabled,
                        onCheckedChange = {
                            discordEnabled = it
                            repository.prefs.discordRpcEnabled = it
                        },
                    )
                }
                OutlinedTextField(
                    value = discordAppId,
                    onValueChange = {
                        discordAppId = it.filter(Char::isDigit)
                        repository.prefs.discordAppId = discordAppId
                    },
                    label = { Text("Discord Application ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        Spacer(Modifier.height(84.dp))
    }
}
