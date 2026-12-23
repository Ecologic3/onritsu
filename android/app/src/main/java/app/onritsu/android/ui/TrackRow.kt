package app.onritsu.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.onritsu.android.data.db.TrackEntity
import coil.compose.AsyncImage

/** A track line with the full action menu, used by every list. */
@Composable
fun LibraryTrackRow(
    model: MainViewModel,
    track: TrackEntity,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    onRemoveFromPlaylist: (() -> Unit)? = null,
) {
    val coverModel = remember(track) { model.repository.resolveCoverModel(track) }
    TrackRow(
        track = track,
        coverModel = coverModel,
        isPlaying = isPlaying,
        onClick = onClick,
        onToggleFavorite = { model.toggleFavorite(track) },
        onPlayNext = { model.playNext(track) },
        onAddToQueue = { model.addToQueue(track) },
        onAddToPlaylist = { model.playlistPickerTrack = track },
        onDownloadOffline = if (model.serverConnected) {
            { model.repository.enqueueDownloads(listOf(track)) }
        } else null,
        onRemoveOffline = { model.removeOfflineCopy(track) },
        onMoveUp = onMoveUp,
        onMoveDown = onMoveDown,
        onRemoveFromPlaylist = onRemoveFromPlaylist,
        canEditTags = { model.canEditTags(track) },
        onEditTags = { model.openTagEditor(track) },
    )
}

@Composable
private fun TrackRow(
    track: TrackEntity,
    coverModel: Any?,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onDownloadOffline: (() -> Unit)?,
    onRemoveOffline: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onRemoveFromPlaylist: (() -> Unit)?,
    canEditTags: () -> Boolean,
    onEditTags: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    val rowBg = if (isPlaying) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    } else {
        Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(rowBg)
            .clickable(onClick = onClick)
            .padding(start = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (coverModel != null) {
                AsyncImage(
                    model = coverModel,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(44.dp),
                )
            } else {
                Icon(
                    imageVector = Icons.Default.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (isPlaying) FontWeight.Bold else FontWeight.Medium,
                color = if (isPlaying) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyLarge,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (track.isAvailableOffline) {
                    Icon(
                        imageVector = Icons.Default.CloudDone,
                        contentDescription = "Offline ready",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = buildString {
                        append(track.artist)
                        if (!track.album.isNullOrBlank()) {
                            append(" · ")
                            append(track.album)
                        }
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Text(
            text = formatMs(track.durationMs),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp),
        )

        IconButton(onClick = onToggleFavorite, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = if (track.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                contentDescription = if (track.isFavorite) "Remove from favorites" else "Add to favorites",
                tint = if (track.isFavorite) Color(0xFFFB7185) else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(19.dp),
            )
        }

        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "More options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("Play Next") },
                    onClick = {
                        menuOpen = false
                        onPlayNext()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Add to Queue") },
                    onClick = {
                        menuOpen = false
                        onAddToQueue()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Add to Playlist") },
                    onClick = {
                        menuOpen = false
                        onAddToPlaylist()
                    },
                )
                if (track.source == "remote" && track.offlinePath.isNullOrBlank() && onDownloadOffline != null) {
                    DropdownMenuItem(
                        text = { Text("Download Offline") },
                        onClick = {
                            menuOpen = false
                            onDownloadOffline()
                        },
                    )
                }
                if (track.source == "remote" && !track.offlinePath.isNullOrBlank()) {
                    DropdownMenuItem(
                        text = { Text("Remove Offline Copy") },
                        onClick = {
                            menuOpen = false
                            onRemoveOffline()
                        },
                    )
                }
                if (onMoveUp != null) {
                    DropdownMenuItem(
                        text = { Text("Move Up") },
                        onClick = {
                            menuOpen = false
                            onMoveUp()
                        },
                    )
                }
                if (onMoveDown != null) {
                    DropdownMenuItem(
                        text = { Text("Move Down") },
                        onClick = {
                            menuOpen = false
                            onMoveDown()
                        },
                    )
                }
                if (onRemoveFromPlaylist != null) {
                    DropdownMenuItem(
                        text = { Text("Remove from Playlist") },
                        onClick = {
                            menuOpen = false
                            onRemoveFromPlaylist()
                        },
                    )
                }
                if (canEditTags()) {
                    DropdownMenuItem(
                        text = { Text("Edit Tags") },
                        onClick = {
                            menuOpen = false
                            onEditTags()
                        },
                    )
                }
            }
        }
    }
}
