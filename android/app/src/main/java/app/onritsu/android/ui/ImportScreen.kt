package app.onritsu.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.api.ImporterSearchItemDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.UploadResponseDto
import kotlinx.coroutines.delay

private fun ImporterJobDto.isPending(): Boolean = status == "queued" || status == "running"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImportScreen(model: MainViewModel, onClose: () -> Unit) {
    val repository = model.repository
    val connected = model.serverConnected
    val isAdmin = repository.prefs.userRole in setOf("owner", "admin")
    val uploads by repository.uploads.collectAsStateWithLifecycle()
    val lastUpload by repository.lastUpload.collectAsStateWithLifecycle()

    var libraries by remember { mutableStateOf<List<LibraryRecordDto>>(emptyList()) }
    var targetLibId by rememberSaveable { mutableStateOf("") }
    var uploadSubfolder by rememberSaveable { mutableStateOf("") }

    var importers by remember { mutableStateOf<List<ImporterSummaryDto>>(emptyList()) }
    var activeImporterId by rememberSaveable { mutableStateOf("") }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var importUrl by rememberSaveable { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<ImporterSearchItemDto>>(emptyList()) }
    var jobs by remember { mutableStateOf<List<ImporterJobDto>>(emptyList()) }

    suspend fun reloadJobs() {
        val id = activeImporterId
        if (id.isBlank()) return
        repository.fetchImporterJobs(id)
            .onSuccess { if (id == activeImporterId) jobs = it }
            .onFailure { model.show("Jobs not loaded: ${errorText(it)}") }
    }

    suspend fun reloadAll() {
        repository.fetchServerLibraries()
            .onSuccess {
                libraries = it
                targetLibId = pickUploadTarget(it, targetLibId)
            }
            .onFailure { model.show("Libraries not loaded: ${errorText(it)}") }
        repository.fetchImporters()
            .onSuccess { loaded ->
                importers = loaded
                if (loaded.none { it.id == activeImporterId }) {
                    activeImporterId = loaded.firstOrNull()?.id.orEmpty()
                    jobs = emptyList()
                }
                reloadJobs()
            }
            .onFailure { model.show("Importers not loaded: ${errorText(it)}") }
    }

    fun triggerImport(message: String, itemId: String? = null, url: String? = null) = model.launch {
        repository.triggerImporter(activeImporterId, targetLibId, itemId = itemId, url = url)
            .onSuccess {
                model.show(message)
                reloadJobs()
            }
            .onFailure { model.show("Import failed: ${errorText(it)}") }
    }

    LaunchedEffect(connected) {
        if (connected) reloadAll()
    }

    // Polls while a job is queued or running. A failed request is skipped, so polling survives it.
    val hasPendingJobs = jobs.any { it.isPending() }
    LaunchedEffect(connected, activeImporterId, hasPendingJobs) {
        val id = activeImporterId
        while (connected && id.isNotBlank() && hasPendingJobs) {
            delay(2_500L)
            repository.fetchImporterJobs(id).onSuccess { next ->
                val finished = next.count { it.status == "done" } > jobs.count { it.status == "done" }
                if (finished) model.launch { repository.syncFromServer() }
                jobs = next
            }
        }
    }

    val uploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && targetLibId.isNotBlank()) {
            repository.enqueueUploads(targetLibId, uris, uploadSubfolder.trim())
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .widthIn(max = MAX_CONTENT_WIDTH)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Text(
                        "Import",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }

                if (!connected) {
                    SectionCard("Not connected") {}
                    return@Column
                }

                if (libraries.isNotEmpty()) {
                    SectionCard("Library") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            libraries.forEach { lib ->
                                FilterChip(
                                    selected = targetLibId == lib.id,
                                    enabled = acceptsUploads(lib),
                                    onClick = { targetLibId = lib.id },
                                    label = { Text(libraryLabel(lib)) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = uploadSubfolder,
                            onValueChange = { uploadSubfolder = it },
                            label = { Text("Subfolder (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            enabled = !uploads.isActive && targetLibId.isNotBlank(),
                            onClick = { uploadPicker.launch(arrayOf("audio/*")) },
                        ) { Text("Upload Audio Files") }
                        TransferRow("Uploading", uploads, onCancel = { repository.cancelUploads() })
                        lastUpload?.let { UploadResult(it) }
                    }
                }

                SectionCard(null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Importers", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (activeImporterId.isNotBlank()) {
                            TextButton(onClick = {
                                model.launch {
                                    reloadJobs()
                                    repository.syncFromServer()
                                        .onFailure { model.show("Sync failed: ${errorText(it)}") }
                                }
                            }) { Text("Refresh") }
                        }
                    }

                    if (importers.isEmpty()) {
                        Text(
                            "No importers",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            importers.forEach { imp ->
                                FilterChip(
                                    selected = activeImporterId == imp.id,
                                    onClick = {
                                        activeImporterId = imp.id
                                        searchResults = emptyList()
                                        jobs = emptyList()
                                        model.launch { reloadJobs() }
                                    },
                                    label = { Text(imp.name) },
                                )
                            }
                        }

                        FieldWithAction(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            label = "Search...",
                            action = if (searching) "..." else "Search",
                            enabled = !searching && activeImporterId.isNotBlank(),
                        ) {
                            searching = true
                            model.launch {
                                repository.searchImporter(activeImporterId, searchQuery)
                                    .onSuccess { searchResults = it }
                                    .onFailure { model.show("Search failed: ${errorText(it)}") }
                                searching = false
                            }
                        }

                        FieldWithAction(
                            value = importUrl,
                            onValueChange = { importUrl = it },
                            label = "Import URL...",
                            action = "Import",
                            enabled = activeImporterId.isNotBlank() && targetLibId.isNotBlank(),
                            keyboardType = KeyboardType.Uri,
                        ) {
                            triggerImport("Import job submitted", url = importUrl.trim())
                            importUrl = ""
                        }

                        if (searchResults.isNotEmpty()) {
                            ListLabel("Results")
                            searchResults.forEach { item ->
                                SearchResultRow(item, enabled = targetLibId.isNotBlank()) {
                                    triggerImport("Queued \"${item.title}\"", itemId = item.id)
                                }
                            }
                        }

                        if (jobs.isNotEmpty()) {
                            ListLabel("Recent Jobs")
                            jobs.take(15).forEach { JobRow(it) }
                        }
                    }
                }

                if (isAdmin) {
                    ManageImporters(model, importers, onChanged = { model.launch { reloadAll() } })
                }

                Spacer(Modifier.height(84.dp))
            }
        }
    }
}

