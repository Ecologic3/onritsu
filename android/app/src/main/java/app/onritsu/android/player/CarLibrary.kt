package app.onritsu.android.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.annotation.DrawableRes
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import app.onritsu.android.R
import app.onritsu.android.data.AlbumGroup
import app.onritsu.android.data.Artists
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.TrackGrouping
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.ui.ArtistGroup
import app.onritsu.android.ui.Page
import app.onritsu.android.ui.SortOrder
import app.onritsu.android.ui.defaultSort
import app.onritsu.android.ui.filterAlbums
import app.onritsu.android.ui.filterArtists
import app.onritsu.android.ui.foldText
import app.onritsu.android.ui.groupArtists
import app.onritsu.android.ui.listFolder
import app.onritsu.android.ui.shownSongs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** The library as a car shows it: the lists of the menu, each with its songs. The ids are the keys of the pages. */
@OptIn(UnstableApi::class)
internal class CarLibrary(private val context: Context, private val repository: MusicRepository) {
    /** A list of songs to play and the one to start with. */
    data class Songs(
        val tracks: List<TrackEntity>,
        val source: PlaySource,
        val index: Int = 0,
        val isShuffled: Boolean = false,
    )

    val root: MediaItem = folder(ROOT, context.getString(R.string.app_name))

    /** Has a new value for every change of the library, and null when there is no such list. */
    fun children(id: String): Flow<List<MediaItem>?> = when (id) {
        ROOT -> flowOf(
            listOf(
                folder(PLAYLISTS, "Playlists", icon(R.drawable.ic_car_list)),
                page(Page.Fixed.ARTISTS, R.drawable.ic_car_artist),
                page(Page.Fixed.ALBUMS, R.drawable.ic_car_album),
                page(Page.Fixed.FOLDERS, R.drawable.ic_car_folder),
            ),
        )
        PLAYLISTS -> repository.playlists.map { own ->
            listOf(page(Page.Fixed.ALL, R.drawable.ic_car_all), page(Page.Fixed.FAVORITES, R.drawable.ic_car_heart)) +
                own.map { playlist(it) } +
                page(Page.Fixed.RECENT, R.drawable.ic_car_recent) +
                page(Page.Fixed.TOP, R.drawable.ic_car_top) +
                page(Page.Fixed.NEVER, R.drawable.ic_car_never) +
                page(Page.Fixed.PHONE, R.drawable.ic_car_phone)
        }
        Page.Fixed.ARTISTS.key, Page.Fixed.ALBUMS.key -> groups(id).map { groups ->
            if (groups.size <= MAX_ROWS) groups else groups.map { letterOf(it) }.distinct().sorted().map { folder("$LETTER$it$SEPARATOR$id", it) }
        }
        Page.Fixed.FOLDERS.key -> children(Page.Folder("").key)
        else -> if (id.startsWith(LETTER)) {
            val letter = id.removePrefix(LETTER).substringBefore(SEPARATOR)
            groups(id.substringAfterLast(SEPARATOR)).map { groups -> groups.filter { letterOf(it) == letter } }
        } else if (id.startsWith(FOLDER)) {
            val page = Page.Folder(id.removePrefix(FOLDER))
            combine(repository.allTracks, songs(id)) { all, songs ->
                val folders = listFolder(all, page.path).folders.map {
                    folder(page.child(it.name).key, it.name, icon(R.drawable.ic_car_folder))
                }
                folders + songItems(id, songs)
            }
        } else {
            songs(id).map { songs -> songs?.let { songItems(id, it) } }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun groups(key: String): Flow<List<MediaItem>> = repository.allTracks.map { all ->
        if (key == Page.Fixed.ARTISTS.key) groupArtists(all).map { artist(it) } else TrackGrouping.groupAlbums(all).map { album(it) }
    }

    private fun letterOf(item: MediaItem): String =
        foldText(item.mediaMetadata.title.toString()).trimStart().firstOrNull()?.takeIf { it.isLetter() }?.uppercase() ?: "#"

    suspend fun item(id: String): MediaItem? {
        val parents = when {
            id == ROOT -> return root
            id.startsWith(ARTIST) -> return groups(Page.Fixed.ARTISTS.key).first().firstOrNull { it.mediaId == id }
            id.startsWith(ALBUM) -> return groups(Page.Fixed.ALBUMS.key).first().firstOrNull { it.mediaId == id }
            id.startsWith(LETTER) -> listOf(id.substringAfterLast(SEPARATOR))
            id.startsWith(SONG) -> listOf(id.removePrefix(SONG).substringAfter(SEPARATOR))
            id.startsWith(SHUFFLE) -> listOf(id.removePrefix(SHUFFLE))
            id.startsWith(FOLDER) -> listOf(id.substringBeforeLast('/', FOLDER))
            else -> listOf(ROOT, PLAYLISTS)
        }
        return parents.firstNotNullOfOrNull { parent -> children(parent).first()?.firstOrNull { it.mediaId == id } }
    }

    suspend fun search(query: String): List<MediaItem> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val all = repository.allTracks.first()
        val key = SEARCH + query
        filterArtists(groupArtists(all), query).map { artist(it, group = Page.Fixed.ARTISTS.label) } +
            filterAlbums(TrackGrouping.groupAlbums(all), query).map { album(it, group = Page.Fixed.ALBUMS.label) } +
            songs(key).first()?.tracks.orEmpty().map { song(key, it, group = "Songs") }
    }

    /** What to play for an item of this library or for a spoken request, or null when there is nothing. */
    suspend fun songsFor(item: MediaItem): Songs? = withContext(Dispatchers.IO) {
        val request = item.requestMetadata
        val songs = request.searchQuery?.let { spoken(it, request.extras ?: Bundle.EMPTY) } ?: listed(item.mediaId)
        songs?.takeIf { it.tracks.isNotEmpty() }
    }

    private suspend fun listed(id: String): Songs? {
        if (id.startsWith(SHUFFLE)) return songs(id.removePrefix(SHUFFLE)).first()?.copy(isShuffled = true)
        if (!id.startsWith(SONG)) return songs(id).first()
        val (trackId, key) = id.removePrefix(SONG).split(SEPARATOR, limit = 2).takeIf { it.size == 2 } ?: return null
        val songs = songs(key).first() ?: return null
        return songs.copy(index = songs.tracks.indexOfFirst { it.id == trackId }.takeIf { it >= 0 } ?: return null)
    }

    /** The assistant fills in [extras] as far as it understood the request. */
    private suspend fun spoken(query: String, extras: Bundle): Songs? {
        val library = songs(Page.Fixed.ALL.key).first() ?: return null
        if (query.isBlank()) return library.copy(isShuffled = true)

        fun song(words: String, title: String): Songs? {
            val found = shownSongs(library.tracks, words, SortOrder.DEFAULT).tracks
            val track = found.firstOrNull { foldText(it.title) == foldText(title) } ?: found.singleOrNull()
            return track?.let { library.copy(index = library.tracks.indexOf(it)) }
        }

        fun extra(key: String): String? = extras.getString(key)?.takeIf { it.isNotBlank() }
        val title = extra(MediaStore.EXTRA_MEDIA_TITLE)
        if (title != null) song("$title ${extra(MediaStore.EXTRA_MEDIA_ARTIST).orEmpty()}", title)?.let { return it }

        val playlists = repository.playlists.first().map { it.name to Page.Playlist(it.id).key }
        val artists = groupArtists(library.tracks).map { it.name to Page.Artist(it.name).key }
        val albums = TrackGrouping.groupAlbums(library.tracks).map { it.key.name to Page.Album(it.key).key }
        suspend fun named(name: String?, lists: List<Pair<String, String>>): Songs? =
            name?.let { lists.firstOrNull { (other, _) -> foldText(other) == foldText(it) } }?.let { songs(it.second).first() }

        return named(extra(@Suppress("DEPRECATION") MediaStore.EXTRA_MEDIA_PLAYLIST), playlists)
            ?: named(extra(MediaStore.EXTRA_MEDIA_ALBUM), albums)
            ?: named(extra(MediaStore.EXTRA_MEDIA_ARTIST), artists)
            ?: named(query, playlists + artists + albums)
            ?: song(query, query)
            ?: songs(SEARCH + query).first()
    }

    private fun songs(key: String): Flow<Songs?> {
        fun stored(page: Page.Fixed, tracks: Flow<List<TrackEntity>>) = tracks.map {
            Songs(shownSongs(it, "", page.defaultSort).tracks, PlaySource(page.key, page.label))
        }

        fun picked(name: String, pick: (List<TrackEntity>) -> List<TrackEntity>) = repository.allTracks.map { all ->
            Songs(pick(all), PlaySource(key, name))
        }

        return when {
            key == Page.Fixed.ALL.key -> stored(Page.Fixed.ALL, repository.allTracks)
            key == Page.Fixed.FAVORITES.key -> stored(Page.Fixed.FAVORITES, repository.favoriteTracks)
            key == Page.Fixed.RECENT.key -> stored(Page.Fixed.RECENT, repository.recentlyAddedTracks)
            key == Page.Fixed.TOP.key -> stored(Page.Fixed.TOP, repository.mostPlayedTracks)
            key == Page.Fixed.NEVER.key -> stored(Page.Fixed.NEVER, repository.neverPlayedTracks)
            key == Page.Fixed.PHONE.key -> stored(Page.Fixed.PHONE, repository.offlineTracks)
            key.startsWith(PLAYLIST) -> {
                val id = key.removePrefix(PLAYLIST)
                combine(repository.playlists, repository.observePlaylistTracks(id)) { playlists, tracks ->
                    playlists.firstOrNull { it.id == id }?.let { Songs(tracks, PlaySource(key, it.name)) }
                }
            }
            key.startsWith(ARTIST) -> {
                val name = key.removePrefix(ARTIST)
                picked(name) { all -> Artists.of(all).let { artists -> all.filter { artists.isBy(it.artist, name) } } }
            }
            key.startsWith(ALBUM) -> repository.allTracks.map { all ->
                TrackGrouping.groupAlbums(all).firstOrNull { Page.Album(it.key).key == key }
                    ?.let { Songs(it.tracks, PlaySource(key, it.key.name)) }
            }
            key.startsWith(FOLDER) -> {
                val path = key.removePrefix(FOLDER)
                // The first folder has no page of its own.
                val source = if (path.isEmpty()) Page.Fixed.FOLDERS.key to Page.Fixed.FOLDERS.label else key to path.substringAfterLast('/')
                repository.allTracks.map { Songs(listFolder(it, path).tracks, PlaySource(source.first, source.second)) }
            }
            key.startsWith(SEARCH) -> repository.allTracks.map {
                val tracks = shownSongs(it, key.removePrefix(SEARCH), Page.Fixed.ALL.defaultSort).tracks
                Songs(tracks, PlaySource(Page.Fixed.ALL.key, Page.Fixed.ALL.label))
            }
            else -> flowOf(null)
        }
    }

    // Items

    private fun songItems(key: String, songs: Songs?): List<MediaItem> {
        val tracks = songs?.tracks.orEmpty()
        val items = tracks.map { song(key, it) }
        if (tracks.size < 2) return items
        return listOf(item(SHUFFLE + key, "Shuffle", icon(R.drawable.ic_car_shuffle), isPlayable = true)) + items
    }

    private fun song(key: String, track: TrackEntity, group: String? = null): MediaItem =
        item(SONG + track.id + SEPARATOR + key, track.title, coverOf(listOf(track)), track.artist, isPlayable = true, group)

    private fun page(page: Page.Fixed, @DrawableRes glyph: Int) = folder(page.key, page.label, icon(glyph))

    private fun playlist(playlist: PlaylistEntity) =
        folder(Page.Playlist(playlist.id).key, playlist.name, icon(R.drawable.ic_car_list))

    private fun artist(artist: ArtistGroup, group: String? = null) =
        folder(Page.Artist(artist.name).key, artist.name, coverOf(artist.tracks), group = group)

    private fun album(album: AlbumGroup, group: String? = null) =
        folder(Page.Album(album.key).key, album.key.name, coverOf(album.tracks), album.key.artist, group)

    private fun folder(id: String, name: String, artwork: Uri? = null, detail: String? = null, group: String? = null) =
        item(id, name, artwork, detail, isPlayable = false, group)

    private fun item(
        id: String,
        name: String,
        artwork: Uri?,
        detail: String? = null,
        isPlayable: Boolean,
        group: String? = null,
    ): MediaItem {
        val extras = Bundle()
        group?.let { extras.putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
        if (id == Page.Fixed.ALBUMS.key) {
            extras.putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            )
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(name)
            .setSubtitle(detail)
            .setArtworkUri(artwork)
            .setIsPlayable(isPlayable)
            .setIsBrowsable(!isPlayable)
            .setExtras(extras)
            .build()
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata).build()
    }

    private fun coverOf(tracks: List<TrackEntity>): Uri? =
        tracks.firstOrNull { repository.resolveCoverModel(it) != null }?.let { CoverProvider.uriOf(context, it) }

    private fun icon(@DrawableRes glyph: Int): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(context.packageName)
        .appendPath(context.resources.getResourceTypeName(glyph))
        .appendPath(context.resources.getResourceEntryName(glyph))
        .build()

    companion object {
        const val ROOT = "root"
        private const val PLAYLISTS = "playlists"

        /** Longer lists of artists and albums start with a list of letters. Android cuts a list off at 256 KB. */
        private const val MAX_ROWS = 300

        /** Never part of a song's id. */
        private const val SEPARATOR = "\n"
        private const val SONG = "song$SEPARATOR"
        private const val SHUFFLE = "shuffle$SEPARATOR"
        private const val LETTER = "letter$SEPARATOR"
        private const val SEARCH = "search:"
        private const val PLAYLIST = "playlist:"
        private const val ARTIST = "artist:"
        private const val ALBUM = "album:"
        private const val FOLDER = "folder:"
    }
}
