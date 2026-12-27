package app.onritsu.android.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.UploadState

@Composable
internal fun AddMusicPage(shell: Shell, entry: NavEntry) {
    val model = shell.model
    LaunchedEffect(model.serverConnected) {
        if (model.serverConnected) model.finder.load()
    }
    DisposableEffect(model) {
        model.finder.isOpen = true
        onDispose { model.finder.isOpen = false }
    }
    Column(Modifier.fillMaxSize()) {
        PageHeader(shell, entry, Page.Fixed.ADD.label)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val finder = model.finder
            if (finder.isReady) FindSongs(model)
            if (finder.isReady && finder.isAsked) return@Column
            ThisPhone(model)
            if (model.serverConnected) ServerImports(shell) else FileImports(shell)
        }
    }
}

/** Up to Android 10 the picker hides the storage of the phone until this is asked for. */
private class PickFolder : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?): Intent =
        super.createIntent(context, input)
            .putExtra("android.content.extra.SHOW_ADVANCED", true)
            .putExtra("android.provider.extra.SHOW_ADVANCED", true)
}

@Composable
private fun ThisPhone(model: MainViewModel) {
    val context = LocalContext.current
    val folderPicker = rememberLauncherForActivityResult(PickFolder()) { uri ->
        if (uri != null) model.addFolder(uri)
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        model.scanDevice(permissionGranted = it.values.all { granted -> granted })
    }

    SectionHeading("This phone")
    ActionRow(
        "Scan phone",
        enabled = !model.scanning,
        value = if (model.scanning) "Scanning" else null,
        onClick = {
            val permissions = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                    arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                // Editing tags in place needs the write permission up to Android 9.
                else -> arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                )
            }
            val granted = permissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
            if (granted) model.scanDevice(permissionGranted = true) else permissionLauncher.launch(permissions)
        },
    )
    ActionRow("Add folder", enabled = !model.scanning, onClick = { folderPicker.launch(null) })
    val withoutAccess by model.repository.foldersWithoutAccess.collectAsStateWithLifecycle()
    model.localFolders.forEach { uri ->
        val name = folderLabel(uri)
        val hasAccess = uri !in withoutAccess
        SettingRow(
            name,
            detail = if (hasAccess) null else "No access",
            detailColor = colors.danger,
            onClick = if (hasAccess || model.scanning) null else ({ folderPicker.launch(folderDocument(uri)) }),
            trailing = {
                TextAction(
                    "Remove",
                    onClick = { model.dialog = OpenDialog.RemoveFolder(uri) },
                    enabled = !model.scanning,
                    color = colors.danger,
                    description = "Remove $name",
                )
            },
        )
    }
}

/** The folder picker opens at a folder only when it gets the address of its document. */
private fun folderDocument(treeUri: String): Uri? = runCatching {
    val tree = Uri.parse(treeUri)
    DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
}.getOrNull()

@Composable
private fun PlaylistFile(model: MainViewModel) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.openPlaylistFile(uri)
    }
    SectionHeading("Playlist file")
    // Many file managers do not know the type of a playlist file.
    ActionRow("Import .m3u8", onClick = { picker.launch(arrayOf("*/*")) })
    if (model.notFound.isNotEmpty()) {
        SectionHeading("Not found")
        model.notFound.forEach { SettingRow(it, color = colors.muted) }
    }
}

/** The data that Spotify gives its users. */
@Composable
private fun SpotifyFiles(shell: Shell) {
    val model = shell.model
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) model.importSpotify(uris)
    }
    val missing by model.missing.collectAsStateWithLifecycle()
    SectionHeading("Spotify")
    ActionRow(
        "Import data",
        enabled = model.importing == null,
        value = if (model.importing == SPOTIFY) "Importing" else null,
        // Some file managers do not know the type of a zip file.
        onClick = { picker.launch(arrayOf("*/*")) },
    )
    model.finder.readers.forEach { (id, name) -> key(id) { ExportFile(model, id, name) } }
    val count = missing.orEmpty().size
    if (count > 0) SettingRow(Page.Fixed.MISSING.label, value = countOf(count, "song"), onClick = { shell.open(Page.Fixed.MISSING) })
}

/** What another service gives its users, for an importer that can read it. */
@Composable
private fun ExportFile(model: MainViewModel, importerId: String, name: String) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importExport(importerId, uri)
    }
    SectionHeading(name)
    ActionRow(
        "Import data",
        enabled = model.importing == null,
        value = if (model.importing == importerId) "Importing" else null,
        onClick = { picker.launch(arrayOf("*/*")) },
    )
}

@Composable
private fun FileImports(shell: Shell) {
    PlaylistFile(shell.model)
    SpotifyFiles(shell)
}

@Composable
private fun ServerImports(shell: Shell) {
    val model = shell.model
    val finder = model.finder
    finder.librariesError?.let { LoadError(it, onRetry = { finder.load() }) }
    if (finder.libraries.orEmpty().any { it.canWrite }) Upload(model)
    FileImports(shell)
    if (finder.libraries != null) Importers(model)
}

