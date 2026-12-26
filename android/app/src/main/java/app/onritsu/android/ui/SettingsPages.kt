package app.onritsu.android.ui

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.BuildConfig
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import app.onritsu.android.data.AppUpdates
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.ServerStatusDto
import app.onritsu.android.data.nearbyServers
import app.onritsu.android.data.resultOf
import java.time.LocalDate
import kotlinx.coroutines.delay

private val THEMES = listOf("system" to "System", "dark" to "Dark", "light" to "Light")
private val QUALITIES = listOf("original" to "Original", "high" to "192k Opus", "medium" to "128k Opus", "low" to "64k Opus")
private val CROSSFADES = listOf(0, 1, 2, 3, 4, 5, 6, 8, 10, 12).map { it to if (it == 0) "Off" else "$it s" }

@Composable
private fun SettingsFrame(shell: Shell, entry: NavEntry, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        PageHeader(shell, entry, (entry.page as Page.Fixed).label)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp), content = content)
    }
}

@Composable
internal fun SettingsPage(shell: Shell, entry: NavEntry, themeMode: String, onThemeChange: (String) -> Unit) {
    SettingsFrame(shell, entry) {
        SectionHeading("Appearance")
        ChoiceRow("Theme", THEMES, themeMode, onThemeChange)
        PlaybackSettings(shell.model)
        DiscordSettings(shell.model)
        ServerSettings(shell)
        BackupSettings(shell.model)
        shell.model.repository.updates?.let { UpdateSettings(shell.model, it) }
    }
}

@Composable
private fun UpdateSettings(model: MainViewModel, updates: AppUpdates) {
    val prefs = model.repository.prefs
    var isAutomatic by remember { mutableStateOf(prefs.autoUpdate) }
    val available by updates.available.collectAsStateWithLifecycle()
    val isDownloading by updates.isDownloading.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { resultOf { updates.look(download = false) } }
    SectionHeading("App")
    SettingRow("Version", value = "v${BuildConfig.VERSION_NAME}")
    SwitchRow("Automatic updates", checked = isAutomatic, onCheckedChange = {
        isAutomatic = it
        prefs.autoUpdate = it
    })
    available?.let {
        ActionRow("Update to v$it", enabled = !isDownloading, value = if (isDownloading) "Downloading" else null, onClick = model::update)
    }
}

@Composable
private fun PlaybackSettings(model: MainViewModel) {
    val prefs = model.repository.prefs
    val state by model.playback.state.collectAsStateWithLifecycle()
    var quality by remember(model.importedSettings) { mutableStateOf(prefs.streamQuality) }
    var onlineLyrics by remember(model.importedSettings) { mutableStateOf(prefs.allowLrclib) }
    SectionHeading("Playback")
    ChoiceRow("Stream quality", QUALITIES, quality, onChoose = {
        quality = it
        prefs.streamQuality = it
        model.playback.onStreamQualityChanged()
    })
    ChoiceRow("Crossfade", CROSSFADES, state.crossfadeSecs, onChoose = model.playback::setCrossfade)
    SwitchRow("Even volume", checked = state.evenVolume, onCheckedChange = model.playback::setEvenVolume)
    SwitchRow("Online lyrics (LRCLIB)", checked = onlineLyrics, onCheckedChange = {
        onlineLyrics = it
        prefs.allowLrclib = it
        model.playback.reloadLyrics()
    })
}

@Composable
private fun DiscordSettings(model: MainViewModel) {
    val prefs = model.repository.prefs
    var enabled by remember(model.importedSettings) { mutableStateOf(prefs.discordRpcEnabled) }
    var covers by remember(model.importedSettings) { mutableStateOf(prefs.discordCovers) }
    SectionHeading("Discord")
    SwitchRow("Discord Rich Presence", checked = enabled, onCheckedChange = {
        enabled = it
        prefs.discordRpcEnabled = it
        model.playback.onDiscordRpcSettingsChanged()
    })
    SwitchRow("Covers from MusicBrainz", checked = covers, enabled = enabled, onCheckedChange = {
        covers = it
        prefs.discordCovers = it
        model.playback.onDiscordRpcSettingsChanged()
    })
}

