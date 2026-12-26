package app.onritsu.android.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import app.onritsu.android.data.Period
import app.onritsu.android.data.PeriodUnit
import app.onritsu.android.data.SongPlays
import app.onritsu.android.data.Stats
import app.onritsu.android.data.StatsLayout
import app.onritsu.android.data.Tile
import app.onritsu.android.data.api.ArtistPlaysDto
import app.onritsu.android.data.api.TrackPlaysDto
import app.onritsu.android.player.PlaySource
import coil.compose.AsyncImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.LocalDate
import kotlin.math.roundToInt

private val RANGES = listOf("week" to "Week", "month" to "Month", "year" to "Year", "all" to "All time")
private const val WALL = 14
private const val FEW_SONGS = 4
private const val FEW_ARTISTS = 6
private const val FAINT = 0.13f
private val CHART = 160.dp
private val STRIP = 44.dp
private val BAR_GAP = 4.dp

/** From this width the songs are on the left and the rest is on the right. */
private val TWO_COLUMNS_FROM = 896.dp

/** The header and the ranges, which lie on the picture. */
private val HEAD = 104.dp

/** What is open and marked, and the covers for the bars. New with every answer. */
@Stable
private class StatsView(val stats: Stats, range: String, scope: CoroutineScope, context: Context) {
    val today: LocalDate = LocalDate.now()
    val songs = stats.plays.tracks
    val covers = CoverSheet(stats.covers, scope, context)
    val wall = StatsLayout.wall(songs.drop(1).take(WALL).mapIndexed { i, song -> SongPlays(i + 1, song.plays) })
    val unit: PeriodUnit
    val periods: List<Period>
    val records = StatsLayout.records(stats.plays.days)

    init {
        val (unit, periods) = StatsLayout.periods(stats.plays.days, range, today)
        this.unit = unit
        this.periods = periods
    }

    /** The song that stands out in all bars. */
    var marked by mutableStateOf<Int?>(null)
    var onWall by mutableIntStateOf(1)
    var openPeriod by mutableIntStateOf(periods.indexOfLast { it.plays > 0 })
    var allSongs by mutableStateOf(false)
    var openArtist by mutableStateOf<String?>(null)
    var allArtists by mutableStateOf(false)

    fun mark(track: Int) {
        marked = if (marked == track) null else track
        if (track in 1..WALL) onWall = track
    }
}

/** Small covers and their colors, loaded once each when a bar first shows them. */
@Stable
private class CoverSheet(private val models: List<Any?>, private val scope: CoroutineScope, private val context: Context) {
    private val asked = HashSet<Int>()
    private val fewAtOnce = Semaphore(4)
    val pictures = mutableStateMapOf<Int, ImageBitmap>()
    val accents = mutableStateMapOf<Int, Int>()

    fun want(track: Int) {
        val model = models[track] ?: return
        if (!asked.add(track)) return
        scope.launch {
            val cover: Bitmap = fewAtOnce.withPermit { loadSmallCover(context, model) } ?: return@launch
            pictures[track] = cover.asImageBitmap()
            AccentExtractor.fromSmallCover(cover)?.let { accents[track] = it }
        }
    }
}

