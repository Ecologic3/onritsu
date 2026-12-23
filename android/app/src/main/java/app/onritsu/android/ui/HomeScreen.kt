package app.onritsu.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun HomeScreen(model: MainViewModel, onOpenImport: () -> Unit) {
    val allTracks by model.allTracks.collectAsStateWithLifecycle()
    val offlineTracks by model.offlineTracks.collectAsStateWithLifecycle()
    val playlists by model.playlists.collectAsStateWithLifecycle()
    val quickPlay by model.quickPlayTracks.collectAsStateWithLifecycle()
    val current by model.currentTrack.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    val tracks = allTracks ?: return
    val mix = quickPlay ?: return
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "header") {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Onritsu 音律",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = onOpenImport) { Text("Import") }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("Tracks", tracks.size.toString(), Modifier.weight(1f))
                StatTile("On Phone", offlineTracks.orEmpty().size.toString(), Modifier.weight(1f))
                StatTile("Playlists", playlists.orEmpty().size.toString(), Modifier.weight(1f))
            }
            Spacer(Modifier.height(14.dp))
            Text("Quick Play", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }

        if (tracks.isEmpty()) {
            item(key = "empty") {
                SectionCard("No tracks yet") {}
            }
        } else {
            itemsIndexed(mix, key = { _, t -> t.id }, contentType = { _, _ -> "track" }) { idx, track ->
                LibraryTrackRow(
                    model = model,
                    track = track,
                    isPlaying = track.id == current?.id,
                    onClick = { model.playback.playList(mix, idx) },
                )
            }
        }
        item(key = "footer") { Spacer(Modifier.height(84.dp)) }
    }
}
