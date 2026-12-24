package app.onritsu.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.UploadState
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.api.ImporterSearchItemDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.api.LibraryRecordDto
import kotlinx.coroutines.delay

private const val POLL_MS = 2_500L

private fun ImporterJobDto.isPending(): Boolean = status == "queued" || status == "running"

@Composable
internal fun AddMusicPage(shell: Shell, entry: NavEntry) {
    val model = shell.model
    Column(Modifier.fillMaxSize()) {
        PageHeader(shell, entry, Page.Fixed.ADD.label)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            ThisPhone(model)
            if (model.serverConnected) ServerImports(model) else PlaylistFile(model)
        }
    }
}

@Composable
private fun ThisPhone(model: MainViewModel) {
    val context = LocalContext.current
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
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

@Composable
private fun ServerImports(model: MainViewModel) {
    var libraries by remember { mutableStateOf<List<LibraryRecordDto>?>(null) }
    var targetId by rememberSaveable { mutableStateOf("") }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loads by remember { mutableIntStateOf(0) }

    LaunchedEffect(loads) {
        loadError = null
        model.repository.fetchServerLibraries()
            .onSuccess {
                libraries = it
                targetId = pickUploadTarget(it, targetId)
            }
            .onFailure { loadError = errorText(it) }
    }

    loadError?.let { LoadError(it, onRetry = { loads++ }) }
    val loaded = libraries.orEmpty()
    if (loaded.any { it.canWrite }) Upload(model, loaded, targetId, onTarget = { targetId = it })
    PlaylistFile(model)
    if (libraries != null) Importers(model, targetId)
}

@Composable
private fun Upload(model: MainViewModel, libraries: List<LibraryRecordDto>, targetId: String, onTarget: (String) -> Unit) {
    val repository = model.repository
    val rows by repository.uploadRows.collectAsStateWithLifecycle()
    var subfolder by rememberSaveable { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && targetId.isNotBlank()) repository.enqueueUploads(targetId, uris, subfolder.trim())
    }

    SectionHeading("Upload")
    ChoiceRow(
        label = "Library",
        options = libraries.filter { acceptsUploads(it) }.map { it.id to it.name },
        chosen = targetId,
        onChoose = onTarget,
        enabled = targetId.isNotBlank(),
        otherwise = "Unavailable",
    )
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = inset), verticalAlignment = Alignment.CenterVertically) {
        Line("Subfolder", Modifier.weight(1f))
        BareField(subfolder, { subfolder = it }, "Subfolder", Modifier.weight(1f, fill = false).widthIn(max = 260.dp), minHeight = 40.dp)
    }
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
private fun Importers(model: MainViewModel, targetId: String) {
    val repository = model.repository
    val isAdmin = repository.prefs.userRole in setOf("owner", "admin")
    var importers by remember { mutableStateOf<List<ImporterSummaryDto>>(emptyList()) }
    var activeId by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var link by rememberSaveable { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<ImporterSearchItemDto>>(emptyList()) }
    var jobs by remember { mutableStateOf<List<ImporterJobDto>>(emptyList()) }

    suspend fun reloadJobs() {
        val id = activeId
        if (id.isBlank()) return
        repository.fetchImporterJobs(id)
            .onSuccess { if (id == activeId) jobs = it }
            .onFailure { model.fail("Jobs not loaded: ${errorText(it)}") }
    }

    fun trigger(itemId: String? = null, url: String? = null) = model.launch {
        repository.triggerImporter(activeId, targetId, itemId = itemId, url = url)
            .onSuccess {
                if (url != null) link = ""
                model.show("Import started")
                reloadJobs()
            }
            .onFailure { model.fail("Import failed: ${errorText(it)}") }
    }

    LaunchedEffect(model.importersVersion) {
        repository.fetchImporters()
            .onSuccess { loaded ->
                importers = loaded
                if (loaded.none { it.id == activeId }) {
                    activeId = loaded.firstOrNull()?.id.orEmpty()
                    results = emptyList()
                    jobs = emptyList()
                }
                reloadJobs()
            }
            .onFailure { model.fail("Importers not loaded: ${errorText(it)}") }
    }

    // Polls while a job is queued or running. A failed request is skipped, so polling survives it.
    val hasPendingJobs = jobs.any { it.isPending() }
    LaunchedEffect(activeId, hasPendingJobs) {
        val id = activeId
        while (id.isNotBlank() && hasPendingJobs) {
            delay(POLL_MS)
            repository.fetchImporterJobs(id).onSuccess { next ->
                val finished = next.count { it.status == "done" } > jobs.count { it.status == "done" }
                if (finished) model.launch { repository.syncFromServer() }
                jobs = next
            }
        }
    }

    if (importers.isEmpty() && !isAdmin) return
    SectionHeading("Importers")
    if (importers.isNotEmpty()) {
        ChoiceRow(
            label = "Importer",
            options = importers.map { it.id to it.name },
            chosen = activeId,
            onChoose = { id ->
                activeId = id
                results = emptyList()
                jobs = emptyList()
                model.launch { reloadJobs() }
            },
        )
        FieldRow(
            value = query,
            onValueChange = { query = it },
            label = "Search",
            action = if (searching) "Searching" else "Search",
            enabled = !searching,
            onAction = {
                val id = activeId
                searching = true
                model.launch {
                    repository.searchImporter(id, query.trim())
                        .onSuccess { if (id == activeId) results = it }
                        .onFailure { model.fail("Search failed: ${errorText(it)}") }
                    searching = false
                }
            },
        )
        FieldRow(
            value = link,
            onValueChange = { link = it },
            label = "Import from link",
            action = "Import",
            enabled = targetId.isNotBlank(),
            keyboardType = KeyboardType.Uri,
            onAction = { trigger(url = link.trim()) },
        )
        results.forEach { item ->
            val length = item.durationMs?.takeIf { it > 0L }?.let { formatMs(it) }
            SettingRow(
                item.title,
                detail = listOfNotNull(item.artist, length).filter { it.isNotBlank() }.joinToString(" / ").ifEmpty { null },
                trailing = {
                    TextAction(
                        "Import",
                        onClick = { trigger(itemId = item.id) },
                        enabled = targetId.isNotBlank(),
                        description = "Import ${item.title}",
                    )
                },
            )
        }
        if (jobs.isNotEmpty()) {
            SectionHeading("Jobs") {
                TextAction("Refresh", onClick = {
                    model.launch {
                        reloadJobs()
                        repository.syncFromServer().onFailure { model.fail("Sync failed: ${errorText(it)}") }
                    }
                })
            }
            jobs.forEach { job ->
                SettingRow(
                    job.title?.takeIf { it.isNotBlank() } ?: job.id,
                    value = job.status.replaceFirstChar { it.uppercase() },
                    detail = job.error?.takeIf { it.isNotBlank() },
                    detailColor = colors.danger,
                )
            }
        }
    }
    if (isAdmin) {
        importers.forEach { importer ->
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
}