@Composable
internal fun StatsPage(shell: Shell, entry: NavEntry) {
    val model = shell.model
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var range by rememberSaveable { mutableStateOf("month") }
    var view by remember { mutableStateOf<StatsView?>(null) }

    LaunchedEffect(range) {
        val next = StatsView(model.repository.fetchStats(range), range, scope, context)
        // First the color, so that nothing appears in another one.
        shell.pageAccent = AccentExtractor.fromCover(context, next.stats.covers.firstOrNull())
        view = next
    }
    DisposableEffect(shell) { onDispose { shell.pageAccent = null } }

    fun play(song: TrackPlaysDto) = model.launch {
        val track = model.repository.findTrack(song.trackId)
        if (track != null) {
            model.playback.playList(listOf(track), source = PlaySource(entry.page.key, Page.Fixed.STATS.label))
        } else {
            model.fail("Song not in library: ${song.title}")
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val shown = view
        val first = shown?.songs?.firstOrNull()
        val twoColumns = maxWidth >= TWO_COLUMNS_FROM
        val column = if (twoColumns) maxWidth / 2 else maxWidth
        val picture = min(min(if (twoColumns) 480.dp else maxWidth * 1.12f, 480.dp), maxHeight * 0.8f)
        val scroll = rememberScrollState()
        if (first != null) Behind(shown.stats.covers.first(), column, picture, fillsWidth = !twoColumns) { scroll.value }
        Column(Modifier.fillMaxSize()) {
            PageHeader(shell, entry, Page.Fixed.STATS.label)
            Column(Modifier.weight(1f).verticalScroll(scroll).padding(bottom = 24.dp)) {
                Row(Modifier.padding(horizontal = inset - TEXT_ACTION_SIDES)) {
                    RANGES.forEach { (key, label) ->
                        TextAction(
                            label,
                            onClick = { range = key },
                            color = if (range == key) colors.accent else if (first != null) colors.text else colors.muted,
                            modifier = Modifier.semantics { selected = range == key },
                        )
                    }
                }
                if (shown == null) return@Column
                if (twoColumns) {
                    Row {
                        Column(Modifier.width(column)) { Songs(shown, column, picture, ::play) }
                        Column(Modifier.width(column)) { Activity(shell, shown, column, ::play) }
                    }
                } else {
                    Songs(shown, column, picture, ::play)
                    Activity(shell, shown, column, ::play)
                }
            }
        }
    }
}

/**
 * The cover of the most played song behind the header, up to the edges of the screen. It moves with the page,
 * but its top stays faint to keep the header readable.
 */
@Composable
private fun Behind(cover: Any?, width: Dp, height: Dp, fillsWidth: Boolean, scrolled: () -> Int) {
    if (cover == null) return
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    val top = with(density) { insets.getTop(density).toDp() }
    val left = if (fillsWidth) with(density) { insets.getLeft(density, direction).toDp() } else 0.dp
    val right = if (fillsWidth) with(density) { insets.getRight(density, direction).toDp() } else 0.dp
    AsyncImage(
        model = cover,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .offset(-left, -top)
            .wrapContentSize(Alignment.TopStart, unbounded = true)
            .size(width + left + right, height + top)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                val up = -scrolled().toFloat()
                translate(top = up) { this@drawWithContent.drawContent() }
                // The stops go from 0 to 1, or a row at the end can stay without the fade.
                drawRect(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.22f),
                        0.57f to Color.Black.copy(alpha = 0.3f),
                        1f to Color.Black,
                        endY = size.height * 0.42f,
                    ),
                    blendMode = BlendMode.DstIn,
                )
                drawRect(
                    Brush.verticalGradient(listOf(Color.Black, Color.Transparent), startY = up + size.height * 0.55f, endY = up + size.height * 0.97f),
                    blendMode = BlendMode.DstIn,
                )
            },
    )
}

