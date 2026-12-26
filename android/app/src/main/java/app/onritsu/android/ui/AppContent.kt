package app.onritsu.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.Notice
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.hypot

/** Above this width the menu stays open. */
private val WIDE_FROM = 860.dp
private val MENU_WIDTH = 264.dp
private val DRAWER_WIDTH = 300.dp
private const val MESSAGE_MS = 4_000L
private const val ERROR_MS = 8_000L

/** An error stays at least this long when another message follows. */
private const val ERROR_MIN_MS = 2_500L

@Composable
fun AppContent(model: MainViewModel) {
    val context = LocalContext.current
    val currentTrack by model.currentTrack.collectAsStateWithLifecycle()
    val navState = rememberSaveable(stateSaver = NavStateSaver) { mutableStateOf(NavState()) }
    var coverAccent by remember { mutableStateOf<Int?>(null) }
    var themeMode by remember(model.importedSettings) { mutableStateOf(model.repository.prefs.themeMode) }
    var panel by rememberSaveable { mutableStateOf(PlayerPanel.NONE) }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val queue = model.queue.collectAsStateWithLifecycle()
    val playlists = model.playlists.collectAsStateWithLifecycle()
    val shell = remember(model, drawer, pages) {
        Shell(
            model = model,
            navState = navState,
            queueState = queue,
            playlistsState = playlists,
            isDrawerOpen = { drawer.isOpen },
            openDrawer = { scope.launch { drawer.open() } },
            navigate = { next ->
                val old = navState.value
                old.entries.filter { gone -> next.entries.none { it.id == gone.id } }.forEach { pages.removeState(it.id) }
                if (old.entry.id != next.entry.id) model.endModes()
                if (next.entry.filter.isNotEmpty()) model.reordering = false
                navState.value = next
                if (drawer.isOpen) scope.launch { drawer.close() }
            },
        )
    }
    val nav = navState.value

    // Disabled where Back leaves the app, which lets the system play its own predictive animation.
    BackHandler(enabled = nav.back() != null && drawer.isClosed) { shell.back() }

    // Nothing is loaded any more, or the saved queue of the last process turned out to be empty.
    LaunchedEffect(currentTrack == null) {
        if (currentTrack == null) {
            model.playback.awaitRestored()
            if (model.playback.state.value.currentTrack == null && shell.nav.showNowPlaying) {
                shell.navigate(shell.nav.copy(showNowPlaying = false))
            }
        }
    }

    val cover = remember(currentTrack) { currentTrack?.let { model.repository.resolveCoverModel(it) } }
    LaunchedEffect(currentTrack?.id, cover) {
        coverAccent = AccentExtractor.fromCover(context, cover)
    }

    OnritsuTheme(coverAccent, themeMode) {
        val message = remember { mutableStateOf<Notice?>(null) }
        ShowMessages(model.messages, message)
        // Takes the focus the system gives to a new window, which would otherwise go to the filter field.
        BoxWithConstraints(Modifier.fillMaxSize().focusTarget()) {
            val wide = maxWidth > WIDE_FROM
            LaunchedEffect(wide) { if (wide) drawer.snapTo(DrawerValue.Closed) }
            // The keyboard would cover the lower half of the menu, and Back would first leave the filter field.
            val focus = LocalFocusManager.current
            LaunchedEffect(drawer.targetValue) { if (drawer.targetValue == DrawerValue.Open) focus.clearFocus() }
            CompositionLocalProvider(LocalWide provides wide, LocalMenus provides shell.menus) {
                val track = currentTrack
                if (nav.showNowPlaying && track != null) {
                    NowPlayingScreen(shell, track, panel, onPanel = { panel = it }, showLyrics, onLyrics = { showLyrics = it })
                    MessageBar(message, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(bottom = 16.dp))
                } else {
                    MainSurface(
                        shell = shell,
                        track = track,
                        drawer = drawer,
                        drawerWidth = min(DRAWER_WIDTH, maxWidth * 0.86f),
                        message = message,
                        onOpenEqualizer = {
                            panel = PlayerPanel.EQUALIZER
                            shell.showNowPlaying()
                        },
                    ) {
                        OpenPage(shell, pages, themeMode) { chosen ->
                            themeMode = chosen
                            model.repository.prefs.themeMode = chosen
                        }
                    }
                }
                MenuSurface(shell.menus)
                Dialogs(shell)
            }
        }
    }
}

@Composable
private fun OpenPage(shell: Shell, pages: SaveableStateHolder, themeMode: String, onThemeChange: (String) -> Unit) {
    val entry = shell.nav.entry
    pages.SaveableStateProvider(entry.id) {
        PageContent(shell, entry, themeMode, onThemeChange)
    }
}

