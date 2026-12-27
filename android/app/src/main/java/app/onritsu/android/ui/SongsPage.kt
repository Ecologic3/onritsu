package app.onritsu.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.onritsu.android.data.WantedSong
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.PlaySource

/** A list of songs. [tracks] is null until it was read. [folders] are listed in front of the songs, [missing] ones behind them. */
@Composable
internal fun SongsPage(
    shell: Shell,
    entry: NavEntry,
    title: String,
    tracks: List<TrackEntity>?,
    playlist: PlaylistEntity? = null,
    folders: List<FolderEntry> = emptyList(),
    missing: List<WantedSong> = emptyList(),
) {
    val model = shell.model
    val page = entry.page
    val isQueue = page == Page.Fixed.QUEUE
    val queue = shell.queue
    val sort = model.sortOrder(page)
    val shown = if (tracks == null) null else rememberComputed(tracks, entry.filter, sort) { shownSongs(tracks, entry.filter, sort) }
    val shownFolders = remember(folders, entry.filter) { filterFolders(folders, entry.filter) }
    val shownMissing = remember(missing, entry.filter) { filterMissing(missing, entry.filter) }
    val selection = model.selection
    val chosen = remember(shown, selection) {
        shown?.items.orEmpty().filter { selection != null && it.key in selection }.map { it.track }
    }
    val canMove = sort == SortOrder.DEFAULT && entry.filter.isBlank()
    val latest by rememberUpdatedState(tracks)
    // A folder may hold only other folders.
    val hasSongs = folders.isEmpty() || !tracks.isNullOrEmpty()

    val canReorder = (isQueue || playlist != null) && (tracks?.size ?: 0) > 1
    val isReordering = model.reordering && canReorder && canMove

    BackHandler(enabled = (selection != null || isReordering) && !shell.isDrawerOpen()) { model.endModes() }

    Column(Modifier.fillMaxSize()) {
        PageHeader(
            shell = shell,
            entry = entry,
            title = title,
            summary = when {
                shown == null -> ""
                shownFolders.isNotEmpty() || !hasSongs -> countOf(shownFolders.size, "folder")
                else -> shown.summary
            },
            canFilter = true,
        ) {
            val listed = shown?.tracks.orEmpty()
            if (hasSongs) {
                IconAction(
                    Glyph.SELECT,
                    "Select",
                    onClick = {
                        model.reordering = false
                        model.selection = if (selection == null) emptySet() else null
                    },
                    active = selection != null,
                )
            }
            if (hasSongs && !isQueue) {
                MenuButton(Glyph.SORT, "Sort", active = sort != page.defaultSort) {
                    ActionMenu(
                        "Sort by",
                        SortOrder.entries.filter { it != SortOrder.DEFAULT || it == page.defaultSort }.map { order ->
                            MenuEntry(null, order.label, order == sort) { model.setSortOrder(page, order) }
                        },
                        if (canReorder) listOf(MenuEntry(null, "Reorder") { shell.reorder() }) else emptyList(),
                    )
                }
            }
            val hasMenu = listed.isNotEmpty() || playlist != null
            if (hasMenu || entry.filter.isNotBlank()) {
                MenuButton(Glyph.MORE, "More", enabled = hasMenu) {
                    if (isQueue) shell.queueMenu() else shell.listMenu(title, page, listed, playlist)
                }
            }
        }

        if (selection != null && shown != null) SelectionStrip(shell, shown, chosen)
        if (isReordering) ReorderStrip(onDone = { model.reordering = false })

        if (shown == null) return@Column
        if (shownMissing.isNotEmpty()) LoadFinder(shell)
        if (shown.items.isEmpty() && shownFolders.isEmpty() && shownMissing.isEmpty()) {
            EmptyText(if (entry.filter.isBlank()) "No songs" else "No matches")
            if (page == Page.Fixed.ALL) AddMusic(shell, entry.filter)
            return@Column
        }

        // A song that stays in view when its page goes back to the order it has of its own.
        var stayAt by remember { mutableStateOf<String?>(null) }

        // Read while the menu is open, since the queue can change meanwhile.
        fun ownEntries(item: SongItem): List<MenuEntry> {
            val reorder = MenuEntry(Glyph.DRAG, "Reorder") {
                stayAt = item.key.takeIf { !canMove }
                shell.reorder()
            }.takeIf { canReorder }
            return when {
                isQueue -> {
                    val index = occurrenceKeys(latest.orEmpty().map { it.id }).indexOf(item.key)
                    val remove = MenuEntry(Glyph.REMOVE, "Remove from queue") {
                        if (model.isQueued(item.track, index)) model.playback.removeFromQueue(index)
                    }
                    listOfNotNull(reorder, remove)
                }
                playlist != null ->
                    listOfNotNull(reorder, MenuEntry(Glyph.REMOVE, "Remove from \"${playlist.name}\"") { model.removeFromPlaylist(playlist, item.track) })
                else -> emptyList()
            }
        }

        val currentId = queue.tracks.getOrNull(queue.index)?.id
        val window = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
        // The queue opens with the current song in the middle.
        val listState = rememberLazyListState(
            initialFirstVisibleItemIndex = if (isQueue && canMove) (queue.index - (window * 0.5f - 90.dp).div(58.dp).toInt()).coerceAtLeast(0) else 0,
        )
        val reorder = rememberReorder<SongItem>(listState, keyOf = { it.key }, idOf = { it.track.id })
        val rows = reorder.rows(shown.items) { rows, from, to ->
            val song = rows[from].track
            when {
                playlist != null -> model.reorderPlaylist(playlist, rows.map { it.track }.withMoved(from, to), onFailed = reorder::restore)
                model.isQueued(song, from) -> model.playback.moveQueueItem(from, to)
                else -> reorder.restore()
            }
        }
        // Another filter or order starts at the top. Coming back to the page does not.
        val order = "$sort ${entry.filter}"
        var shownOrder by rememberSaveable { mutableStateOf(order) }
        LaunchedEffect(shown) {
            reorder.saved(shown.items)
            if (shownOrder != order) {
                shownOrder = order
                val stay = shown.items.indexOfFirst { it.key == stayAt }
                stayAt = null
                val row = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: 0
                listState.scrollToItem(stay.coerceAtLeast(0), if (stay > 0) (row - listState.layoutInfo.viewportSize.height) / 2 else 0)
            }
        }

        @Composable
        fun Song(item: SongItem, position: Int, modifier: Modifier = Modifier) {
            // A song that was just moved still has its old index.
            val index = if (canMove) position else item.index
            SongRow(
                track = item.track,
                cover = remember(item.track) { model.repository.resolveCoverModel(item.track) },
                isCurrent = if (isQueue) index == queue.index else item.track.id == currentId,
                markKept = model.serverConnected || item.track.source == "remote",
                isSelected = selection?.contains(item.key),
                onClick = {
                    when {
                        selection != null ->
                            model.selection = if (item.key in selection) selection - item.key else selection + item.key
                        isQueue -> if (model.isQueued(item.track, index)) model.playback.jumpToQueueIndex(index)
                        else -> model.playback.playList(rows.map { it.track }, position, PlaySource(page.key, title))
                    }
                },
                onMenu = { anchor -> shell.menus.show(anchor) { shell.songMenu(item.track, ownEntries(item)) } },
                modifier = modifier,
                handle = if (isReordering) ({ Handle(reorder, position, rows.size, item.track.title, Modifier.padding(end = 4.dp)) }) else null,
            )
        }
        MovableRows(
            reorder,
            enabled = isReordering && shownOrder == order,
            Modifier.weight(1f).fillMaxWidth(),
            lifted = { at -> rows.getOrNull(at)?.let { Song(it, at) } },
        ) {
            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                items(shownFolders, key = { "folder:${it.name}" }, contentType = { "folder" }) { folder ->
                    FolderRow(shell, folder, page as? Page.Folder)
                }
                itemsIndexed(rows, key = { _, item -> item.key }, contentType = { _, _ -> "song" }) { position, item ->
                    Song(item, position, Modifier.movable(reorder, position))
                }
                if (shownMissing.isNotEmpty() && !isReordering) {
                    item(key = "missing", contentType = "heading") { SectionHeading(Page.Fixed.MISSING.label) }
                    missingSongs(shell, shownMissing, playlist)
                }
            }
        }
    }
}