/** Searches new songs and adds them. */
@Composable
private fun FindSongs(model: MainViewModel) {
    val finder = model.finder
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val canSearch = finder.query.isNotBlank() && finder.canAdd && !finder.isSearching
    fun search() {
        if (!canSearch) return
        keyboard?.hide()
        finder.search()
    }
    Row(
        Modifier.fillMaxWidth().padding(start = inset, top = 4.dp, end = inset - TEXT_ACTION_SIDES, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BareField(
            value = finder.query,
            onValueChange = { finder.query = it },
            label = "Song or link",
            modifier = Modifier.weight(1f).focusRequester(focus),
            placeholder = "Song or link",
            minHeight = 44.dp,
            options = KeyboardOptions(imeAction = ImeAction.Search),
            onAction = ::search,
            trailing = {
                if (finder.query.isNotEmpty() || finder.isAsked) {
                    IconAction(Glyph.CLOSE, "Clear", onClick = {
                        finder.clear()
                        focus.requestFocus()
                    })
                }
            },
        )
        TextAction(if (isLink(finder.query)) "Add" else "Search", ::search, enabled = canSearch)
    }
    finder.wanted?.let { SettingRow("Missing song", value = "${it.artist} - ${it.title}") }
    if (finder.choices.size > 1) {
        ChoiceRow("Importer", finder.choices, finder.importerId, onChoose = finder::choose)
    }
    val usable = finder.libraries.orEmpty().filter { acceptsUploads(it) }
    if (usable.size > 1 && !finder.isOnPhone) ChoiceRow("Library", usable.map { it.id to it.name }, finder.targetId, onChoose = { finder.targetId = it })

    val songs = finder.songs
    val error = finder.error
    when {
        error != null -> LoadError(error, onRetry = finder::search)
        finder.isSearching -> Box(Modifier.height(56.dp).padding(horizontal = inset), contentAlignment = Alignment.CenterStart) { Ring("Searching") }
        songs == null -> finder.others.forEach { job ->
            SettingRow(
                job.title?.takeIf { it.isNotBlank() } ?: job.id,
                value = if (job.status == "error") "Not added" else "Adding",
                detail = job.error?.takeIf { it.isNotBlank() }?.let { errorCodeText(it) },
                detailColor = colors.danger,
            )
        }
        songs.isEmpty() -> EmptyText("No matches")
        else -> songs.forEach { song -> key(song.key) { Found(model, song) } }
    }
}

@Composable
private fun Found(model: MainViewModel, song: FoundSong) {
    val finder = model.finder
    val playing by model.currentTrack.collectAsStateWithLifecycle()
    val import = finder.imports[song.key]
    val state = import?.state
    val title = import?.title ?: song.title
    FoundSongRow(
        title = title,
        detail = import?.error?.let { "Not added: $it" }
            ?: listOfNotNull(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" - ").ifEmpty { null },
        cover = song.cover,
        length = song.durationMs?.takeIf { it > 0L }?.let { formatMs(it) }.orEmpty(),
        isCurrent = import?.trackId != null && (playing?.id == import.trackId || playing?.remoteId == import.trackId),
        isFailed = state == SongImport.State.FAILED,
        onClick = { finder.open(song) },
        trailing = {
            when (state) {
                null -> IconAction(Glyph.ADD, "Add $title", onClick = { finder.add(song) }, active = true)
                SongImport.State.ADDING -> Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { Ring("Adding") }
                SongImport.State.ADDED -> Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { GlyphIcon(Glyph.CHECK, label = "Added") }
                SongImport.State.FAILED -> TextAction("Retry", onClick = { finder.add(song) }, description = "Retry $title")
            }
        },
    )
}

@Composable
private fun Upload(model: MainViewModel) {
    val repository = model.repository
    val finder = model.finder
    val targetId = finder.targetId
    val rows by repository.uploadRows.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && targetId.isNotBlank()) repository.enqueueUploads(targetId, uris, finder.subfolder)
    }

    SectionHeading("Upload")
    ChoiceRow(
        label = "Library",
        options = finder.libraries.orEmpty().filter { acceptsUploads(it) }.map { it.id to it.name },
        chosen = targetId,
        onChoose = { finder.targetId = it },
        enabled = targetId.isNotBlank(),
        otherwise = "Unavailable",
    )
    SettingRow(
        "Subfolder",
        value = finder.subfolder.ifEmpty { "None" },
        onClick = { model.dialog = OpenDialog.Subfolder },
        enabled = targetId.isNotBlank(),
    )
    ActionRow("Choose files", enabled = targetId.isNotBlank(), onClick = { picker.launch(arrayOf("audio/*")) })
    rows.forEach { row ->
        SettingRow(
            row.name,
            value = uploadStateText(row),
            valueColor = if (row.state == UploadState.FAILED) colors.danger else colors.muted,
        )
    }
}

@Composable
private fun Importers(model: MainViewModel) {
    if (model.repository.prefs.userRole !in setOf("owner", "admin")) return
    SectionHeading("Importers")
    model.finder.importers.forEach { importer ->
        SettingRow(importer.name, detail = importer.baseUrl, trailing = {
            TextAction(
                "Remove",
                onClick = { model.dialog = OpenDialog.RemoveImporter(importer) },
                color = colors.danger,
                description = "Remove ${importer.name}",
            )
        })
    }
    ActionRow("Add importer", onClick = { model.dialog = OpenDialog.AddImporter })
}
