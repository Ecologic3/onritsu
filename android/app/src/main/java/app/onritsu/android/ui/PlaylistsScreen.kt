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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.api.ImportM3u8ResponseDto
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.TrackEntity

@Composable
fun PlaylistsScreen(model: MainViewModel, nav: NavState, onNavigate: (NavState) -> Unit) {
    val playlists by model.playlists.collectAsStateWithLifecycle()
    val favorites by model.favorites.collectAsStateWithLifecycle()
    val mostPlayed by model.mostPlayed.collectAsStateWithLifecycle()
    val recentlyAdded by model.recentlyAdded.collectAsStateWithLifecycle()
    val neverPlayed by model.neverPlayed.collectAsStateWithLifecycle()
    var renamingId by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingId by rememberSaveable { mutableStateOf<String?>(null) }
    var showM3u8Import by rememberSaveable { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()

    val custom = playlists ?: return
    fun smartTracks(smart: SmartPlaylist): List<TrackEntity>? = when (smart) {
        SmartPlaylist.FAVORITES -> favorites
        SmartPlaylist.MOST_PLAYED -> mostPlayed
        SmartPlaylist.RECENTLY_ADDED -> recentlyAdded
        SmartPlaylist.NEVER_PLAYED -> neverPlayed
    }

    fun openPage(key: String, next: NavState) {
        pages.removeState(key)
        onNavigate(next)
    }

    val opened = custom.firstOrNull { it.id == nav.playlistId }
    val close = { onNavigate(nav.copy(smartPlaylist = null, playlistId = null)) }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        when {
            opened != null -> pages.SaveableStateProvider("playlist:${opened.id}") {
                CustomPlaylistPage(model, opened, onRename = { renamingId = opened.id }, onBack = close)
            }
            nav.smartPlaylist != null -> pages.SaveableStateProvider("smart:${nav.smartPlaylist.name}") {
                val tracks = smartTracks(nav.smartPlaylist)
                PlaylistPage(model, nav.smartPlaylist.label, tracks, onBack = close)
            }
            else -> pages.SaveableStateProvider("lists") {
                PlaylistLists(
                    model = model,
                    smartCount = { smartTracks(it)?.size },
                    playlists = custom,
                    onOpenSmart = { openPage("smart:${it.name}", nav.copy(smartPlaylist = it, playlistId = null)) },
                    onOpen = { openPage("playlist:${it.id}", nav.copy(playlistId = it.id, smartPlaylist = null)) },
                    onRename = { renamingId = it.id },
                    onDelete = { deletingId = it.id },
                    onImportM3u8 = { showM3u8Import = true },
                )
            }
        }
    }

    custom.firstOrNull { it.id == renamingId }?.let { pl ->
        RenamePlaylistDialog(
            playlist = pl,
            onDismiss = { renamingId = null },
            onSave = {
                renamingId = null
                model.renamePlaylist(pl, it)
            },
        )
    }

    custom.firstOrNull { it.id == deletingId }?.let { pl ->
        ConfirmDialog(
            title = "Delete Playlist",
            text = pl.name,
            confirmLabel = "Delete",
            onConfirm = {
                deletingId = null
                model.deletePlaylist(pl)
            },
            onDismiss = { deletingId = null },
        )
    }

    if (showM3u8Import) {
        M3u8ImportDialog(model, onDismiss = { showM3u8Import = false })
    }
    model.m3u8Result?.let { result ->
        M3u8ResultDialog(result, onDismiss = { model.m3u8Result = null })
    }
}