@Composable
private fun ListLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun UploadResult(result: UploadResponseDto) {
    val failures = remember(result) { uploadFailures(result) }
    Text(uploadSummary(result), fontWeight = FontWeight.Medium)
    if (failures.isNotEmpty()) {
        ListLabel("Failed")
        failures.forEach { (name, reason) ->
            Column {
                Text(name, style = MaterialTheme.typography.bodySmall)
                if (reason != null) {
                    Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (result.duplicates.isNotEmpty()) {
        ListLabel("Already there")
        result.duplicates.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun FieldWithAction(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    action: String,
    enabled: Boolean,
    keyboardType: KeyboardType = KeyboardType.Text,
    onAction: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(enabled = enabled && value.isNotBlank(), onClick = onAction) { Text(action) }
    }
}

@Composable
private fun SearchResultRow(item: ImporterSearchItemDto, enabled: Boolean, onAdd: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            val sub = listOfNotNull(
                item.artist?.takeIf { it.isNotBlank() },
                item.durationMs?.takeIf { it > 0L }?.let { formatMs(it) },
            ).joinToString(" · ")
            if (sub.isNotBlank()) {
                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Button(enabled = enabled, onClick = onAdd) { Text("Add") }
    }
}

@Composable
private fun JobRow(job: ImporterJobDto) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(job.title?.takeIf { it.isNotBlank() } ?: job.id, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!job.error.isNullOrBlank()) {
                Text(job.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        Text(
            job.status,
            style = MaterialTheme.typography.labelSmall,
            color = if (job.status == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun ManageImporters(model: MainViewModel, importers: List<ImporterSummaryDto>, onChanged: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var removingId by rememberSaveable { mutableStateOf<String?>(null) }

    SectionCard("Add Importer") {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("Base URL") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        PasswordField(secret, { secret = it }, "Secret (optional)")
        Button(
            enabled = name.isNotBlank() && url.isNotBlank(),
            onClick = {
                val added = name.trim()
                model.launch {
                    model.repository.createImporter(added, url.trim(), secret.trim().ifEmpty { null })
                        .onSuccess {
                            name = ""
                            url = ""
                            secret = ""
                            model.show("Added \"$added\"")
                            onChanged()
                        }
                        .onFailure { model.show("Importer not added: ${errorText(it)}") }
                }
            },
        ) { Text("Add") }

        importers.forEach { imp ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(imp.name, fontWeight = FontWeight.Medium)
                    Text(imp.baseUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { removingId = imp.id }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            }
        }
    }

    importers.firstOrNull { it.id == removingId }?.let { imp ->
        ConfirmDialog(
            title = "Remove Importer",
            text = imp.name,
            confirmLabel = "Remove",
            onConfirm = {
                removingId = null
                model.launch {
                    model.repository.deleteImporter(imp.id)
                        .onSuccess { onChanged() }
                        .onFailure { model.show("Importer not removed: ${errorText(it)}") }
                }
            },
            onDismiss = { removingId = null },
        )
    }
}
