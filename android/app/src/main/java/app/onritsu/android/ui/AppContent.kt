package app.onritsu.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.PlaybackPosition
import coil.Coil
import coil.compose.AsyncImage
import kotlinx.coroutines.flow.StateFlow

/** Lists and forms stay readable on tablets and in landscape. */
internal val MAX_CONTENT_WIDTH = 840.dp

/** From this width on the tabs move to the side, so a phone in landscape keeps its height for content. */
private val RAIL_MIN_WIDTH = 600.dp

private val MainTab.icon: ImageVector
    get() = when (this) {
        MainTab.HOME -> Icons.Default.Home
        MainTab.LIBRARY -> Icons.Default.LibraryMusic
        MainTab.PLAYLISTS -> Icons.AutoMirrored.Filled.QueueMusic
        MainTab.STATS -> Icons.Default.BarChart
        MainTab.SETTINGS -> Icons.Default.Settings
    }

@Composable
fun AppContent(model: MainViewModel) {
    val context = LocalContext.current
    val currentTrack by model.currentTrack.collectAsStateWithLifecycle()
    var nav by rememberSaveable(stateSaver = NavStateSaver) { mutableStateOf(NavState()) }
    var accentColor by remember { mutableStateOf(OnritsuDefaultAccent) }
    var darkTheme by remember(model.importedSettings) { mutableStateOf(model.repository.prefs.themeMode != "light") }
    val snackbar = remember { SnackbarHostState() }
    val surfaces = rememberSaveableStateHolder()

    // The only collector of messages. Each surface below places the same host, so they show on all of them.
    LaunchedEffect(model) {
        model.messages.collect { message ->
            snackbar.showSnackbar(message, duration = snackbarDuration(message))
        }
    }

    // Disabled where Back leaves the app, which lets the system play its own predictive animation.
    val previous = nav.back()
    BackHandler(enabled = previous != null) {
        if (previous != null) nav = previous
    }

    // A restored process has no queue yet, so there is no player to return to.
    LaunchedEffect(Unit) {
        if (model.playback.state.value.queue.isEmpty()) nav = nav.copy(showNowPlaying = false)
    }

    LaunchedEffect(currentTrack?.id) {
        val track = currentTrack
        accentColor = if (track != null) {
            AccentExtractor.extractFromCover(
                context = context,
                imageLoader = Coil.imageLoader(context),
                coverModel = model.repository.resolveCoverModel(track),
            )
        } else {
            OnritsuDefaultAccent
        }
    }

    OnritsuTheme(accentColor = accentColor, darkTheme = darkTheme) {
        when {
            nav.showNowPlaying -> surfaces.SaveableStateProvider("player") {
                Box(Modifier.fillMaxSize()) {
                    NowPlayingSheet(model, onClose = { nav = nav.copy(showNowPlaying = false) })
                    // Below the player tabs, because the bottom of the player holds its controls.
                    SnackbarHost(snackbar, Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 64.dp))
                }
            }
            nav.showImport -> surfaces.SaveableStateProvider("import") {
                Box(Modifier.fillMaxSize()) {
                    ImportScreen(model, onClose = { nav = nav.copy(showImport = false) })
                    SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).safeDrawingPadding())
                }
            }
            else -> surfaces.SaveableStateProvider("main") {
                MainSurface(
                    model = model,
                    nav = nav,
                    onNavigate = { nav = it },
                    currentTrack = currentTrack,
                    snackbar = snackbar,
                    darkTheme = darkTheme,
                    onThemeChange = { isDark ->
                        darkTheme = isDark
                        model.repository.prefs.themeMode = if (isDark) "dark" else "light"
                    },
                )
            }
        }

        model.playlistPickerTrack?.let { track ->
            PlaylistPickerDialog(model, track, onDismiss = { model.playlistPickerTrack = null })
        }
        model.tagEditor?.let { TagEditorDialog(model, it) }
        if (model.showReconnect) ReconnectDialog(model)
    }
}

private fun snackbarDuration(message: String): SnackbarDuration =
    if (message.length > 60) SnackbarDuration.Long else SnackbarDuration.Short

