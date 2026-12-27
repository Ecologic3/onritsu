package app.onritsu.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.WantedSong
import app.onritsu.android.data.db.PlaylistEntity

/** The songs of an import that are not in the library yet. */
@Composable
internal fun MissingPage(shell: Shell, entry: NavEntry) {
    val songs by shell.model.missing.collectAsStateWithLifecycle()
    val shown = songs?.let { rememberComputed(it, entry.filter) { filterMissing(it, entry.filter) } }
    Column(Modifier.fillMaxSize()) {
        PageHeader(shell, entry, Page.Fixed.MISSING.label, summary = shown?.let { countOf(it.size, "song") }.orEmpty(), canFilter = true)
        when {
            shown == null -> Unit
            shown.isEmpty() -> EmptyText(if (entry.filter.isBlank()) "No songs" else "No matches")
            else -> {
                LoadFinder(shell)
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) { missingSongs(shell, shown) }
            }
        }
    }
}

/** A tap looks for the song only once it is known where. */
@Composable
internal fun LoadFinder(shell: Shell) {
    val finder = shell.model.finder
    LaunchedEffect(shell.model.serverConnected) {
        if (shell.model.serverConnected && (finder.libraries == null || !finder.isReady)) finder.load(quiet = true)
    }
}

internal fun LazyListScope.missingSongs(shell: Shell, songs: List<WantedSong>, playlist: PlaylistEntity? = null) {
    items(songs, key = { "missing:${it.id}" }, contentType = { "missing" }) { song ->
        val finder = shell.model.finder
        fun find() {
            shell.open(Page.Fixed.ADD)
            finder.searchFor(song)
        }
        val menu = {
            ActionMenu(
                "${song.artist} - ${song.title}",
                listOfNotNull(
                    MenuEntry(Glyph.FIND, "Search") { find() }.takeIf { finder.isReady },
                    MenuEntry(Glyph.REMOVE, if (playlist == null) "Remove" else "Remove from \"${playlist.name}\"") {
                        shell.model.removeMissing(song, playlist)
                    },
                ),
            )
        }
        val anchor = remember { MenuAnchor() }
        MissingSongRow(
            song,
            anchor,
            onClick = { if (finder.isReady) find() else shell.menus.show(anchor, menu) },
            onMenu = { shell.menus.show(anchor, menu) },
        )
    }
}
