package app.onritsu.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun Dialogs(shell: Shell) {
    val model = shell.model
    val dismiss = { model.dialog = null }
    when (val open = model.dialog) {
        null -> Unit
        is OpenDialog.PickPlaylist -> PlaylistPicker(shell, open, dismiss)
        OpenDialog.NewPlaylist -> NameDialog("New playlist", "Create", dismiss) { name ->
            model.createPlaylist(name, emptyList()) { shell.open(Page.Playlist(it.id)) }
        }
        is OpenDialog.SaveQueue -> NameDialog("Save queue as playlist", "Save", dismiss) { name ->
            model.createPlaylist(name, open.tracks) { model.show("Saved \"${it.name}\"") }
        }
        is OpenDialog.RenamePlaylist -> NameDialog("Rename playlist", "Rename", dismiss, open.playlist.name) { name ->
            model.renamePlaylist(open.playlist, name)
        }
        is OpenDialog.DeletePlaylist -> ConfirmDialog("Delete \"${open.playlist.name}\"?", "Delete", dismiss) {
            model.deletePlaylist(open.playlist)
        }
        is OpenDialog.ImportPlaylist -> NameDialog("Import playlist", "Import", dismiss, open.name) { name ->
            model.importPlaylist(name, open.content) { shell.open(Page.Playlist(it)) }
        }
        is OpenDialog.RemoveFolder -> ConfirmDialog("Remove \"${folderLabel(open.uri)}\"?", "Remove", dismiss) {
            model.removeFolder(open.uri)
        }
        OpenDialog.Subfolder -> NameDialog("Subfolder", "Save", dismiss, model.finder.subfolder, canBeEmpty = true) { name ->
            model.finder.subfolder = name
        }
        is OpenDialog.Update -> AppDialog(
            title = "Update to v${open.version}?",
            onDismiss = dismiss,
            actions = {
                TextAction("Later", dismiss, color = colors.muted)
                TextAction("Update", onClick = {
                    dismiss()
                    model.update()
                })
            },
        )
        is OpenDialog.RemoveImporter -> ConfirmDialog("Remove \"${open.importer.name}\"?", "Remove", dismiss) {
            model.removeImporter(open.importer)
        }
        OpenDialog.AddImporter -> AddImporterDialog(model, dismiss)
        OpenDialog.ChangePassword -> ChangePasswordDialog(model, dismiss)
        OpenDialog.SignOut -> SignOutDialog(model, dismiss)
    }
    model.tagEditor?.let { TagEditorDialog(model, it) }
    if (model.showReconnect) ReconnectDialog(model)
}

@Composable
private fun NameDialog(
    title: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    initial: String = "",
    canBeEmpty: Boolean = false,
    onConfirm: (String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    val isComplete = canBeEmpty || name.isNotBlank()
    fun submit() {
        if (!isComplete) return
        onDismiss()
        onConfirm(name.trim())
    }
    AppDialog(
        title = title,
        onDismiss = onDismiss,
        actions = {
            TextAction("Cancel", onDismiss, color = colors.muted)
            TextAction(confirmLabel, onClick = ::submit, enabled = isComplete)
        },
    ) {
        LineField(name, { name = it }, "Name", Modifier.focusAtStart(), onDone = ::submit)
    }
}

@Composable
private fun PlaylistPicker(shell: Shell, picked: OpenDialog.PickPlaylist, onDismiss: () -> Unit) {
    val model = shell.model
    var isNaming by rememberSaveable { mutableStateOf(false) }
    val sizes by model.playlistSizes.collectAsStateWithLifecycle()
    AppDialog(
        title = "Add to playlist",
        onDismiss = onDismiss,
        actions = { TextAction("Cancel", onDismiss, color = colors.muted) },
        sides = 0.dp,
    ) {
        Column {
            shell.playlists.orEmpty().forEach { playlist ->
                PickerRow(Glyph.LIST, playlist.name, sizes?.let { "${it[playlist.id] ?: 0}" }.orEmpty()) {
                    onDismiss()
                    model.addToPlaylist(playlist, picked)
                }
            }
            PickerRow(Glyph.PLUS, "New playlist") { isNaming = true }
        }
    }
    if (isNaming) {
        NameDialog("New playlist", "Create", onDismiss = { isNaming = false }) { name ->
            onDismiss()
            model.createPlaylist(name, picked.tracks) { created ->
                val songs = picked.tracks.distinctBy { it.id }.size
                model.show(playlistAddMessage(created.name, songs, songs))
                model.endSelection(picked)
            }
        }
    }
}

@Composable
private fun PickerRow(glyph: Glyph, label: String, count: String = "", onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GlyphIcon(glyph, size = 19.dp)
        Line(label, Modifier.weight(1f))
        Line(count, color = colors.muted, digits = true)
    }
}