@Composable
private fun PlaylistLists(
    model: MainViewModel,
    smartCount: (SmartPlaylist) -> Int?,
    playlists: List<PlaylistEntity>,
    onOpenSmart: (SmartPlaylist) -> Unit,
    onOpen: (PlaylistEntity) -> Unit,
    onRename: (PlaylistEntity) -> Unit,
    onDelete: (PlaylistEntity) -> Unit,
    onImportM3u8: () -> Unit,
) {
    var newName by rememberSaveable { mutableStateOf("") }
    Column {
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Smart Playlists",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onImportM3u8) { Text("Import .m3u8") }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(state = rememberLazyListState(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(SmartPlaylist.entries, key = { "smart:${it.name}" }) { smart ->
                GroupRow(
                    title = smart.label,
                    count = smartCount(smart) ?: 0,
                    onClick = { onOpenSmart(smart) },
                    background = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                    countColor = MaterialTheme.colorScheme.primary,
                )
            }
            item(key = "new") {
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
                        enabled = newName.isNotBlank(),
                        onClick = {
                            model.createPlaylist(newName.trim())
                            newName = ""
                        },
                    ) { Text("Add") }
                }
            }
            items(playlists, key = { it.id }) { pl ->
                PlaylistRow(pl, onOpen = { onOpen(pl) }, onRename = { onRename(pl) }, onDelete = { onDelete(pl) })
            }
            item(key = "footer") { Spacer(Modifier.height(84.dp)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistRow(playlist: PlaylistEntity, onOpen: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onOpen)
            .padding(14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            playlist.name,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.align(Alignment.CenterVertically).padding(end = 8.dp),
        )
        Row {
            TextButton(onClick = onRename) { Text("Rename") }
            TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun CustomPlaylistPage(model: MainViewModel, playlist: PlaylistEntity, onRename: () -> Unit, onBack: () -> Unit) {
    val tracks by remember(playlist.id) { model.repository.observePlaylistTracks(playlist.id) }
        .collectAsStateWithLifecycle(initialValue = null)
    PlaylistPage(model, playlist.name, tracks, onBack, playlist, onRename)
}

@Composable
private fun PlaylistPage(
    model: MainViewModel,
    title: String,
    tracks: List<TrackEntity>?,
    onBack: () -> Unit,
    playlist: PlaylistEntity? = null,
    onRename: (() -> Unit)? = null,
) {
    val current by model.currentTrack.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val list = tracks ?: return
    Column {
        DetailHeader(backLabel = "Playlists", title = title, onBack = onBack) {
            if (onRename != null) OutlinedButton(onClick = onRename) { Text("Rename") }
            CollectionActions(model, list)
        }
        LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsIndexed(list, key = { _, t -> t.id }, contentType = { _, _ -> "track" }) { idx, track ->
                LibraryTrackRow(
                    model = model,
                    track = track,
                    isPlaying = track.id == current?.id,
                    onClick = { model.playback.playList(list, idx) },
                    onMoveUp = if (playlist != null && idx > 0) {
                        { model.reorderPlaylist(playlist, list.withMoved(idx, idx - 1)) }
                    } else null,
                    onMoveDown = if (playlist != null && idx < list.lastIndex) {
                        { model.reorderPlaylist(playlist, list.withMoved(idx, idx + 1)) }
                    } else null,
                    onRemoveFromPlaylist = if (playlist != null) {
                        { model.removeFromPlaylist(playlist, track) }
                    } else null,
                )
            }
            item(key = "footer") { Spacer(Modifier.height(84.dp)) }
        }
    }
}

@Composable
private fun RenamePlaylistDialog(playlist: PlaylistEntity, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var draft by rememberSaveable(playlist.id) { mutableStateOf(playlist.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename Playlist") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("Playlist name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(enabled = draft.isNotBlank(), onClick = { onSave(draft.trim()) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun M3u8ImportDialog(model: MainViewModel, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import .m3u8 Playlist") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Playlist name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = model.m3u8Draft,
                    onValueChange = { model.m3u8Draft = it },
                    label = { Text(".m3u8 content") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && model.m3u8Draft.isNotBlank(),
                onClick = {
                    onDismiss()
                    model.importM3u8(name.trim())
                },
            ) { Text("Import") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun M3u8ResultDialog(result: ImportM3u8ResponseDto, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(result.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${result.matched} matched · ${result.unmatched} unmatched")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(result.unmatchedEntries) { entry ->
                        Text(entry, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
