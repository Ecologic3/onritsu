package app.onritsu.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.db.PlaylistEntity

/** Every page of the app. Always open on wide screens, a drawer on narrow ones. */
@Composable
internal fun SideMenu(shell: Shell, width: Dp) {
    val model = shell.model
    val queue = shell.queue
    val songs by model.allTracks.collectAsStateWithLifecycle()
    val favorites by model.favorites.collectAsStateWithLifecycle()
    val sizes by model.playlistSizes.collectAsStateWithLifecycle()
    val open = shell.nav.page.menuKey
    val playing = queue.source?.key
    val colors = colors
    val listState = rememberLazyListState()
    val saved = shell.playlists.orEmpty()
    var isMoving by remember { mutableStateOf(false) }
    val reorder = rememberReorder<PlaylistEntity>(listState, keyOf = { "playlist:${it.id}" })
    val playlists = reorder.rows(saved) { rows, from, to -> model.orderPlaylists(rows.withMoved(from, to), onFailed = reorder::restore) }
    LaunchedEffect(saved) { reorder.saved(saved) }

    // Ends when the menu closes or another page opens.
    val isShown = LocalWide.current || shell.isDrawerOpen()
    LaunchedEffect(isShown, shell.nav.entry.id, saved.size > 1) { isMoving = false }

    @Composable
    fun Playlist(playlist: PlaylistEntity, at: Int, modifier: Modifier = Modifier) {
        val page = Page.Playlist(playlist.id)
        MenuRow(
            Glyph.LIST,
            playlist.name,
            onClick = { shell.open(page) },
            modifier = modifier,
            count = sizes?.let { "${it[playlist.id] ?: 0}" }.orEmpty(),
            isOpen = open == page.key,
            isPlaying = playing == page.key,
            handle = if (isMoving) ({ Handle(reorder, at, playlists.size, playlist.name) }) else null,
        )
    }

    fun LazyListScope.page(page: Page, glyph: Glyph, label: String, count: String = "") {
        item(key = page.key) {
            MenuRow(glyph, label, onClick = { shell.open(page) }, count = count, isOpen = open == page.key, isPlaying = playing == page.key)
        }
    }

    fun LazyListScope.page(page: Page.Fixed, count: Int? = null) = page(page, page.icon, page.label, count?.toString().orEmpty())

    Column(
        Modifier
            .fillMaxHeight()
            .drawBehind {
                drawRect(colors.up)
                val line = 1.dp.toPx()
                drawRect(colors.line, topLeft = Offset(size.width - line, 0f), size = Size(line, size.height))
            }
            .windowInsetsPadding(
                WindowInsets.systemBars.union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Vertical + WindowInsetsSides.Start),
            )
            .width(width),
    ) {
        Row(
            Modifier.padding(start = 18.dp, top = 14.dp, end = 18.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlyphIcon(Glyph.LOGO, tint = colors.accent)
            Line("Onritsu", size = 18.sp, weight = FontWeight.Bold)
        }
        MovableRows(reorder, isMoving, Modifier.weight(1f), lifted = { at -> playlists.getOrNull(at)?.let { Playlist(it, at) } }) {
            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 12.dp)) {
                item(key = "now") {
                    MenuRow(Glyph.NOW, "Now playing", onClick = shell::showNowPlaying, enabled = queue.tracks.isNotEmpty())
                }
                page(Page.Fixed.QUEUE, Glyph.QUEUE, Page.Fixed.QUEUE.label, queue.place)
                page(Page.Fixed.ADD)
                page(Page.Fixed.STATS)

                item(key = "playlists") {
                    MenuHeading("Playlists") {
                        // Their touch areas are higher than the row.
                        val low = Modifier.height(32.dp).wrapContentHeight(unbounded = true)
                        if (isMoving) {
                            TextAction("Done", onClick = { isMoving = false }, modifier = low)
                        } else {
                            if (saved.size > 1) IconAction(Glyph.SORT, "Reorder playlists", onClick = { isMoving = true }, modifier = low)
                            IconAction(Glyph.PLUS, "New playlist", onClick = { model.dialog = OpenDialog.NewPlaylist }, modifier = low)
                        }
                    }
                }
                page(Page.Fixed.ALL, songs?.size)
                page(Page.Fixed.FAVORITES, favorites?.size)
                itemsIndexed(playlists, key = { _, it -> "playlist:${it.id}" }) { at, playlist -> Playlist(playlist, at, Modifier.movable(reorder, at)) }
                page(Page.Fixed.RECENT)
                page(Page.Fixed.TOP)
                page(Page.Fixed.NEVER)
                page(Page.Fixed.PHONE)

                item(key = "browse") { MenuHeading("Browse") }
                page(Page.Fixed.ARTISTS)
                page(Page.Fixed.ALBUMS)
                page(Page.Fixed.FOLDERS)
            }
        }
        val settings = Page.Fixed.SETTINGS
        Box(Modifier.lineAbove(colors).padding(vertical = 6.dp)) {
            MenuRow(settings.icon, settings.label, onClick = { shell.open(settings) }, isOpen = open == settings.key)
        }
    }
}

@Composable
private fun MenuHeading(text: String, action: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 18.dp, top = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Line(text, Modifier.weight(1f).semantics { heading() }, size = 13.sp, color = colors.muted)
        action()
    }
}

@Composable
private fun MenuRow(
    glyph: Glyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    count: String = "",
    isOpen: Boolean = false,
    isPlaying: Boolean = false,
    enabled: Boolean = true,
    /** In place of the count, while playlists can be moved. Then a tap does nothing. */
    handle: @Composable (() -> Unit)? = null,
) {
    val wide = LocalWide.current
    val marked = isOpen || isPlaying
    Row(
        modifier
            .fillMaxWidth()
            .rowMark(colors, isOpen)
            .then(if (handle == null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .semantics { if (isOpen) selected = true }
            .heightIn(min = if (wide) 38.dp else 46.dp)
            .alpha(if (enabled) 1f else DISABLED)
            .padding(start = 18.dp, end = if (handle == null) 18.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        GlyphIcon(glyph, size = if (wide) 19.dp else 21.dp, tint = if (marked) colors.accent else colors.muted)
        Line(label, Modifier.weight(1f), color = if (marked) colors.accent else colors.text)
        if (handle != null) handle() else if (count.isNotEmpty()) Line(count, size = 13.sp, color = if (marked) colors.accent else colors.muted, digits = true)
    }
}