/** The most played song, the totals and the wall of the songs that follow. */
@Composable
private fun Songs(view: StatsView, width: Dp, picture: Dp, onPlay: (TrackPlaysDto) -> Unit) {
    val colors = colors
    val plays = view.stats.plays
    view.songs.firstOrNull()?.let { first ->
        Row(
            // Down to the lower edge of the picture.
            Modifier.fillMaxWidth().heightIn(min = picture - HEAD).padding(start = inset, end = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                "${first.plays}",
                color = colors.accent,
                style = TextStyle(fontSize = 84.dp.asText(), lineHeight = 0.82.em, fontWeight = FontWeight.Black, letterSpacing = (-3).dp.asText(), fontFeatureSettings = "tnum"),
            )
            Column(Modifier.weight(1f)) {
                Line(first.title, size = 20.sp, weight = FontWeight.Bold, maxLines = 2, lineHeight = 1.15.em)
                Line(first.artist, size = 13.sp, color = colors.muted)
            }
            IconAction(Glyph.PLAY, "Play ${first.title}", onClick = { onPlay(first) })
        }
    }
    Row(Modifier.padding(start = inset, top = 20.dp, end = inset), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Total(listeningTime(plays.totalListenedMs), "Listening time", Modifier.weight(1.35f))
        Total("${plays.totalPlays}", "Plays", Modifier.weight(1f))
        Total("${view.songs.size}", "Songs", Modifier.weight(1f))
    }
    if (view.wall.tiles.isEmpty()) return
    SectionHeading("Top songs")
    val scale = width.value / 100.0
    Box(Modifier.width(width).height((view.wall.height * scale).dp)) {
        for (tile in view.wall.tiles) {
            val track = tile.track ?: continue
            val song = view.songs[track]
            Box(
                Modifier
                    .offset((tile.x * scale).dp, (tile.y * scale).dp)
                    .size((tile.w * scale).dp, (tile.h * scale).dp)
                    .padding(1.dp)
                    .clickable(role = Role.Button) { view.mark(track) }
                    .semantics(mergeDescendants = true) {
                        contentDescription = "${song.title}: ${countOf(song.plays)}"
                        selected = view.marked == track
                    },
                contentAlignment = Alignment.BottomStart,
            ) {
                Cover(view.stats.covers[track], Modifier.matchParentSize(), radius = 0.dp)
                Text(
                    "${song.plays}",
                    Modifier.padding(start = 7.dp, bottom = 3.dp),
                    color = Color.White,
                    style = TextStyle(
                        fontSize = (minOf(tile.w, tile.h) * 1.05).coerceIn(14.0, 64.0).dp.asText(),
                        lineHeight = 1.1.em,
                        fontWeight = FontWeight.Black,
                        shadow = Shadow(Color.Black, blurRadius = with(LocalDensity.current) { 6.dp.toPx() }),
                        fontFeatureSettings = "tnum",
                    ),
                )
                if (view.onWall == track) Spacer(Modifier.matchParentSize().border(3.dp, colors.accent))
            }
        }
    }
    val chosen = view.songs[view.onWall]
    Row(
        Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(start = inset, top = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Line(chosen.title, size = 17.sp, weight = FontWeight.Medium)
            Line(chosen.artist, size = 13.sp, color = colors.muted)
        }
        PlaysAndTime(chosen.plays, chosen.listenedMs)
        IconAction(Glyph.PLAY, "Play ${chosen.title}", onClick = { onPlay(chosen) })
    }
}

