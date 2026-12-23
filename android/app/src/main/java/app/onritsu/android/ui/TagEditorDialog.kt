package app.onritsu.android.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
fun TagEditorDialog(model: MainViewModel, editor: TagEditorState) {
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) model.pickCover(uri)
    }
    val consentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        model.onConsentResult(granted = result.resultCode == Activity.RESULT_OK)
    }
    val consent = model.consentRequest
    LaunchedEffect(consent) {
        if (consent != null) {
            model.consentLaunched()
            consentLauncher.launch(IntentSenderRequest.Builder(consent).build())
        }
    }

    val form = editor.form
    val editable = !editor.busy
    AlertDialog(
        onDismissRequest = { model.closeTagEditor() },
        title = { Text("Edit Tags") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (editor.error != null) {
                    Text(
                        text = editor.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                TagField("Title", form.title, editable, isError = editor.error != null && form.title.isBlank()) {
                    model.updateTagForm(form.copy(title = it))
                }
                TagField("Artist", form.artist, editable, isError = editor.error != null && form.artist.isBlank()) {
                    model.updateTagForm(form.copy(artist = it))
                }
                TagField("Album Artist", form.albumArtist, editable) { model.updateTagForm(form.copy(albumArtist = it)) }
                TagField("Album", form.album, editable) { model.updateTagForm(form.copy(album = it)) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TagField("Track", form.trackNumber, editable, Modifier.weight(1f), number = true) {
                        model.updateTagForm(form.copy(trackNumber = TagForm.digits(it)))
                    }
                    TagField("Disc", form.discNumber, editable, Modifier.weight(1f), number = true) {
                        model.updateTagForm(form.copy(discNumber = TagForm.digits(it)))
                    }
                }
                TagField("Year", form.year, editable, number = true) {
                    model.updateTagForm(form.copy(year = TagForm.digits(it)))
                }
                TagField("Genre", form.genre, editable) { model.updateTagForm(form.copy(genre = it)) }
                if (editor.target == TagEditTarget.SERVER) {
                    OutlinedButton(
                        onClick = { coverPicker.launch("image/*") },
                        enabled = editable,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (editor.cover != null) "Cover Selected" else "Replace Cover")
                    }
                    if (editor.track.hasCover) {
                        SwitchRow(
                            label = "Remove Cover",
                            checked = editor.clearCover,
                            enabled = editable,
                            onCheckedChange = { model.setClearCover(it) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { model.saveTags() }, enabled = editable) {
                Text(if (editor.busy) "Saving..." else "Save")
            }
        },
        dismissButton = {
            TextButton(onClick = { model.closeTagEditor() }) { Text("Cancel") }
        },
    )
}

@Composable
private fun TagField(
    label: String,
    value: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    number: Boolean = false,
    isError: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        isError = isError,
        enabled = enabled,
        singleLine = true,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        modifier = modifier.fillMaxWidth(),
    )
}
