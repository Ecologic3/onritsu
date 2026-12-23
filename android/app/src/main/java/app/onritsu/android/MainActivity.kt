package app.onritsu.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.ui.AccentExtractor
import app.onritsu.android.ui.HomeScreen
import app.onritsu.android.ui.ImportScreen
import app.onritsu.android.ui.LibraryBrowseScreen
import app.onritsu.android.ui.NowPlayingSheet
import app.onritsu.android.ui.OnritsuDefaultAccent
import app.onritsu.android.ui.OnritsuTheme
import app.onritsu.android.ui.PlaylistsScreen
import app.onritsu.android.ui.SettingsScreen
import app.onritsu.android.ui.StatsScreen
import app.onritsu.android.ui.TagEditorDialog
import coil.Coil
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

private enum class MainTab { HOME, LIBRARY, PLAYLISTS, STATS, SETTINGS }

class MainActivity : ComponentActivity() {
    private val app get() = application as OnritsuApp
    private var pendingScanStatus: ((String) -> Unit)? = null

    private val audioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val notify = pendingScanStatus
            pendingScanStatus = null
            lifecycleScope.launch {
                val n = app.repository.scanLocalLibrary()
                if (granted) {
                    notify?.invoke("Scanned $n local tracks")
                } else {
                    notify?.invoke("Audio permission denied (scanned $n app/folder tracks)")
                }
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                app.repository.prefs.localFolderUris = app.repository.prefs.localFolderUris + uri.toString()
                lifecycleScope.launch { app.repository.scanLocalLibrary() }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handleShareIntent(intent)

        lifecycleScope.launch {
            app.repository.scanLocalLibrary()
            if (app.repository.isServerConnected()) {
                app.repository.syncFromServer()
            }
        }

        setContent {
            val playbackState by app.playbackManager.state.collectAsState()
            val playbackPosition by app.playbackManager.position.collectAsState()
            val sessionExpired by app.repository.sessionExpired.collectAsState()
            val allTracks by app.repository.allTracks.collectAsState(initial = emptyList())
            val offlineTracks by app.repository.offlineTracks.collectAsState(initial = emptyList())
            val favorites by app.repository.favoriteTracks.collectAsState(initial = emptyList())
            val mostPlayed by app.repository.mostPlayedTracks.collectAsState(initial = emptyList())
            val recentlyAdded by app.repository.recentlyAddedTracks.collectAsState(initial = emptyList())
            val neverPlayed by app.repository.neverPlayedTracks.collectAsState(initial = emptyList())
            val playlists by app.repository.playlists.collectAsState(initial = emptyList())

            var accentColor by remember { mutableStateOf(OnritsuDefaultAccent) }
            var darkTheme by remember { mutableStateOf(app.repository.prefs.themeMode != "light") }
            var currentTab by rememberSaveable { mutableStateOf(MainTab.HOME) }
            var showNowPlaying by rememberSaveable { mutableStateOf(false) }
            var showImportScreen by rememberSaveable { mutableStateOf(false) }
            var playlistPickerTrack by remember { mutableStateOf<TrackEntity?>(null) }
            var editingTrack by remember { mutableStateOf<TrackEntity?>(null) }

            val snackbar = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()

            LaunchedEffect(sessionExpired) {
                if (sessionExpired) {
                    app.repository.clearSessionExpiredFlag()
                    snackbar.showSnackbar("Server session expired. Reconnect in Settings.")
                }
            }

            BackHandler(enabled = showNowPlaying || showImportScreen) {
                if (showNowPlaying) showNowPlaying = false
                else if (showImportScreen) showImportScreen = false
            }

            LaunchedEffect(playbackState.currentTrack?.id) {
                val track = playbackState.currentTrack
                accentColor = if (track != null) {
                    AccentExtractor.extractFromCover(
                        context = this@MainActivity,
                        imageLoader = Coil.imageLoader(this@MainActivity),
                        coverModel = app.repository.resolveCoverModel(track),
                    )
                } else {
                    OnritsuDefaultAccent
                }
            }

            OnritsuTheme(accentColor = accentColor, darkTheme = darkTheme) {
                if (showNowPlaying && playbackState.currentTrack != null) {
                    NowPlayingSheet(
                        state = playbackState,
                        repository = app.repository,
                        playback = app.playbackManager,
                        onClose = { showNowPlaying = false },
                        onStatus = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                    )
                } else if (showImportScreen) {
                    ImportScreen(
                        repository = app.repository,
                        onClose = { showImportScreen = false },
                        onStatus = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                    )
                } else {
                    Scaffold(
                        snackbarHost = { SnackbarHost(snackbar) },
                        bottomBar = {
                            Column {
                                playbackState.currentTrack?.let { cur ->
                                    val progress = if (playbackPosition.durationMs > 0L) {
                                        (playbackPosition.positionMs.toFloat() / playbackPosition.durationMs.toFloat()).coerceIn(0f, 1f)
                                    } else 0f
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(2.dp)
                                            .background(MaterialTheme.colorScheme.outlineVariant),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(progress)
                                                .height(2.dp)
                                                .background(MaterialTheme.colorScheme.primary),
                                        )
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(MaterialTheme.colorScheme.surface)
                                            .clickable { showNowPlaying = true }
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
                                            val cover = app.repository.resolveCoverModel(cur)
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
                                            Text(cur.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                cur.artist,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        IconButton(onClick = { app.playbackManager.togglePlayPause() }) {
                                            Icon(
                                                imageVector = if (playbackState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                                contentDescription = "Play or pause",
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                        IconButton(onClick = { app.playbackManager.next() }) {
                                            Icon(Icons.Default.SkipNext, contentDescription = "Next")
                                        }
                                    }
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                }

                                NavigationBar {
                                    NavigationBarItem(
                                        selected = currentTab == MainTab.HOME,
                                        onClick = { currentTab = MainTab.HOME },
                                        icon = { Icon(Icons.Default.Home, contentDescription = "Home") },
                                        label = { Text("Home") },
                                    )
                                    NavigationBarItem(
                                        selected = currentTab == MainTab.LIBRARY,
                                        onClick = { currentTab = MainTab.LIBRARY },
                                        icon = { Icon(Icons.Default.LibraryMusic, contentDescription = "Library") },
                                        label = { Text("Library") },
                                    )
                                    NavigationBarItem(
                                        selected = currentTab == MainTab.PLAYLISTS,
                                        onClick = { currentTab = MainTab.PLAYLISTS },
                                        icon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = "Playlists") },
                                        label = { Text("Playlists") },
                                    )
                                    NavigationBarItem(
                                        selected = currentTab == MainTab.STATS,
                                        onClick = { currentTab = MainTab.STATS },
                                        icon = { Icon(Icons.Default.BarChart, contentDescription = "Stats") },
                                        label = { Text("Stats") },
                                    )
                                    NavigationBarItem(
                                        selected = currentTab == MainTab.SETTINGS,
                                        onClick = { currentTab = MainTab.SETTINGS },
                                        icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                                        label = { Text("Settings") },
                                    )
                                }
                            }
                        },
                    ) { innerPadding ->
                        Box(Modifier.fillMaxSize().padding(innerPadding)) {
                            val showMsg: (String) -> Unit = { msg ->
                                scope.launch { snackbar.showSnackbar(msg) }
                            }
                            when (currentTab) {
                                MainTab.HOME -> HomeScreen(
                                    allTracks = allTracks,
                                    offlineTracks = offlineTracks,
                                    playlists = playlists,
                                    currentTrackId = playbackState.currentTrack?.id,
                                    repository = app.repository,
                                    playback = app.playbackManager,
                                    onSelectPlaylistPicker = { playlistPickerTrack = it },
                                    onEditTags = { editingTrack = it },
                                    onOpenImport = { showImportScreen = true },
                                    onStatus = showMsg,
                                )
                                MainTab.LIBRARY -> LibraryBrowseScreen(
                                    allTracks = allTracks,
                                    offlineTracks = offlineTracks,
                                    currentTrackId = playbackState.currentTrack?.id,
                                    repository = app.repository,
                                    playback = app.playbackManager,
                                    onSelectPlaylistPicker = { playlistPickerTrack = it },
                                    onEditTags = { editingTrack = it },
                                    onStatus = showMsg,
                                )
                                MainTab.PLAYLISTS -> PlaylistsScreen(
                                    playlists = playlists,
                                    favorites = favorites,
                                    mostPlayed = mostPlayed,
                                    recentlyAdded = recentlyAdded,
                                    neverPlayed = neverPlayed,
                                    currentTrackId = playbackState.currentTrack?.id,
                                    repository = app.repository,
                                    playback = app.playbackManager,
                                    onSelectPlaylistPicker = { playlistPickerTrack = it },
                                    onEditTags = { editingTrack = it },
                                    onStatus = showMsg,
                                )
                                MainTab.STATS -> StatsScreen(
                                    repository = app.repository,
                                    playback = app.playbackManager,
                                    onStatus = showMsg,
                                )
                                MainTab.SETTINGS -> SettingsScreen(
                                    repository = app.repository,
                                    playback = app.playbackManager,
                                    darkTheme = darkTheme,
                                    onThemeChange = { isDark ->
                                        darkTheme = isDark
                                        app.repository.prefs.themeMode = if (isDark) "dark" else "light"
                                    },
                                    onRequestAudioPermissionAndScan = { requestAudioPermissionAndScan(showMsg) },
                                    onPickLocalFolder = { folderPickerLauncher.launch(null) },
                                    onOpenImport = { showImportScreen = true },
                                    onStatus = showMsg,
                                )
                            }
                        }
                    }

                    playlistPickerTrack?.let { track ->
                        AlertDialog(
                            onDismissRequest = { playlistPickerTrack = null },
                            title = { Text("Add to Playlist") },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (playlists.isEmpty()) {
                                        Text("No playlists yet.")
                                    } else {
                                        playlists.forEach { pl ->
                                            TextButton(
                                                onClick = {
                                                    scope.launch {
                                                        app.repository.addTrackToPlaylist(pl, track)
                                                        snackbar.showSnackbar("Added to ${pl.name}")
                                                    }
                                                    playlistPickerTrack = null
                                                },
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(pl.name)
                                            }
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { playlistPickerTrack = null }) { Text("Close") }
                            },
                        )
                    }

                    editingTrack?.let { track ->
                        TagEditorDialog(
                            track = track,
                            onDismiss = { editingTrack = null },
                            onSave = { title, artist, album, year, genre, coverBase64, coverMime, clearCover ->
                                editingTrack = null
                                scope.launch {
                                    app.repository.editTrackTags(
                                        track = track,
                                        title = title,
                                        artist = artist,
                                        album = album,
                                        year = year,
                                        genre = genre,
                                        coverBase64 = coverBase64,
                                        coverMime = coverMime,
                                        clearCover = clearCover,
                                    )
                                        .onSuccess { snackbar.showSnackbar("Saved tags for ${it.title}") }
                                        .onFailure { snackbar.showSnackbar("Tag save failed: ${it.message}") }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun requestAudioPermissionAndScan(onStatus: (String) -> Unit) {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            lifecycleScope.launch {
                val n = app.repository.scanLocalLibrary()
                onStatus("Scanned $n local tracks")
            }
        } else {
            pendingScanStatus = onStatus
            audioPermissionLauncher.launch(perm)
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            }
        }
        if (uris.isNotEmpty()) {
            lifecycleScope.launch { app.repository.importSharedAudioUris(uris) }
        }
    }
}
