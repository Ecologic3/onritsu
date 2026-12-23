package app.onritsu.android.ui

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.onritsu.android.data.api.StatsResponseDto

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatsScreen(model: MainViewModel) {
    var range by rememberSaveable { mutableStateOf("month") }
    var stats by remember { mutableStateOf<StatsResponseDto?>(null) }

    LaunchedEffect(range) {
        stats = model.repository.fetchStats(range)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Listening Stats", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

            SectionCard("Top Tracks") {
                if (s.topTracks.isEmpty()) {
                    Text("No plays yet", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                s.topTracks.forEachIndexed { idx, t ->
                    RankRow(
                        text = "${idx + 1}. ${t.title} - ${t.artist}",
                        value = "${t.plays}",
                        onClick = {
                            model.launch {
                                val track = model.repository.findTrack(t.trackId)
                                if (track != null) {
                                    model.playback.playList(listOf(track), 0)
                                } else {
                                    model.show("Track not in library: ${t.title}")
                                }
                            }
                        },
                    )
                }
            }

            SectionCard("Top Artists") {
                if (s.topArtists.isEmpty()) {
                    Text("No plays yet", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                s.topArtists.forEachIndexed { idx, a ->
                    RankRow(text = "${idx + 1}. ${a.artist}", value = countOf(a.plays.toInt(), "play"))
                }
            }
        }
        Spacer(Modifier.height(84.dp))
    }
}

@Composable
private fun RankRow(text: String, value: String, onClick: (() -> Unit)? = null) {
    val tappable = if (onClick != null) Modifier.clickable(onClick = onClick).heightIn(min = 48.dp) else Modifier
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).then(tappable).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, modifier = Modifier.weight(1f).padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, color = MaterialTheme.colorScheme.primary)
    }
}