@Composable
private fun ServerSettings(shell: Shell) {
    val model = shell.model
    val repository = model.repository
    SectionHeading("Server")
    if (!model.serverConnected) {
        ActionRow(Page.Fixed.SIGN_IN.label, onClick = { shell.open(Page.Fixed.SIGN_IN) })
        return
    }
    val sessionExpired by repository.sessionExpired.collectAsStateWithLifecycle()
    var libraries by remember { mutableStateOf("") }
    var version by remember { mutableStateOf("") }
    var syncing by remember { mutableStateOf(false) }
    var keepAll by remember { mutableStateOf(repository.prefs.keepAll) }
    var uploadNew by remember { mutableStateOf(repository.prefs.uploadNewSongs) }
    var mobileData by remember { mutableStateOf(repository.prefs.syncOnMobileData) }
    LaunchedEffect(sessionExpired) {
        if (sessionExpired) return@LaunchedEffect
        repository.fetchServerLibraries().onSuccess { libraries = "${it.size}" }
        repository.fetchServerStatus().onSuccess { version = "v${it.version}" }
    }
    SettingRow("Address", value = repository.prefs.serverUrl)
    SettingRow("Sync now", enabled = !syncing && !sessionExpired, value = if (syncing) "Syncing" else null, onClick = {
        syncing = true
        model.launch {
            repository.syncFromServer()
                .onSuccess { model.show("Synced ${countOf(it, "song")}") }
                .onFailure { model.fail("Sync failed: ${errorText(it)}") }
            syncing = false
        }
    })
    SwitchRow("Keep all songs on this phone", checked = keepAll, onCheckedChange = {
        keepAll = it
        repository.setKeepAll(it)
    })
    if (repository.phoneSource != null) {
        SwitchRow("Upload new songs to the server", checked = uploadNew, onCheckedChange = {
            uploadNew = it
            repository.setUploadNewSongs(it)
        })
    }
    val syncsSongs = keepAll || (uploadNew && repository.phoneSource != null)
    SwitchRow("Sync songs over mobile data", checked = mobileData, enabled = syncsSongs, onCheckedChange = {
        mobileData = it
        repository.setSyncOnMobileData(it)
    })
    SettingRow(Page.Fixed.LIBRARIES.label, value = libraries, onClick = { shell.open(Page.Fixed.LIBRARIES) })
    SettingRow(Page.Fixed.STATUS.label, value = version, onClick = { shell.open(Page.Fixed.STATUS) })

    SectionHeading("Account")
    val role = (repository.prefs.userRole ?: "member").replaceFirstChar(Char::uppercase)
    SettingRow("Signed in as", value = "${repository.prefs.username} ($role)")
    SettingRow("Password", enabled = !sessionExpired, onClick = { model.dialog = OpenDialog.ChangePassword })
    val offline by model.offlineTracks.collectAsStateWithLifecycle()
    SettingRow("Sign out", enabled = offline != null, onClick = {
        // Only the songs on this phone leave something to decide.
        if (offline.orEmpty().any { it.isKeptFromServer }) model.dialog = OpenDialog.SignOut else model.signOut(keepDownloads = false)
    })
}

@Composable
private fun BackupSettings(model: MainViewModel) {
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) model.exportData(uri)
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importData(uri)
    }
    SectionHeading("Backup")
    SettingRow("Export", onClick = { exporter.launch("onritsu-backup-${LocalDate.now()}.json") })
    // Some file managers report a .json file under a generic type.
    SettingRow("Import", onClick = {
        importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
    })
}