@Composable
private fun MainSurface(
    model: MainViewModel,
    nav: NavState,
    onNavigate: (NavState) -> Unit,
    currentTrack: TrackEntity?,
    snackbar: SnackbarHostState,
    darkTheme: Boolean,
    onThemeChange: (Boolean) -> Unit,
) {
    val tabs = rememberSaveableStateHolder()
    val openImport = { onNavigate(nav.copy(showImport = true)) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val useRail = maxWidth >= RAIL_MIN_WIDTH
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
            bottomBar = {
                Column(
                    if (useRail) {
                        Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                    } else {
                        Modifier
                    },
                ) {
                    TransferBar(model)
                    if (currentTrack != null) {
                        MiniPlayer(model, currentTrack, onOpen = { onNavigate(nav.copy(showNowPlaying = true)) })
                    }
                    if (!useRail) TabBar(nav.tab, onSelect = { onNavigate(nav.selectTab(it)) })
                }
            },
        ) { innerPadding ->
            Row(Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)) {
                if (useRail) TabRail(nav.tab, onSelect = { onNavigate(nav.selectTab(it)) })
                Box(
                    Modifier.weight(1f).fillMaxHeight().imePadding(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(Modifier.widthIn(max = MAX_CONTENT_WIDTH).fillMaxSize()) {
                        SessionBanner(model)
                        tabs.SaveableStateProvider(nav.tab.name) {
                            when (nav.tab) {
                                MainTab.HOME -> HomeScreen(model, onOpenImport = openImport)
                                MainTab.LIBRARY -> LibraryBrowseScreen(model, nav, onNavigate)
                                MainTab.PLAYLISTS -> PlaylistsScreen(model, nav, onNavigate)
                                MainTab.STATS -> StatsScreen(model)
                                MainTab.SETTINGS -> SettingsScreen(model, darkTheme, onThemeChange, openImport)
                            }
                        }
                    }
                    SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }
}

@Composable
private fun TabBar(selected: MainTab, onSelect: (MainTab) -> Unit) {
    NavigationBar {
        MainTab.entries.forEach { tab ->
            NavigationBarItem(
                selected = selected == tab,
                onClick = { onSelect(tab) },
                icon = { Icon(tab.icon, contentDescription = null) },
                label = { TabLabel(tab) },
            )
        }
    }
}

@Composable
private fun TabRail(selected: MainTab, onSelect: (MainTab) -> Unit) {
    Box(
        Modifier
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState()),
    ) {
        NavigationRail {
            MainTab.entries.forEach { tab ->
                NavigationRailItem(
                    selected = selected == tab,
                    onClick = { onSelect(tab) },
                    icon = { Icon(tab.icon, contentDescription = null) },
                    label = { TabLabel(tab) },
                )
            }
        }
    }
}

@Composable
private fun TabLabel(tab: MainTab) {
    Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** Stays until the session works again. */
@Composable
private fun SessionBanner(model: MainViewModel) {
    val expired by model.repository.sessionExpired.collectAsStateWithLifecycle()
    if (!expired || !model.serverConnected) return
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.14f))
            .padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Session expired", modifier = Modifier.weight(1f))
        TextButton(onClick = { model.openReconnect() }) { Text("Reconnect") }
    }
}

@Composable
private fun TransferBar(model: MainViewModel) {
    val downloads by model.repository.downloads.collectAsStateWithLifecycle()
    val uploads by model.repository.uploads.collectAsStateWithLifecycle()
    if (!downloads.isActive && !uploads.isActive) return
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(start = 12.dp, end = 4.dp),
    ) {
        TransferRow("Downloading", downloads, onCancel = { model.repository.cancelDownloads() })
        TransferRow("Uploading", uploads, onCancel = { model.repository.cancelUploads() })
    }
}

@Composable
private fun MiniPlayer(model: MainViewModel, track: TrackEntity, onOpen: () -> Unit) {
    val isPlaying by model.isPlaying.collectAsStateWithLifecycle()
    val cover = remember(track) { model.repository.resolveCoverModel(track) }
    MiniProgress(model.playback.position)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClickLabel = "Open player", onClick = onOpen)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (cover != null) {
                AsyncImage(
                    model = cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(42.dp),
                )
            } else {
                Icon(Icons.Default.MusicNote, contentDescription = null)
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
            Text(
                track.artist,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = { model.playback.togglePlayPause() }, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = if (isPlaying) "Pause" else "Play",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        IconButton(onClick = { model.playback.next() }, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.SkipNext, contentDescription = "Next")
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

/** Reads the position while drawing, so a tick redraws two rectangles and recomposes nothing. */
@Composable
private fun MiniProgress(position: StateFlow<PlaybackPosition>) {
    val current = position.collectAsStateWithLifecycle()
    val track = MaterialTheme.colorScheme.outlineVariant
    val played = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(2.dp)) {
        drawRect(track)
        drawRect(played, size = Size(size.width * playedFraction(current.value.positionMs, current.value.durationMs), size.height))
    }
}

@Composable
private fun PlaylistPickerDialog(model: MainViewModel, track: TrackEntity, onDismiss: () -> Unit) {
    val playlists by model.playlists.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to Playlist") },
        text = {
            val list = playlists.orEmpty()
            if (list.isEmpty()) {
                Text("No playlists yet")
            } else {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    items(list, key = { it.id }) { pl ->
                        TextButton(
                            onClick = {
                                onDismiss()
                                model.addToPlaylist(pl, track)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(pl.name) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