/** The bars of the days, the artists and the records. */
@Composable
private fun Activity(shell: Shell, view: StatsView, width: Dp, onPlay: (TrackPlaysDto) -> Unit) {
    val period = view.periods.getOrNull(view.openPeriod) ?: return
    val inner = width - inset * 2
    SectionHeading(
        when (view.unit) {
            PeriodUnit.DAY -> "Daily activity"
            PeriodUnit.WEEK -> "Weekly activity"
            PeriodUnit.MONTH -> "Monthly activity"
            PeriodUnit.YEAR -> "Yearly activity"
        },
    )
    Periods(view, inner)
    Row(Modifier.fillMaxWidth().padding(start = inset, top = 16.dp, end = inset, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Line(period.name, Modifier.weight(1f).alignByBaseline(), size = 17.sp, weight = FontWeight.Medium, digits = true)
        Line("${countOf(period.plays)}, ${listeningTime(period.listenedMs)}", Modifier.alignByBaseline(), size = 13.sp, color = colors.muted, digits = true)
    }
    SongRows(view, if (view.allSongs) period.songs else period.songs.take(FEW_SONGS), onPlay)
    if (period.songs.size > FEW_SONGS) {
        MoreAction(if (view.allSongs) "Show less" else "Show all ${period.songs.size}") { view.allSongs = !view.allSongs }
    }

    SectionHeading("Top artists")
    val artists = view.stats.plays.artists
    val most = artists.maxOf { it.plays }
    for (artist in if (view.allArtists) artists else artists.take(FEW_ARTISTS)) {
        ArtistRow(view, artist, inner * (artist.plays.toFloat() / most), onPlay) { shell.open(Page.Artist(artist.artist)) }
    }
    if (artists.size > FEW_ARTISTS) {
        MoreAction(if (view.allArtists) "Show less" else "Show all ${artists.size}") { view.allArtists = !view.allArtists }
    }

    SectionHeading("Records")
    val (repeat, busiest) = view.records
    fun nameOf(day: String) = StatsLayout.dayName(LocalDate.parse(day), view.today)
    if (repeat?.track != null && repeat.plays > 1) {
        Record("On repeat", "${view.songs[repeat.track].title}, ${repeat.plays} times on ${nameOf(repeat.day)}")
    }
    if (busiest != null) Record("Busiest day", "${nameOf(busiest.day)}, ${countOf(busiest.plays)}")
    Record("Skipped", "${view.stats.plays.skippedPlays}")
}

@Composable
private fun Periods(view: StatsView, width: Dp) {
    val colors = colors
    val count = view.periods.size
    val barWidth = min(64.dp, (width - BAR_GAP * (count - 1)) / count)
    val most = view.periods.maxOf { it.plays }.coerceAtLeast(1)
    Row(
        Modifier.padding(horizontal = inset).heightIn(min = 216.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(BAR_GAP),
    ) {
        view.periods.forEachIndexed { i, period ->
            val isOpen = view.openPeriod == i
            val shown = view.marked?.let { marked -> period.songs.find { it.track == marked }?.plays ?: 0L } ?: period.plays
            Column(
                Modifier
                    .width(barWidth)
                    .heightIn(min = 216.dp)
                    .clickable(role = Role.Button) {
                        view.openPeriod = i
                        view.allSongs = false
                    }
                    .semantics(mergeDescendants = true) {
                        contentDescription = "${period.name}: ${countOf(period.plays)}"
                        selected = isOpen
                    },
                verticalArrangement = Arrangement.Bottom,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val color = if (isOpen) colors.text else colors.muted
                if (shown > 0) {
                    Line("$shown", Modifier.padding(bottom = 4.dp), size = 13.sp, color = color, weight = FontWeight.Medium, digits = true)
                }
                if (period.plays > 0) Bar(view, period.songs, barWidth, (CHART * (period.plays.toFloat() / most)).coerceAtLeast(3.dp))
                // Twelve dates are too many for one line.
                val label = if (view.unit != PeriodUnit.WEEK || count < 8 || i % 2 == 0) period.label else ""
                Box(
                    Modifier.fillMaxWidth().height(32.dp).drawBehind {
                        val line = 2.dp.toPx()
                        if (isOpen) drawRect(colors.accent, Offset(0f, size.height - line), Size(size.width, line))
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, color = color, fontSize = 13.sp, softWrap = false, textAlign = TextAlign.Center, modifier = Modifier.wrapContentWidth(unbounded = true))
                }
            }
        }
    }
}

/** A bar is a small wall of covers, in which each play has the same space. */
@Composable
private fun Bar(view: StatsView, songs: List<SongPlays>, width: Dp, height: Dp) {
    val colors = colors
    val tiles = remember(songs, width, height) { StatsLayout.bar(songs, width.value.toDouble(), height.value.toDouble()) }
    // Two ranges can have the same tiles, each with covers of its own.
    LaunchedEffect(view, tiles) { tiles.forEach { tile -> tile.track?.let(view.covers::want) } }
    val faint by animateFloatAsState(if (view.marked == null) 1f else FAINT, tween(200), label = "faint")
    Spacer(
        Modifier.size(width, height).drawBehind {
            for (tile in tiles) {
                val alpha = if (tile.track != null && tile.track == view.marked) 1f else faint
                drawTile(tile, view.covers, colors, alpha)
            }
        },
    )
}

private fun DrawScope.drawTile(tile: Tile, covers: CoverSheet, colors: OnritsuColors, alpha: Float) {
    val gap = 1.dp.toPx()
    val left = tile.x.dp.toPx()
    val top = tile.y.dp.toPx()
    val area = Size((tile.w.dp.toPx() - gap).coerceAtLeast(1f), (tile.h.dp.toPx() - gap).coerceAtLeast(1f))
    val picture = tile.track?.let { covers.pictures[it] }
    // A cover that would lose most of itself in a wide tile stays whole, next to its color.
    val isWide = tile.h > STRIP.value - 4 && tile.w > tile.h * 1.6
    val accent = tile.track?.let { covers.accents[it] }
    val color = if (isWide && accent != null) Color(AccentColor.forTheme(accent, colors.isDark)) else colors.idle
    if (picture == null || isWide) drawRect(color, Offset(left, top), area, alpha = alpha)
    if (picture == null) return
    val width = if (isWide) area.height else area.width
    val scale = maxOf(width / picture.width, area.height / picture.height)
    val part = IntSize((width / scale).roundToInt().coerceIn(1, picture.width), (area.height / scale).roundToInt().coerceIn(1, picture.height))
    drawImage(
        picture,
        srcOffset = IntOffset((picture.width - part.width) / 2, (picture.height - part.height) / 2),
        srcSize = part,
        dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
        dstSize = IntSize(width.roundToInt().coerceAtLeast(1), area.height.roundToInt().coerceAtLeast(1)),
        alpha = alpha,
    )
}

@Composable
private fun ArtistRow(view: StatsView, artist: ArtistPlaysDto, width: Dp, onPlay: (TrackPlaysDto) -> Unit, onOpenArtist: () -> Unit) {
    val isOpen = view.openArtist == artist.artist
    val songs = remember(artist) { artist.tracks.map { SongPlays(it, view.songs[it].plays, view.songs[it].listenedMs) } }
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) {
                view.openArtist = if (isOpen) null else artist.artist
                view.marked = null
            }
            .semantics(mergeDescendants = true) { stateDescription = if (isOpen) "Expanded" else "Collapsed" }
            .padding(horizontal = inset, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Line(
                artist.artist,
                Modifier.weight(1f).alignByBaseline(),
                size = 16.sp,
                weight = FontWeight.Medium,
                color = if (isOpen) colors.accent else Color.Unspecified,
            )
            Line("${countOf(artist.plays)}, ${listeningTime(artist.listenedMs)}", Modifier.alignByBaseline(), size = 13.sp, color = colors.muted, digits = true)
        }
        Bar(view, songs, width.coerceAtLeast(3.dp), STRIP)
    }
    if (isOpen) {
        SongRows(view, songs, onPlay)
        MoreAction("Go to artist", onOpenArtist)
    }
}