/** [parent] is null at the top. */
@Composable
internal fun FolderRow(shell: Shell, folder: FolderEntry, parent: Page.Folder?) {
    GroupRow(
        name = folder.name,
        detail = null,
        count = folder.trackCount,
        cover = null,
        glyph = Glyph.FOLDER,
        onClick = { shell.open((parent ?: Page.Folder("")).child(folder.name)) },
    )
}

@Composable
internal fun EmptyText(text: String) {
    Line(text, Modifier.padding(horizontal = inset, vertical = 40.dp), color = colors.muted)
}

@Composable
private fun Strip(content: @Composable RowScope.() -> Unit) {
    val colors = colors
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind { drawRect(colors.soft) }
            .heightIn(min = 44.dp)
            .padding(start = inset, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun ReorderStrip(onDone: () -> Unit) = Strip {
    Line("Reorder", Modifier.weight(1f))
    TextAction("Done", onClick = onDone)
}

@Composable
private fun SelectionStrip(shell: Shell, shown: ShownSongs, chosen: List<TrackEntity>) {
    val model = shell.model
    val any = chosen.isNotEmpty()

    /** An action ends the selection. */
    fun act(action: (List<TrackEntity>) -> Unit): () -> Unit = {
        action(chosen)
        model.selection = null
    }
    Strip {
        Line("${chosen.size} selected", Modifier.weight(1f), digits = true, maxLines = 2)
        IconAction(
            Glyph.CHECK,
            "All",
            onClick = { model.selection = shown.items.mapTo(HashSet()) { it.key } },
        )
        IconAction(Glyph.NEXT1, "Play next", act { model.playNext(it) }, enabled = any)
        IconAction(Glyph.QUEUE, "Add to queue", act { model.addToQueue(it) }, enabled = any)
        IconAction(Glyph.PLUS, "Add to playlist", onClick = { model.dialog = OpenDialog.PickPlaylist(chosen, model.selection) }, enabled = any)
        if (model.serverConnected) {
            IconAction(
                Glyph.PHONE,
                "Keep on phone",
                act { model.repository.enqueueDownloads(it) },
                enabled = countDownloadable(chosen) > 0,
            )
        }
        IconAction(Glyph.CLOSE, "Close", onClick = { model.selection = null })
    }
}

/** Title and summary of a page with its buttons. Filtering is a field on wide screens and opens below on narrow ones. */
/** Leads to the page for new songs. After a filter without a match it searches there with the same words. */
@Composable
private fun AddMusic(shell: Shell, filter: String) {
    val finder = shell.model.finder
    LaunchedEffect(filter.isNotBlank()) {
        if (filter.isNotBlank() && shell.model.serverConnected && (finder.libraries == null || !finder.isReady)) finder.load(quiet = true)
    }
    if (filter.isNotBlank() && !finder.isReady) return
    TextAction(
        Page.Fixed.ADD.label,
        onClick = {
            shell.open(Page.Fixed.ADD)
            if (filter.isNotBlank()) {
                finder.clear()
                finder.query = filter
                finder.search()
            }
        },
        Modifier.padding(start = inset - TEXT_ACTION_SIDES),
    )
}

@Composable
internal fun PageHeader(
    shell: Shell,
    entry: NavEntry,
    title: String,
    /** Empty while the page loads, null for pages that never have one. */
    summary: String? = null,
    canFilter: Boolean = false,
    actions: @Composable (RowScope.() -> Unit)? = null,
) {
    val wide = LocalWide.current
    val isFiltering = entry.filterOpen || entry.filter.isNotEmpty()
    val hasFieldBelow = canFilter && !wide && isFiltering
    Row(
        Modifier
            .fillMaxWidth()
            .padding(
                start = if (!wide) 4.dp else if (entry.page.isDetail) 6.dp else 20.dp,
                top = if (wide) 12.dp else 6.dp,
                end = 4.dp,
                bottom = if (wide) 10.dp else if (hasFieldBelow) 0.dp else 6.dp,
            )
            .heightIn(min = if (wide || hasFieldBelow) 44.dp else 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (entry.page.isDetail) {
            IconAction(Glyph.BACK, "Back", onClick = shell::back)
        } else if (!wide) {
            IconAction(Glyph.MENU, "Menu", onClick = shell.openDrawer)
        }
        Column(Modifier.weight(1f).padding(start = if (wide) 0.dp else 4.dp)) {
            Line(title, Modifier.semantics { heading() }, size = if (wide) 20.sp else 19.sp, weight = FontWeight.Bold, lineHeight = 1.25.em)
            if (summary != null) Line(summary, size = 13.sp, color = colors.muted, digits = true)
        }
        if (canFilter) {
            if (wide) {
                FilterField(entry.filter, { shell.navigate(shell.nav.filter(it)) }, Modifier.padding(end = if (actions == null) 16.dp else 8.dp).width(230.dp))
            } else {
                IconAction(
                    Glyph.FIND,
                    "Filter",
                    onClick = { shell.navigate(shell.nav.filter("", open = !isFiltering)) },
                    active = isFiltering,
                )
            }
        }
        actions?.invoke(this)
    }
    if (hasFieldBelow) {
        FilterField(
            entry.filter,
            { shell.navigate(shell.nav.filter(it)) },
            Modifier.padding(start = 14.dp, top = 4.dp, end = 14.dp, bottom = 12.dp),
            takeFocus = entry.filter.isEmpty(),
        )
    }
}

@Composable
private fun FilterField(value: String, onValueChange: (String) -> Unit, modifier: Modifier, takeFocus: Boolean = false) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focusFirst = remember { takeFocus }
    val focus = remember { FocusRequester() }
    val wide = LocalWide.current
    val height = if (wide) 36.dp else 42.dp
    BareField(
        value = value,
        onValueChange = onValueChange,
        label = "Filter",
        modifier = (if (focusFirst) modifier.focusAtStart() else modifier).focusRequester(focus),
        placeholder = "Filter",
        minHeight = height,
        sides = 4.dp,
        options = KeyboardOptions(imeAction = ImeAction.Search),
        onAction = { keyboard?.hide() },
        trailing = {
            if (value.isNotEmpty()) {
                IconAction(
                    Glyph.CLOSE,
                    "Clear",
                    onClick = {
                        onValueChange("")
                        focus.requestFocus()
                    },
                    modifier = Modifier.size(if (wide) 32.dp else 44.dp, height),
                    size = 18.dp,
                )
            }
        },
    )
}
