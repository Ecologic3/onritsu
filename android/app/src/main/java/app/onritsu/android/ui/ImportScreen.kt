package app.onritsu.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.api.ImporterSearchItemDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.api.LibraryRecordDto
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImportScreen(
    repository: MusicRepository,
    onClose: () -> Unit,
    onStatus: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val connected = repository.isServerConnected()
    val isAdmin = repository.prefs.userRole in setOf("owner", "admin")

    var libraries by remember { mutableStateOf<List<LibraryRecordDto>>(emptyList()) }
    var targetLibId by remember { mutableStateOf("") }
    var uploadSubfolder by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }

    var importers by remember { mutableStateOf<List<ImporterSummaryDto>>(emptyList()) }
    var activeImporterId by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var importUrl by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<ImporterSearchItemDto>>(emptyList()) }
    var jobs by remember { mutableStateOf<List<ImporterJobDto>>(emptyList()) }

    var newImpName by remember { mutableStateOf("") }
    var newImpUrl by remember { mutableStateOf("") }
    var newImpSecret by remember { mutableStateOf("") }

    fun reloadAll() {
        scope.launch {
            repository.fetchServerLibraries().onSuccess { libs ->
                libraries = libs
                if (targetLibId.isBlank() && libs.isNotEmpty()) {
                    targetLibId = libs.first().id
                }
            }
            repository.fetchImporters().onSuccess { imps ->
                importers = imps
                if (activeImporterId.isBlank() && imps.isNotEmpty()) {
                    activeImporterId = imps.first().id
                }
                if (activeImporterId.isNotBlank()) {
                    repository.fetchImporterJobs(activeImporterId).onSuccess { jobs = it }
                }
            }
        }
    }

    LaunchedEffect(connected) {
        if (connected) reloadAll()
    }

    // Auto-poll active sidecar jobs while any job is queued or running, then sync library when done.
    LaunchedEffect(activeImporterId, jobs) {
        val hasActive = jobs.any { it.status == "queued" || it.status == "running" }
        if (connected && activeImporterId.isNotBlank() && hasActive) {
            delay(2_500L)
            repository.fetchImporterJobs(activeImporterId).onSuccess { next ->
                val justFinished = next.count { it.status == "done" } > jobs.count { it.status == "done" }
                jobs = next
                if (justFinished) {
                    repository.syncFromServer()
                }
            }
        }
    }

    val uploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty() || targetLibId.isBlank()) return@rememberLauncherForActivityResult
        uploading = true
        scope.launch {
            repository.uploadAudioUrisToServer(targetLibId, uris, uploadSubfolder)
                .onSuccess { res ->
                    onStatus("Uploaded ${res.uploaded.size} audio file(s) to server")
                }
                .onFailure { onStatus("Upload failed: ${it.message}") }
            uploading = false
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Text(
                    "Upload & Sidecar Plugins",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
            }

            if (!connected) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Server Not Connected", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Connect your Onritsu server in Settings to upload tracks or use server-hosted HTTP Sidecar Importers. In standalone mode, share audio files directly into Onritsu from any Android app.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                return@Column
            }

            if (libraries.isNotEmpty()) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Target Library", fontWeight = FontWeight.SemiBold)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            libraries.forEach { lib ->
                                FilterChip(
                                    selected = targetLibId == lib.id,
                                    onClick = { targetLibId = lib.id },
                                    label = { Text(lib.name) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = uploadSubfolder,
                            onValueChange = { uploadSubfolder = it },
                            label = { Text("Direct upload subfolder (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            enabled = !uploading && targetLibId.isNotBlank(),
                            onClick = { uploadPicker.launch(arrayOf("audio/*")) },
                        ) {
                            Text(if (uploading) "Uploading..." else "Pick & Upload Audio Files")
                        }
                    }
                }
            }

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("External HTTP Sidecar Plugins", fontWeight = FontWeight.SemiBold)
                        if (activeImporterId.isNotBlank()) {
                            TextButton(onClick = {
                                scope.launch {
                                    repository.fetchImporterJobs(activeImporterId)
                                        .onSuccess {
                                            jobs = it
                                            repository.syncFromServer()
                                        }
                                        .onFailure { onStatus("Jobs refresh failed: ${it.message}") }
                                }
                            }) { Text("Refresh") }
                        }
                    }
                    Text(
                        "Connect any external service implementing Onritsu's open HTTP Sidecar Importer protocol.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (importers.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            importers.forEach { imp ->
                                FilterChip(
                                    selected = activeImporterId == imp.id,
                                    onClick = {
                                        activeImporterId = imp.id
                                        searchResults = emptyList()
                                        scope.launch {
                                            repository.fetchImporterJobs(imp.id).onSuccess { jobs = it }
                                        }
                                    },
                                    label = { Text(imp.name) },
                                )
                            }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                label = { Text("Search via plugin...") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                enabled = !searching && searchQuery.isNotBlank() && activeImporterId.isNotBlank(),
                                onClick = {
                                    searching = true
                                    scope.launch {
                                        repository.searchImporter(activeImporterId, searchQuery)
                                            .onSuccess { searchResults = it }
                                            .onFailure { onStatus("Search failed: ${it.message}") }
                                        searching = false
                                    }
                                },
                            ) { Text(if (searching) "..." else "Search") }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = importUrl,
                                onValueChange = { importUrl = it },
                                label = { Text("Or import by URL...") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                enabled = importUrl.isNotBlank() && activeImporterId.isNotBlank() && targetLibId.isNotBlank(),
                                onClick = {
                                    val url = importUrl.trim()
                                    importUrl = ""
                                    scope.launch {
                                        repository.triggerImporter(activeImporterId, targetLibId, url = url)
                                            .onSuccess {
                                                onStatus("Import job submitted")
                                                repository.fetchImporterJobs(activeImporterId).onSuccess { jobs = it }
                                            }
                                            .onFailure { onStatus("Import failed: ${it.message}") }
                                    }
                                },
                            ) { Text("Import") }
                        }

                        if (searchResults.isNotEmpty()) {
                            Text("Results", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            searchResults.forEach { item ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                        Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                        val sub = listOfNotNull(
                                            item.artist?.takeIf { it.isNotBlank() },
                                            item.durationMs?.takeIf { it > 0L }?.let { formatMs(it) },
                                        ).joinToString(" · ")
                                        if (sub.isNotBlank()) {
                                            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                        }
                                    }
                                    Button(
                                        enabled = targetLibId.isNotBlank(),
                                        onClick = {
                                            scope.launch {
                                                repository.triggerImporter(activeImporterId, targetLibId, itemId = item.id)
                                                    .onSuccess {
                                                        onStatus("Queued \"${item.title}\"")
                                                        repository.fetchImporterJobs(activeImporterId).onSuccess { jobs = it }
                                                    }
                                                    .onFailure { onStatus("Import failed: ${it.message}") }
                                            }
                                        },
                                    ) { Text("Add") }
                                }
                            }
                        }

                        if (jobs.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text("Recent Jobs", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            jobs.take(15).forEach { job ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                        Text(
                                            job.title?.takeIf { it.isNotBlank() } ?: job.id,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (!job.error.isNullOrBlank()) {
                                            Text(
                                                job.error,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error,
                                                maxLines = 2,
                                            )
                                        }
                                    }
                                    Text(
                                        job.status,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (job.status == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            "No external sidecar plugins registered on this server yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (isAdmin) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Register Sidecar Plugin (Admin)", fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = newImpName,
                            onValueChange = { newImpName = it },
                            label = { Text("Display name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = newImpUrl,
                            onValueChange = { newImpUrl = it },
                            label = { Text("Base URL (e.g. http://onritsu-sidecar:9000)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = newImpSecret,
                            onValueChange = { newImpSecret = it },
                            label = { Text("Shared secret (optional)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            enabled = newImpName.isNotBlank() && newImpUrl.isNotBlank(),
                            onClick = {
                                val n = newImpName.trim()
                                val u = newImpUrl.trim()
                                val s = newImpSecret.trim().ifEmpty { null }
                                scope.launch {
                                    repository.createImporter(n, u, s)
                                        .onSuccess {
                                            newImpName = ""
                                            newImpUrl = ""
                                            newImpSecret = ""
                                            onStatus("Registered plugin \"$n\"")
                                            reloadAll()
                                        }
                                        .onFailure { onStatus("Register failed: ${it.message}") }
                                }
                            },
                        ) { Text("Register Plugin") }

                        importers.forEach { imp ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(imp.name, fontWeight = FontWeight.Medium)
                                    Text(imp.baseUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = {
                                    scope.launch {
                                        repository.deleteImporter(imp.id)
                                            .onSuccess {
                                                if (activeImporterId == imp.id) activeImporterId = ""
                                                reloadAll()
                                            }
                                            .onFailure { onStatus("Delete failed: ${it.message}") }
                                    }
                                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(84.dp))
        }
    }
}