@Composable
private fun AddImporterDialog(model: MainViewModel, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    // Not saveable: a secret must not end up in the saved instance state.
    var secret by remember { mutableStateOf("") }
    val isComplete = name.isNotBlank() && url.isNotBlank()
    fun submit() {
        if (isComplete) model.addImporter(name.trim(), url.trim(), secret.trim().ifEmpty { null })
    }
    AppDialog(
        title = "Add importer",
        onDismiss = onDismiss,
        actions = {
            TextAction("Cancel", onDismiss, color = colors.muted)
            TextAction("Add", ::submit, enabled = isComplete && !model.dialogBusy)
        },
    ) {
        model.dialogError?.let { ErrorText(it) }
        LineField(name, { name = it }, "Name")
        LineField(url, { url = it }, "Address", keyboardType = KeyboardType.Uri)
        PasswordField(secret, { secret = it }, "Secret (optional)", onDone = ::submit)
    }
}

@Composable
private fun ChangePasswordDialog(model: MainViewModel, onDismiss: () -> Unit) {
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val isComplete = current.isNotEmpty() && next.isNotEmpty() && repeated.isNotEmpty()
    fun submit() {
        if (!isComplete) return
        error = newPasswordError(next, repeated)
        if (error == null) model.changePassword(current, next)
    }
    AppDialog(
        title = "Password",
        onDismiss = onDismiss,
        actions = {
            TextAction("Cancel", onDismiss, color = colors.muted)
            TextAction("Change", ::submit, enabled = isComplete && !model.dialogBusy)
        },
    ) {
        (error ?: model.dialogError)?.let { ErrorText(it) }
        PasswordField(current, { current = it }, "Current password")
        PasswordField(next, { next = it; error = null }, "New password")
        PasswordField(repeated, { repeated = it; error = null }, "Repeat new password", onDone = ::submit)
    }
}

@Composable
private fun SignOutDialog(model: MainViewModel, onDismiss: () -> Unit) {
    val offline by model.offlineTracks.collectAsStateWithLifecycle()
    val kept = remember(offline) { offline.orEmpty().count { it.isKeptFromServer } }
    fun choose(keepDownloads: Boolean) {
        onDismiss()
        model.signOut(keepDownloads)
    }
    AppDialog(
        title = "Sign out",
        onDismiss = onDismiss,
        actions = {
            TextAction("Cancel", onDismiss, color = colors.muted)
            TextAction("Delete songs", onClick = { choose(keepDownloads = false) }, color = colors.danger)
            TextAction("Keep songs", onClick = { choose(keepDownloads = true) })
        },
    ) {
        Line("${countOf(kept, "song")} on this phone", maxLines = 2)
    }
}

/** Password prompt for an expired session. Server, user and downloads stay as they are. */
@Composable
private fun ReconnectDialog(model: MainViewModel) {
    val prefs = model.repository.prefs
    var password by remember { mutableStateOf("") }
    val canSubmit = password.isNotEmpty() && !model.authBusy
    AppDialog(
        title = "Reconnect",
        onDismiss = { model.closeReconnect() },
        actions = {
            TextAction("Cancel", onClick = { model.closeReconnect() }, color = colors.muted)
            TextAction(
                if (model.authBusy) "Connecting" else "Reconnect",
                enabled = canSubmit,
                onClick = { model.reconnect(password) },
            )
        },
    ) {
        model.reconnectError?.let { ErrorText(it) }
        Line("${prefs.username.orEmpty()} / ${prefs.serverUrl}", size = 13.sp, color = colors.muted, maxLines = 2)
        PasswordField(password, { password = it }, "Password", enabled = !model.authBusy, onDone = { if (canSubmit) model.reconnect(password) })
    }
}