@Composable
private fun SongRows(view: StatsView, rows: List<SongPlays>, onPlay: (TrackPlaysDto) -> Unit) {
    val colors = colors
    for (row in rows) {
        val song = view.songs[row.track]
        val isMarked = view.marked == row.track
        Row(
            Modifier.fillMaxWidth().drawBehind { if (isMarked) drawRect(colors.soft) }.padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .clickable(role = Role.Button) { view.mark(row.track) }
                    .semantics { selected = isMarked }
                    .heightIn(min = 52.dp)
                    .padding(start = inset, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Cover(view.stats.covers[row.track], Modifier.size(42.dp))
                Column(Modifier.weight(1f)) {
                    Line(song.title)
                    Line(song.artist, size = 13.sp, color = colors.muted)
                }
                PlaysAndTime(row.plays, row.listenedMs)
            }
            IconAction(Glyph.PLAY, "Play ${song.title}", onClick = { onPlay(song) })
        }
    }
}

@Composable
private fun PlaysAndTime(plays: Long, listenedMs: Long) {
    Column(horizontalAlignment = Alignment.End) {
        Line(countOf(plays), digits = true)
        Line(listeningTime(listenedMs), size = 13.sp, color = colors.muted, digits = true)
    }
}

@Composable
private fun Total(value: String, label: String, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}) {
        Line(value, size = 25.sp, weight = FontWeight.Bold, digits = true, lineHeight = 1.1.em)
        Line(label, size = 13.sp, color = colors.muted)
    }
}

/** Like a [SettingRow], but with room for a long value. */
@Composable
private fun Record(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.heightIn(min = 48.dp).padding(horizontal = inset, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Line(label, Modifier.weight(0.4f))
        Line(value, Modifier.weight(0.6f), color = colors.muted, digits = true, align = TextAlign.End, maxLines = 3)
    }
}

@Composable
private fun MoreAction(label: String, onClick: () -> Unit) {
    TextAction(label, onClick, Modifier.padding(start = inset - TEXT_ACTION_SIDES))
}

/** For numbers that belong to a picture and must not grow with the font size. */
@Composable
private fun Dp.asText(): TextUnit = with(LocalDensity.current) { toSp() }

private fun countOf(plays: Long) = if (plays == 1L) "1 play" else "$plays plays"

/** For example "12h 5m". */
internal fun listeningTime(ms: Long): String {
    val minutes = ms / 60_000L
    return if (minutes >= 60L) "${minutes / 60L}h ${minutes % 60L}m" else "${minutes}m"
}