@Composable
internal fun LibrariesPage(shell: Shell, entry: NavEntry) {
    val model = shell.model
    val repository = model.repository
    var libraries by remember { mutableStateOf<List<LibraryRecordDto>>(emptyList()) }
    var isLoaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var loads by remember { mutableIntStateOf(0) }
    var scanningId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(loads) {
        error = null
        repository.fetchServerLibraries()
            .onSuccess {
                libraries = it
                isLoaded = true
            }
            .onFailure { error = errorText(it) }
    }

    fun rescan(library: LibraryRecordDto) {
        scanningId = library.id
        model.launch {
            repository.scanServerLibrary(library.id)
                .onSuccess { model.show(libraryScanMessage(it)) }
                .onFailure { model.fail("Scan failed: ${errorText(it)}") }
            scanningId = null
            loads++
        }
    }

    SettingsFrame(shell, entry) {
        error?.let { LoadError(it, onRetry = { loads++ }) }
        if (isLoaded && libraries.isEmpty()) EmptyText("No libraries")
        libraries.forEach { library ->
            SettingRow(
                library.name,
                modifier = Modifier.heightIn(min = 68.dp),
                detail = libraryLines(library, isScanning = scanningId == library.id),
                detailColor = if (library.available) colors.muted else colors.danger,
                trailing = if (!library.canWrite) {
                    null
                } else {
                    {
                        MenuButton(Glyph.MORE, "More") {
                            ActionMenu(
                                library.name,
                                listOf(MenuEntry(Glyph.RECENT, "Rescan", enabled = scanningId == null) { rescan(library) }),
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
internal fun StatusPage(shell: Shell, entry: NavEntry) {
    var status by remember { mutableStateOf<ServerStatusDto?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loads by remember { mutableIntStateOf(0) }
    LaunchedEffect(loads) {
        error = null
        shell.model.repository.fetchServerStatus()
            .onSuccess { status = it }
            .onFailure { error = errorText(it) }
    }
    SettingsFrame(shell, entry) {
        val shown = status
        val failure = error
        if (failure != null) {
            LoadError(failure, onRetry = { loads++ })
        } else if (shown != null) {
            SettingRow("Version", value = "v${shown.version}")
            shown.update?.let { SettingRow("New version", value = "v$it") }
            SettingRow("Database version", value = "${shown.schemaVersion}")
            SettingRow("Songs", value = "${shown.totalTracks}")
            SettingRow("Loudness", value = "${shown.analyzedLoudness} / ${shown.totalTracks}")
            SettingRow("Waveforms", value = "${shown.analyzedWaveform} / ${shown.totalTracks}")
            SettingRow("Transcode cache", value = "${sizeText(shown.transcodeCacheBytes)} / ${sizeText(shown.transcodeCacheMaxBytes)}")
            ActionRow("Refresh", onClick = { loads++ })
        }
    }
}

@Composable
internal fun SignInPage(shell: Shell, entry: NavEntry) {
    val model = shell.model
    val prefs = model.repository.prefs
    var address by rememberSaveable(model.importedSettings) { mutableStateOf(prefs.serverUrl) }
    var username by rememberSaveable(model.importedSettings) { mutableStateOf(prefs.username.orEmpty()) }
    var inviteCode by rememberSaveable { mutableStateOf("") }
    var isRegistering by rememberSaveable { mutableStateOf(false) }
    // Not saveable: a password must not end up in the saved instance state.
    var password by remember { mutableStateOf("") }
    var marksEmpty by remember { mutableStateOf(false) }
    val lockedSecs = remainingSecs(model.signInError?.lockedUntil)

    DisposableEffect(Unit) { onDispose { model.signInError = null } }
    LaunchedEffect(model.serverConnected) {
        if (model.serverConnected) shell.navigate(shell.nav.close(entry.page))
    }

    val context = LocalContext.current
    val nearby by remember { nearbyServers(context) }.collectAsStateWithLifecycle(emptyList())

    fun submit() {
        if (model.authBusy) return
        marksEmpty = address.isBlank() || username.isBlank() || password.isEmpty() || (isRegistering && inviteCode.isBlank())
        if (marksEmpty || lockedSecs > 0) return
        if (isRegistering) model.register(address, inviteCode, username, password) else model.signIn(address, username, password)
    }

    SettingsFrame(shell, entry) {
        Column(
            Modifier.align(Alignment.CenterHorizontally).padding(24.dp).widthIn(max = 340.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            model.signInError?.let { error ->
                if (error.lockedUntil == null) ErrorText(error.text) else if (lockedSecs > 0) ErrorText("${error.text}. Try again in ${formatMs(lockedSecs * 1_000L)}")
            }
            if (nearby.isNotEmpty()) {
                Column {
                    nearby.forEach { server ->
                        val isChosen = address.trim().trimEnd('/').equals(server.url, ignoreCase = true)
                        SettingRow(
                            server.name,
                            detail = server.url,
                            color = if (isChosen) colors.accent else Color.Unspecified,
                            weight = FontWeight.Medium,
                            sides = 0.dp,
                            onClick = { address = server.url },
                        )
                    }
                }
            }
            LineField(address, { address = it }, "Address", isError = marksEmpty && address.isBlank(), keyboardType = KeyboardType.Uri)
            if (isUnencryptedUrl(address)) ErrorText("Plain HTTP connection")
            if (isRegistering) LineField(inviteCode, { inviteCode = it }, "Invite code", isError = marksEmpty && inviteCode.isBlank())
            LineField(username, { username = it }, "Username", isError = marksEmpty && username.isBlank())
            PasswordField(password, { password = it }, "Password", isError = marksEmpty && password.isEmpty(), onDone = ::submit)
            FilledAction(
                label = if (model.authBusy) "Connecting" else if (isRegistering) "Create account" else "Sign in",
                enabled = !model.authBusy,
                onClick = ::submit,
            )
            TextAction(
                if (isRegistering) "Sign in" else "Use an invite code",
                onClick = {
                    isRegistering = !isRegistering
                    marksEmpty = false
                    model.signInError = null
                },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
    }
}

/** Counts down to [until] on the clock of [SystemClock.elapsedRealtime]. */
@Composable
private fun remainingSecs(until: Long?): Long {
    fun left() = if (until == null) 0L else ((until - SystemClock.elapsedRealtime() + 999L) / 1_000L).coerceAtLeast(0L)
    var secs by remember(until) { mutableLongStateOf(left()) }
    LaunchedEffect(until) {
        while (secs > 0L) {
            delay(1_000L)
            secs = left()
        }
    }
    return secs
}

/** The one button with a background. */
@Composable
private fun FilledAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = colors
    Box(
        Modifier
            .padding(top = 8.dp)
            .fillMaxWidth()
            .alpha(if (enabled) 1f else DISABLED)
            .clip(RoundedCornerShape(4.dp))
            .drawBehind { drawRect(colors.accent) }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 46.dp),
        contentAlignment = Alignment.Center,
    ) {
        Line(label, color = colors.onAccent, weight = FontWeight.Bold)
    }
}
