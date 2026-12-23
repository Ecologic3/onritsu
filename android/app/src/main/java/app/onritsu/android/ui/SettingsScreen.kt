package app.onritsu.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.ServerStatusDto
import java.time.LocalDate

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    model: MainViewModel,
    darkTheme: Boolean,
    onThemeChange: (Boolean) -> Unit,
    onOpenImport: () -> Unit,
) {
    val prefs = model.repository.prefs
    var quality by remember(model.importedSettings) { mutableStateOf(prefs.streamQuality) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        SectionCard("Theme") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = darkTheme, onClick = { onThemeChange(true) }, label = { Text("Dark") })
                FilterChip(selected = !darkTheme, onClick = { onThemeChange(false) }, label = { Text("Light") })
            }
        }

        LocalMusicCard(model)

        SectionCard("Server") {
            if (model.serverConnected) {
                ConnectedServer(model, onOpenImport)
            } else {
                SignInForm(model)
            }
        }

        SectionCard("Mobile Stream Quality") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("original" to "Original", "high" to "192k Opus", "medium" to "128k Opus", "low" to "64k Opus").forEach { (k, label) ->
                    FilterChip(
                        selected = quality == k,
                        onClick = {
                            quality = k
                            prefs.streamQuality = k
                        },
                        label = { Text(label) },
                    )
                }
            }
        }

        BackupCard(model)
        DiscordCard(model)

        Spacer(Modifier.height(84.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalMusicCard(model: MainViewModel) {
    val context = LocalContext.current
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.addFolder(uri)
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        model.scanDevice(permissionGranted = it.values.all { granted -> granted })
    }

    SectionCard("Local Music") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !model.scanning,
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
                    if (granted) {
                        model.scanDevice(permissionGranted = true)
                    } else {
                        permissionLauncher.launch(permissions)
                    }
                },
            ) { Text(if (model.scanning) "Scanning..." else "Scan Device") }
            OutlinedButton(enabled = !model.scanning, onClick = { folderPicker.launch(null) }) { Text("Add Folder") }
        }
        model.localFolders.forEach { uri ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(folderLabel(uri), modifier = Modifier.weight(1f))
                IconButton(enabled = !model.scanning, onClick = { removing = uri }) {
                    Icon(Icons.Default.Close, contentDescription = "Remove ${folderLabel(uri)}")
                }
            }
        }
    }

    removing?.let { uri ->
        ConfirmDialog(
            title = "Remove Folder",
            text = folderLabel(uri),
            confirmLabel = "Remove",
            onConfirm = {
                removing = null
                model.removeFolder(uri)
            },
            onDismiss = { removing = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectedServer(model: MainViewModel, onOpenImport: () -> Unit) {
    val repository = model.repository
    val sessionExpired by repository.sessionExpired.collectAsStateWithLifecycle()
    var libraries by remember { mutableStateOf<List<LibraryRecordDto>>(emptyList()) }
    var status by remember { mutableStateOf<ServerStatusDto?>(null) }
    var showChangePassword by rememberSaveable { mutableStateOf(false) }
    var showDisconnect by rememberSaveable { mutableStateOf(false) }

    suspend fun reload() {
        repository.fetchServerLibraries().onSuccess { libraries = it }
        repository.fetchServerStatus().onSuccess { status = it }
    }

    LaunchedEffect(sessionExpired) {
        if (!sessionExpired) reload()
    }

    Text(
        "${repository.prefs.serverUrl} · ${repository.prefs.username} (${repository.prefs.userRole ?: "member"})",
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.bodySmall,
    )
    if (sessionExpired) {
        Text("Session expired", color = MaterialTheme.colorScheme.error)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (sessionExpired) {
            Button(onClick = { model.openReconnect() }) { Text("Reconnect") }
        } else {
            Button(onClick = {
                model.launch {
                    repository.syncFromServer()
                        .onSuccess {
                            model.show("Synced ${countOf(it, "track")}")
                            reload()
                        }
                        .onFailure { model.show("Sync failed: ${errorText(it)}") }
                }
            }) { Text("Sync Now") }
            OutlinedButton(onClick = onOpenImport) { Text("Import") }
            OutlinedButton(onClick = { showChangePassword = true }) { Text("Password") }
        }
        OutlinedButton(onClick = { showDisconnect = true }) { Text("Disconnect") }
    }
    status?.let { st ->
        Text(
            "Server v${st.version} · Loudness ${st.analyzedLoudness}/${st.totalTracks} · Waveforms ${st.analyzedWaveform}/${st.totalTracks}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (libraries.isNotEmpty()) {
        Text("Server Libraries", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        libraries.forEach { lib ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(libraryLabel(lib), fontWeight = FontWeight.Medium)
                    Text(
                        countOf(lib.trackCount.toInt(), "track"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (lib.canWrite) {
                    TextButton(onClick = {
                        model.launch {
                            repository.scanServerLibrary(lib.id)
                                .onSuccess { rep ->
                                    model.show("Scanned ${lib.name}: +${rep.added} ~${rep.updated} -${rep.removed}")
                                }
                                .onFailure { model.show("Scan failed: ${errorText(it)}") }
                            reload()
                        }
                    }) { Text("Rescan") }
                }
            }
        }
    }

    if (showChangePassword) {
        ChangePasswordDialog(model, onDismiss = { showChangePassword = false })
    }
    if (showDisconnect) {
        DisconnectDialog(model, onDismiss = { showDisconnect = false })
    }
}

@Composable
private fun DisconnectDialog(model: MainViewModel, onDismiss: () -> Unit) {
    val offline by model.offlineTracks.collectAsStateWithLifecycle()
    val downloads = remember(offline) {
        offline.orEmpty().count { it.remoteId != null && !it.offlinePath.isNullOrBlank() }
    }
    fun choose(keepDownloads: Boolean) {
        onDismiss()
        model.disconnect(keepDownloads)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Disconnect") },
        text = { Text(countOf(downloads, "download")) },
        confirmButton = {
            if (downloads > 0) {
                TextButton(onClick = { choose(keepDownloads = true) }) { Text("Keep Downloads") }
                TextButton(onClick = { choose(keepDownloads = false) }) {
                    Text("Delete Downloads", color = MaterialTheme.colorScheme.error)
                }
            } else {
                TextButton(enabled = offline != null, onClick = { choose(keepDownloads = false) }) {
                    Text("Disconnect", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun ChangePasswordDialog(model: MainViewModel, onDismiss: () -> Unit) {
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change Password") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PasswordField(current, { current = it }, "Current password")
                PasswordField(next, { next = it; error = null }, "New password")
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = current.isNotEmpty() && next.isNotEmpty(),
                onClick = {
                    error = newPasswordError(next)
                    if (error == null) {
                        onDismiss()
                        model.launch {
                            model.repository.changePassword(current, next)
                                .onSuccess { model.show("Password updated") }
                                .onFailure { model.show("Password not changed: ${errorText(it)}") }
                        }
                    }
                },
            ) { Text("Update") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Password prompt for an expired session. Server, user and downloads stay as they are. */
@Composable
fun ReconnectDialog(model: MainViewModel) {
    val prefs = model.repository.prefs
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { model.closeReconnect() },
        title = { Text("Reconnect") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "${prefs.username.orEmpty()} · ${prefs.serverUrl}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PasswordField(password, { password = it }, "Password", enabled = !model.authBusy)
                model.reconnectError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = password.isNotEmpty() && !model.authBusy,
                onClick = { model.reconnect(password) },
            ) { Text(if (model.authBusy) "Connecting..." else "Reconnect") }
        },
        dismissButton = {
            TextButton(onClick = { model.closeReconnect() }) { Text("Cancel") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SignInForm(model: MainViewModel) {
    val prefs = model.repository.prefs
    var serverUrl by rememberSaveable(model.importedSettings) { mutableStateOf(prefs.serverUrl) }
    var username by rememberSaveable(model.importedSettings) { mutableStateOf(prefs.username.orEmpty()) }
    var inviteCode by rememberSaveable { mutableStateOf("") }
    var registerMode by rememberSaveable { mutableStateOf(false) }
    // Not saveable: a password must not end up in the saved instance state.
    var password by remember { mutableStateOf("") }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !registerMode, onClick = { registerMode = false }, label = { Text("Sign In") })
        FilterChip(selected = registerMode, onClick = { registerMode = true }, label = { Text("Invite Register") })
    }
    OutlinedTextField(
        value = serverUrl,
        onValueChange = { serverUrl = it },
        label = { Text("Server URL") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
    if (isUnencryptedUrl(serverUrl)) {
        Text(
            "Plain HTTP connection",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (registerMode) {
        OutlinedTextField(
            value = inviteCode,
            onValueChange = { inviteCode = it },
            label = { Text("Invite Code") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    OutlinedTextField(
        value = username,
        onValueChange = { username = it },
        label = { Text("Username") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    PasswordField(password, { password = it }, "Password")
    Button(
        enabled = !model.authBusy && serverUrl.isNotBlank() && username.isNotBlank() && password.isNotEmpty() &&
            (!registerMode || inviteCode.isNotBlank()),
        onClick = {
            if (registerMode) {
                model.register(serverUrl, inviteCode, username, password)
            } else {
                model.signIn(serverUrl, username, password)
            }
        },
    ) {
        Text(
            when {
                model.authBusy -> "Connecting..."
                registerMode -> "Register & Sync"
                else -> "Connect & Sync"
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupCard(model: MainViewModel) {
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) model.exportData(uri)
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importData(uri)
    }
    SectionCard("Backup") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { exporter.launch("onritsu-backup-${LocalDate.now()}.json") }) { Text("Export") }
            // Some file managers report a .json file under a generic type.
            OutlinedButton(onClick = {
                importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            }) { Text("Import") }
        }
    }
}

@Composable
private fun DiscordCard(model: MainViewModel) {
    val prefs = model.repository.prefs
    var enabled by remember(model.importedSettings) { mutableStateOf(prefs.discordRpcEnabled) }
    var covers by remember(model.importedSettings) { mutableStateOf(prefs.discordCovers) }
    var appId by remember(model.importedSettings) { mutableStateOf(prefs.discordAppId) }
    SectionCard(null) {
        SwitchRow(
            label = "Discord Rich Presence",
            fontWeight = FontWeight.SemiBold,
            checked = enabled,
            onCheckedChange = {
                enabled = it
                prefs.discordRpcEnabled = it
                model.playback.onDiscordRpcSettingsChanged()
            },
        )
        SwitchRow(
            label = "Covers from MusicBrainz",
            checked = covers,
            enabled = enabled,
            onCheckedChange = {
                covers = it
                prefs.discordCovers = it
                model.playback.onDiscordRpcSettingsChanged()
            },
        )
        OutlinedTextField(
            value = appId,
            onValueChange = {
                appId = it.filter(Char::isDigit)
                prefs.discordAppId = appId
                model.playback.onDiscordRpcSettingsChanged()
            },
            label = { Text("Discord Application ID") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
