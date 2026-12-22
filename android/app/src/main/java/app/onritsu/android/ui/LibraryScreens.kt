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
import androidx.compose.material3.AlertDialog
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
import app.onritsu.android.data.AlbumKey
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.TrackGrouping
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.ServerStatusDto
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
    onOpenImport: () -> Unit,
    onStatus: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Onritsu 音律", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = onOpenImport) { Text("Import / Plugins") }
            }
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
                    onPlayNext = {
                        playback.playNext(track)
                        onStatus("Playing next: ${track.title}")
                    },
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
    var selectedAlbum by remember { mutableStateOf<AlbumKey?>(null) }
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
                if (filtered.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(onClick = { playback.playList(filtered, 0) }) { Text("Play All") }
                        OutlinedButton(onClick = { playback.playShuffled(filtered) }) { Text("Shuffle") }
                    }
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    itemsIndexed(filtered, key = { _, t -> t.id }) { idx, track ->
                        TrackRow(
                            track = track,
                            coverModel = repository.resolveCoverModel(track),
                            isPlaying = track.id == currentTrackId,
                            onClick = { playback.playList(filtered, idx) },
                            onToggleFavorite = { scope.launch { repository.toggleFavorite(track) } },
                            onPlayNext = {
                                playback.playNext(track)
                                onStatus("Playing next: ${track.title}")
                            },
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
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { selectedArtist = null }) { Text("← All Artists") }
                        if (artistTracks.isNotEmpty()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = { playback.playShuffled(artistTracks) }) { Text("Shuffle") }
                                Button(onClick = { playback.playList(artistTracks, 0) }) { Text("Play") }
                            }
                        }
                    }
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
                    val chosen = selectedAlbum!!
                    val albumTracks = filtered.filter { TrackGrouping.albumKeyFor(it) == chosen }
                    val downloadable = albumTracks.count { it.remoteId != null && it.offlinePath.isNullOrBlank() }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { selectedAlbum = null }) { Text("← All Albums") }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (albumTracks.isNotEmpty()) {
                                OutlinedButton(onClick = { playback.playShuffled(albumTracks) }) { Text("Shuffle") }
                            }
                            if (downloadable > 0) {
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        onStatus("Downloading $downloadable track(s) offline...")
                                        val (ok, fail) = repository.downloadTracksOffline(albumTracks)
                                        onStatus("Saved $ok offline" + if (fail > 0) " ($fail failed)" else "")
                                    }
                                }) { Text("Offline ($downloadable)") }
                            }
                        }
                    }
                    Text(
                        "${chosen.name} · ${chosen.artist}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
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
                    val grouped = remember(filtered) { TrackGrouping.groupAlbums(filtered) }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(grouped, key = { "${it.key.artist}|${it.key.name}|${it.key.isSingles}" }) { group ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .clickable { selectedAlbum = group.key }
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(group.key.name, fontWeight = FontWeight.Medium)
                                    Text(group.key.artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("${group.tracks.size} tracks", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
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
    onStatus: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var newName by remember { mutableStateOf("") }
    var activeSmart by remember { mutableStateOf<String?>(null) }
    var activeCustomId by remember { mutableStateOf<String?>(null) }
    var renamingPlaylist by remember { mutableStateOf<PlaylistEntity?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var deletingPlaylist by remember { mutableStateOf<PlaylistEntity?>(null) }
    var showM3u8Import by remember { mutableStateOf(false) }
    var m3u8Name by remember { mutableStateOf("") }
    var m3u8Content by remember { mutableStateOf("") }

    val activeCustom = remember(playlists, activeCustomId) {
        playlists.firstOrNull { it.id == activeCustomId }
    }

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
            val downloadable = list.count { it.remoteId != null && it.offlinePath.isNullOrBlank() }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { activeSmart = null; activeCustomId = null }) { Text("← Playlists") }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (downloadable > 0) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                onStatus("Downloading $downloadable track(s) offline...")
                                val (ok, fail) = repository.downloadTracksOffline(list)
                                onStatus("Saved $ok offline" + if (fail > 0) " ($fail failed)" else "")
                            }
                        }) { Text("Offline ($downloadable)") }
                    }
                    if (activeCustom != null) {
                        OutlinedButton(onClick = {
                            renameDraft = activeCustom.name
                            renamingPlaylist = activeCustom
                        }) { Text("Rename") }
                    }
                    if (list.isNotEmpty()) {
                        OutlinedButton(onClick = { playback.playShuffled(list) }) { Text("Shuffle") }
                        Button(onClick = { playback.playList(list, 0) }) { Text("Play") }
                    }
                }
            }
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(list, key = { _, t -> t.id }) { idx, track ->
                    val pl = activeCustom
                    TrackRow(
                        track = track,
                        coverModel = repository.resolveCoverModel(track),
                        isPlaying = track.id == currentTrackId,
                        onClick = { playback.playList(list, idx) },
                        onToggleFavorite = { scope.launch { repository.toggleFavorite(track) } },
                        onAddToQueue = { playback.enqueue(track) },
                        onAddToPlaylist = { onSelectPlaylistPicker(track) },
                        onMoveUp = if (pl != null && idx > 0) {
                            {
                                val reordered = list.toMutableList().apply {
                                    val item = removeAt(idx)
                                    add(idx - 1, item)
                                }
                                scope.launch { repository.reorderPlaylistTracks(pl, reordered) }
                            }
                        } else null,
                        onMoveDown = if (pl != null && idx < list.lastIndex) {
                            {
                                val reordered = list.toMutableList().apply {
                                    val item = removeAt(idx)
                                    add(idx + 1, item)
                                }
                                scope.launch { repository.reorderPlaylistTracks(pl, reordered) }
                            }
                        } else null,
                        onRemoveFromPlaylist = if (pl != null) {
                            {
                                scope.launch {
                                    repository.removeTrackFromPlaylist(pl, track)
                                    onStatus("Removed from ${pl.name}")
                                }
                            }
                        } else null,
                        onEditTags = { onEditTags(track) },
                    )
                }
                item { Spacer(Modifier.height(84.dp)) }
            }
        } else {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Smart Playlists", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = { showM3u8Import = true }) { Text("Import .m3u8") }
            }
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
                            .clickable { activeCustomId = pl.id }
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(pl.name, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            renameDraft = pl.name
                            renamingPlaylist = pl
                        }) { Text("Rename") }
                        TextButton(onClick = { deletingPlaylist = pl }) {
                            Text("Delete", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                item { Spacer(Modifier.height(84.dp)) }
            }
        }
    }

    renamingPlaylist?.let { pl ->
        AlertDialog(
            onDismissRequest = { renamingPlaylist = null },
            title = { Text("Rename Playlist") },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it },
                    label = { Text("Playlist name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val draft = renameDraft.trim()
                        if (draft.isNotEmpty()) {
                            renamingPlaylist = null
                            scope.launch {
                                repository.renamePlaylist(pl, draft)
                                    .onSuccess { onStatus("Renamed playlist to $draft") }
                                    .onFailure { onStatus("Rename failed: ${it.message}") }
                            }
                        }
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renamingPlaylist = null }) { Text("Cancel") }
            },
        )
    }

    deletingPlaylist?.let { pl ->
        AlertDialog(
            onDismissRequest = { deletingPlaylist = null },
            title = { Text("Delete Playlist") },
            text = { Text("Delete \"${pl.name}\"? Audio files are not affected.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingPlaylist = null
                        if (activeCustomId == pl.id) activeCustomId = null
                        scope.launch {
                            repository.deletePlaylist(pl)
                            onStatus("Deleted ${pl.name}")
                        }
                    },
                ) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingPlaylist = null }) { Text("Cancel") }
            },
        )
    }

    if (showM3u8Import) {
        AlertDialog(
            onDismissRequest = { showM3u8Import = false },
            title = { Text("Import .m3u8 Playlist") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = m3u8Name,
                        onValueChange = { m3u8Name = it },
                        label = { Text("Playlist name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = m3u8Content,
                        onValueChange = { m3u8Content = it },
                        label = { Text("Paste .m3u8 content") },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val n = m3u8Name.trim()
                        val c = m3u8Content
                        if (n.isNotEmpty() && c.isNotBlank()) {
                            showM3u8Import = false
                            m3u8Name = ""
                            m3u8Content = ""
                            scope.launch {
                                repository.importM3u8(n, c)
                                    .onSuccess { onStatus("Imported \"${it.name}\": ${it.matched} matched, ${it.unmatched} unmatched") }
                                    .onFailure { onStatus("Import failed: ${it.message}") }
                            }
                        }
                    },
                ) { Text("Import") }
            },
            dismissButton = {
                TextButton(onClick = { showM3u8Import = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
fun StatsScreen(
    repository: MusicRepository,
    playback: PlaybackManager,
    onStatus: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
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
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        scope.launch {
                                            val track = repository.findTrack(t.trackId)
                                            if (track != null) {
                                                playback.playList(listOf(track), 0)
                                            } else {
                                                onStatus("Track not found in library")
                                            }
                                        }
                                    }
                                    .padding(vertical = 4.dp, horizontal = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("${idx + 1}. ${t.title} - ${t.artist}", modifier = Modifier.weight(1f), maxLines = 1)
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
    playback: PlaybackManager,
    darkTheme: Boolean,
    onThemeChange: (Boolean) -> Unit,
    onRequestAudioPermissionAndScan: () -> Unit,
    onPickLocalFolder: () -> Unit,
    onOpenImport: () -> Unit,
    onStatus: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var serverUrl by remember { mutableStateOf(repository.prefs.serverUrl) }
    var username by remember { mutableStateOf(repository.prefs.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var inviteCode by remember { mutableStateOf("") }
    var registerMode by remember { mutableStateOf(false) }
    var connected by remember { mutableStateOf(repository.isServerConnected()) }
    var serverLibraries by remember { mutableStateOf<List<LibraryRecordDto>>(emptyList()) }
    var serverStatus by remember { mutableStateOf<ServerStatusDto?>(null) }
    var showChangePw by remember { mutableStateOf(false) }
    var currentPw by remember { mutableStateOf("") }
    var newPw by remember { mutableStateOf("") }
    var quality by remember { mutableStateOf(repository.prefs.streamQuality) }
    var discordEnabled by remember { mutableStateOf(repository.prefs.discordRpcEnabled) }
    var discordAppId by remember { mutableStateOf(repository.prefs.discordAppId) }

    val isAdmin = repository.prefs.userRole in setOf("owner", "admin")
    val isCleartextNonLocal = serverUrl.trim().lowercase().let { u ->
        u.startsWith("http://") && !u.startsWith("http://127.0.0.1") && !u.startsWith("http://localhost")
    }

    LaunchedEffect(connected) {
        if (connected) {
            repository.fetchServerLibraries().onSuccess { serverLibraries = it }
            repository.fetchServerStatus().onSuccess { serverStatus = it }
        } else {
            serverLibraries = emptyList()
            serverStatus = null
        }
    }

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
                Text("Appearance", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = darkTheme,
                        onClick = { onThemeChange(true) },
                        label = { Text("Dark") },
                    )
                    FilterChip(
                        selected = !darkTheme,
                        onClick = { onThemeChange(false) },
                        label = { Text("Light") },
                    )
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Local Music (Standalone Mode)", fontWeight = FontWeight.SemiBold)
                Text(
                    "Works 100% offline with zero server. Scan device storage, pick custom folders, or share audio files into Onritsu.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onRequestAudioPermissionAndScan) { Text("Scan Device") }
                    OutlinedButton(onClick = onPickLocalFolder) { Text("Add Folder") }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Onritsu Server Sync (Optional)", fontWeight = FontWeight.SemiBold)
                if (connected) {
                    Text(
                        "Connected to ${repository.prefs.serverUrl} as ${repository.prefs.username} (${repository.prefs.userRole ?: "member"})",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            scope.launch {
                                repository.syncFromServer()
                                    .onSuccess {
                                        repository.fetchServerLibraries().onSuccess { libs -> serverLibraries = libs }
                                        repository.fetchServerStatus().onSuccess { st -> serverStatus = st }
                                        onStatus("Synced $it remote tracks")
                                    }
                                    .onFailure { onStatus("Sync failed: ${it.message}") }
                            }
                        }) { Text("Sync Now") }
                        OutlinedButton(onClick = onOpenImport) { Text("Upload & Plugins") }
                        OutlinedButton(onClick = { showChangePw = true }) { Text("Password") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                playback.clearRemotePlayback()
                                repository.disconnectServer()
                                connected = false
                                serverLibraries = emptyList()
                                serverStatus = null
                                onStatus("Disconnected from server")
                            }
                        }) { Text("Disconnect") }
                    }
                    serverStatus?.let { st ->
                        Text(
                            "Server v${st.version} · Loudness ${st.analyzedLoudness}/${st.totalTracks} · Waveforms ${st.analyzedWaveform}/${st.totalTracks}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (serverLibraries.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text("Server Libraries", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        serverLibraries.forEach { lib ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(lib.name, fontWeight = FontWeight.Medium)
                                    Text("${lib.trackCount} tracks", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (isAdmin) {
                                    TextButton(onClick = {
                                        scope.launch {
                                            repository.scanServerLibrary(lib.id)
                                                .onSuccess { rep ->
                                                    repository.fetchServerLibraries().onSuccess { serverLibraries = it }
                                                    onStatus("Scanned ${lib.name}: +${rep.added} ~${rep.updated} -${rep.removed}")
                                                }
                                                .onFailure { onStatus("Scan failed: ${it.message}") }
                                        }
                                    }) { Text("Rescan") }
                                }
                            }
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !registerMode,
                            onClick = { registerMode = false },
                            label = { Text("Sign In") },
                        )
                        FilterChip(
                            selected = registerMode,
                            onClick = { registerMode = true },
                            label = { Text("Invite Register") },
                        )
                    }
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = { Text("Server URL (e.g. https://music.example.com)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (isCleartextNonLocal) {
                        Text(
                            "Using plain HTTP. Prefer HTTPS or Tailscale for remote servers.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (registerMode) {
                        OutlinedTextField(
                            value = inviteCode,
                            onValueChange = { inviteCode = it },
                            label = { Text("Invite Code") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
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
                            val result = if (registerMode) {
                                repository.registerServer(serverUrl, inviteCode, username, password)
                            } else {
                                repository.loginServer(serverUrl, username, password)
                            }
                            result
                                .onSuccess {
                                    password = ""
                                    inviteCode = ""
                                    connected = true
                                    onStatus("Signed in as $it")
                                }
                                .onFailure { onStatus("Auth failed: ${it.message}") }
                        }
                    }) { Text(if (registerMode) "Register & Sync" else "Connect & Sync") }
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
                            playback.onDiscordRpcSettingsChanged()
                        },
                    )
                }
                OutlinedTextField(
                    value = discordAppId,
                    onValueChange = {
                        discordAppId = it.filter(Char::isDigit)
                        repository.prefs.discordAppId = discordAppId
                        playback.onDiscordRpcSettingsChanged()
                    },
                    label = { Text("Discord Application ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        Spacer(Modifier.height(84.dp))
    }

    if (showChangePw) {
        AlertDialog(
            onDismissRequest = { showChangePw = false },
            title = { Text("Change Password") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = currentPw,
                        onValueChange = { currentPw = it },
                        label = { Text("Current password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newPw,
                        onValueChange = { newPw = it },
                        label = { Text("New password (8+ chars)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newPw.length < 8) {
                            onStatus("New password must be at least 8 characters")
                            return@TextButton
                        }
                        val cur = currentPw
                        val next = newPw
                        showChangePw = false
                        currentPw = ""
                        newPw = ""
                        scope.launch {
                            repository.changePassword(cur, next)
                                .onSuccess { onStatus("Password updated") }
                                .onFailure { onStatus("Password change failed: ${it.message}") }
                        }
                    },
                ) { Text("Update") }
            },
            dismissButton = {
                TextButton(onClick = { showChangePw = false }) { Text("Cancel") }
            },
        )
    }
}
