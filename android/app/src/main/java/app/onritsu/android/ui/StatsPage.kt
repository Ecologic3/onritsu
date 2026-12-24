package app.onritsu.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.onritsu.android.data.api.DailyPlaysDto
import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.api.TopTrackStatDto
import app.onritsu.android.player.PlaySource
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val RANGES = listOf("week" to "Week", "month" to "Month", "year" to "Year", "all" to "All time")

@Composable
internal fun StatsPage(shell: Shell, entry: NavEntry) {
    val model = shell.model
    var range by rememberSaveable { mutableStateOf("month") }
    var stats by remember { mutableStateOf<StatsResponseDto?>(null) }

    LaunchedEffect(range) {
        stats = model.repository.fetchStats(range)
    }

    fun play(song: TopTrackStatDto) = model.launch {
        val track = model.repository.findTrack(song.trackId)
        if (track != null) {
            model.playback.playList(listOf(track), source = PlaySource(entry.page.key, Page.Fixed.STATS.label))
        } else {
            model.fail("Song not in library: ${song.title}")
        }
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader(shell, entry, Page.Fixed.STATS.label)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(Modifier.padding(horizontal = inset - TEXT_ACTION_SIDES)) {
                RANGES.forEach { (key, label) ->
                    TextAction(
                        label,
                        onClick = { range = key },
                        color = if (range == key) colors.accent else colors.muted,
                        modifier = Modifier.semantics { selected = range == key },
                    )
                }
            }
            stats?.let { shown ->
                SettingRow("Plays", value = "${shown.totalPlays}")
                SettingRow("Listening time", value = listeningTime(shown.totalListenedMs))
                SettingRow("Completed", value = "${shown.completedPlays}")
                SettingRow("Skipped", value = "${shown.skippedPlays}")
                if (shown.daily.isNotEmpty()) {
                    SectionHeading("Daily activity")
                    DailyBars(shown.daily)
                }
                if (shown.topTracks.isNotEmpty()) {
                    SectionHeading("Top songs")
                    val most = shown.topTracks.maxOf { it.plays }
                    shown.topTracks.forEach { RankRow("${it.artist} - ${it.title}", it.plays, most, onClick = { play(it) }) }
                }
                if (shown.topArtists.isNotEmpty()) {
                    SectionHeading("Top artists")
                    val most = shown.topArtists.maxOf { it.plays }
                    shown.topArtists.forEach { RankRow(it.artist, it.plays, most, onClick = { shell.open(Page.Artist(it.artist)) }) }
                }
            }
        }
    }
}

/** For example "12h 5m". */
internal fun listeningTime(ms: Long): String {
    val minutes = ms / 60_000L
    return if (minutes >= 60L) "${minutes / 60L}h ${minutes % 60L}m" else "${minutes}m"
}

private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/** For example "24 Dec 2026", from "2026-12-24". */
internal fun dateText(day: String): String = LocalDate.parse(day).format(DATE)

@Composable
private fun DailyBars(days: List<DailyPlaysDto>) {
    val colors = colors
    val most = days.maxOf { it.plays }.coerceAtLeast(1)
    Column(Modifier.padding(start = inset, top = 8.dp, end = inset)) {
        Spacer(
            Modifier
                .fillMaxWidth()
                .height(96.dp)
                .semantics { contentDescription = days.joinToString { "${dateText(it.day)}: ${it.plays}" } }
                .drawBehind {
                    val gap = 2.dp.toPx()
                    val width = ((size.width - gap * (days.size - 1)) / days.size).coerceIn(1f, 40.dp.toPx())
                    days.forEachIndexed { i, day ->
                        val height = size.height * (day.plays.toFloat() / most).coerceAtLeast(0.03f)
                        drawRect(colors.accent, Offset(i * (width + gap), size.height - height), Size(width, height))
                    }
                },
        )
        // Ends where the bars end.
        val width = maxOf(180, days.size * 42 - 2).dp
        Row(Modifier.widthIn(max = width).fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Line(dateText(days.first().day), size = 12.5.sp, color = colors.muted, digits = true)
            if (days.size > 1) Line(dateText(days.last().day), size = 12.5.sp, color = colors.muted, digits = true)
        }
    }
}

@Composable
private fun RankRow(name: String, plays: Long, most: Long, onClick: () -> Unit) {
    val colors = colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = inset, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Line(name, Modifier.weight(0.56f))
        Spacer(
            Modifier.weight(0.44f).height(6.dp).drawBehind {
                drawRect(colors.idle)
                drawRect(colors.accent, size = Size(size.width * plays / most.coerceAtLeast(1), size.height))
            },
        )
        Line("$plays", Modifier.widthIn(min = 28.dp), color = colors.muted, digits = true, align = TextAlign.End)
    }
}
