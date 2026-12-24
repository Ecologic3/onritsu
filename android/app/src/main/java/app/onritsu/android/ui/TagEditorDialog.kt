package app.onritsu.android.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
    AppDialog(
        title = "Edit tags",
        onDismiss = { model.closeTagEditor() },
        actions = {
            TextAction("Cancel", onClick = { model.closeTagEditor() }, color = colors.muted)
            TextAction(if (editor.busy) "Saving" else "Save", onClick = { model.saveTags() }, enabled = editable)
        },
    ) {
        editor.error?.let { ErrorText(it) }
        LineField(form.title, { model.updateTagForm(form.copy(title = it)) }, "Title", enabled = editable, isError = editor.error != null && form.title.isBlank())
        LineField(form.artist, { model.updateTagForm(form.copy(artist = it)) }, "Artist", enabled = editable, isError = editor.error != null && form.artist.isBlank())
        LineField(form.album, { model.updateTagForm(form.copy(album = it)) }, "Album", enabled = editable)
        LineField(form.albumArtist, { model.updateTagForm(form.copy(albumArtist = it)) }, "Album artist", enabled = editable)
        LineField(form.genre, { model.updateTagForm(form.copy(genre = it)) }, "Genre", enabled = editable)
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            NumberField(form.year, "Year", editable, Modifier.weight(1f)) { model.updateTagForm(form.copy(year = it)) }
            NumberField(form.trackNumber, "Track", editable, Modifier.weight(1f)) { model.updateTagForm(form.copy(trackNumber = it)) }
            NumberField(form.discNumber, "Disc", editable, Modifier.weight(1f), onDone = { model.saveTags() }) { model.updateTagForm(form.copy(discNumber = it)) }
        }
        if (editor.target == TagEditTarget.SERVER) {
            Column {
                SettingRow(
                    label = "Cover",
                    value = if (editor.cover != null) "Selected" else "Choose file",
                    onClick = { coverPicker.launch("image/*") },
                    enabled = editable,
                    sides = 0.dp,
                )
                if (editor.track.hasCover) {
                    SwitchRow(
                        label = "Remove cover",
                        checked = editor.clearCover,
                        enabled = editable,
                        onCheckedChange = { model.setClearCover(it) },
                        sides = 0.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun NumberField(
    value: String,
    label: String,
    enabled: Boolean,
    modifier: Modifier,
    onDone: (() -> Unit)? = null,
    onValueChange: (String) -> Unit,
) {
    LineField(value, { onValueChange(TagForm.digits(it)) }, label, modifier, enabled = enabled, keyboardType = KeyboardType.Number, onDone = onDone)
}