/** Puts one message after the other into [shown]. A new one takes the place of the last, but not of an error just shown. */
@Composable
private fun ShowMessages(messages: ReceiveChannel<Notice>, shown: MutableState<Notice?>) {
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(messages) {
        var next: Notice? = null
        while (true) {
            val notice = next ?: messages.receive()
            shown.value = notice
            var left = accessibility.timeFor(if (notice.isError) ERROR_MS else MESSAGE_MS)
            if (notice.isError) {
                delay(ERROR_MIN_MS)
                left -= ERROR_MIN_MS
            }
            next = withTimeoutOrNull(left) { messages.receive() }
            if (next == null) shown.value = null
        }
    }
}

/** Longer for people who asked the system for more time to read. */
private fun AccessibilityManager?.timeFor(ms: Long): Long =
    this?.calculateRecommendedTimeoutMillis(ms, containsText = true) ?: ms

@Composable
private fun MessageBar(shown: MutableState<Notice?>, modifier: Modifier) {
    val message = shown.value ?: return
    Box(
        modifier
            .padding(horizontal = 14.dp)
            .background(colors.hover)
            .border(1.dp, colors.line)
            .clickable(onClickLabel = "Close") { shown.value = null }
            .padding(horizontal = 16.dp, vertical = 9.dp)
            .semantics { liveRegion = if (message.isError) LiveRegionMode.Assertive else LiveRegionMode.Polite },
    ) {
        Line(message.text, maxLines = 4, color = if (message.isError) colors.danger else colors.text)
    }
}

@Composable
private fun MainSurface(
    shell: Shell,
    track: TrackEntity?,
    drawer: DrawerState,
    drawerWidth: Dp,
    message: MutableState<Notice?>,
    onOpenEqualizer: () -> Unit,
    page: @Composable () -> Unit,
) {
    val wide = LocalWide.current
    val frame: @Composable () -> Unit = {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = colors.text,
            contentWindowInsets = WindowInsets(0),
            bottomBar = { BottomBars(shell, track, onOpenEqualizer) },
        ) { innerPadding ->
            Row(Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)) {
                if (wide) SideMenu(shell, MENU_WIDTH)
                PageAccent(shell.pageAccent) {
                    Box(Modifier.weight(1f).fillMaxHeight().pageGlow(colors), contentAlignment = Alignment.BottomCenter) {
                        val sides = WindowInsetsSides.Vertical + if (wide) WindowInsetsSides.End else WindowInsetsSides.Horizontal
                        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(sides))) {
                            SessionBanner(shell.model)
                            Box(Modifier.weight(1f)) { page() }
                        }
                        MessageBar(message, Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(sides)).padding(bottom = 16.dp))
                    }
                }
            }
        }
    }
    if (wide) {
        frame()
    } else {
        ModalNavigationDrawer(
            drawerState = drawer,
            scrimColor = SCRIM,
            drawerContent = {
                ModalDrawerSheet(
                    drawerState = drawer,
                    drawerShape = RectangleShape,
                    drawerContainerColor = colors.up,
                    drawerContentColor = colors.text,
                    drawerTonalElevation = 0.dp,
                    windowInsets = WindowInsets(0),
                ) { SideMenu(shell, drawerWidth) }
            },
            content = frame,
        )
    }
}

/** The page color with the accent fading in from the top right corner. */
private fun Modifier.pageGlow(colors: OnritsuColors): Modifier = drawBehind {
    drawRect(colors.bg)
    drawRect(
        Brush.radialGradient(
            0f to colors.soft,
            0.6f to colors.soft.copy(alpha = 0f),
            center = Offset(size.width, 0f),
            radius = hypot(size.width, size.height).coerceAtLeast(1f),
        ),
    )
}

/** Stays until the session works again. */
@Composable
private fun SessionBanner(model: MainViewModel) {
    val expired by model.repository.sessionExpired.collectAsStateWithLifecycle()
    if (!expired || !model.serverConnected) return
    SettingRow(
        label = "Session expired",
        color = colors.danger,
        modifier = Modifier.background(colors.danger.copy(alpha = 0.14f)),
        trailing = { TextAction("Reconnect", onClick = { model.openReconnect() }) },
    )
}

/** Running transfers and the player, down to the edge of the screen. */
@Composable
private fun BottomBars(shell: Shell, track: TrackEntity?, onOpenEqualizer: () -> Unit) {
    val repository = shell.model.repository
    val downloads by repository.downloads.collectAsStateWithLifecycle()
    val uploads by repository.uploads.collectAsStateWithLifecycle()
    val isTransferring = downloads.isActive || uploads.isActive
    if (track == null && !isTransferring) return
    val colors = colors
    Column(
        Modifier
            .fillMaxWidth()
            .drawBehind { drawRect(colors.up) }
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        if (isTransferring) {
            Column(Modifier.lineAbove(colors)) {
                TransferRow("Downloading", downloads, onCancel = { repository.cancelDownloads() })
                TransferRow("Uploading", uploads, onCancel = { repository.cancelUploads() })
            }
        }
        if (track != null) PlayerBar(shell, track, onOpenEqualizer)
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
    }
}
