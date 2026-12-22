package app.onritsu.android.ui

import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.onritsu.android.data.db.TrackEntity

@Composable
fun TagEditorDialog(
    track: TrackEntity,
    onDismiss: () -> Unit,
    onSave: (
        title: String,
        artist: String,
        album: String?,
        year: Int?,
        genre: String?,
        coverBase64: String?,
        coverMime: String?,
        clearCover: Boolean,
    ) -> Unit,
) {
    val context = LocalContext.current
    var title by remember(track.id) { mutableStateOf(track.title) }
    var artist by remember(track.id) { mutableStateOf(track.artist) }
    var album by remember(track.id) { mutableStateOf(track.album.orEmpty()) }
    var year by remember(track.id) { mutableStateOf(track.year?.toString().orEmpty()) }
    var genre by remember(track.id) { mutableStateOf(track.genre.orEmpty()) }
    var coverBase64 by remember(track.id) { mutableStateOf<String?>(null) }
    var coverMime by remember(track.id) { mutableStateOf<String?>(null) }
    var clearCover by remember(track.id) { mutableStateOf(false) }
    var validationError by remember(track.id) { mutableStateOf<String?>(null) }

    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Could not read selected image")
            if (bytes.size > 4 * 1024 * 1024) {
                validationError = "Cover image must be under 4 MB."
                return@rememberLauncherForActivityResult
            }
            coverMime = context.contentResolver.getType(uri) ?: "image/jpeg"
            coverBase64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            clearCover = false
            validationError = null
        }.onFailure {
            validationError = it.message ?: "Failed loading cover image"
        }
    }

    val targetCaption = if (track.remoteId != null) {
        "Saves directly to the audio file on your Onritsu server."
    } else if (!track.offlinePath.isNullOrBlank()) {
        "Writes tags directly into the local audio file."
    } else {
        "Direct tag writing requires a server track or imported local file."
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit Track Tags") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = targetCaption,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (validationError != null) {
                    Text(
                        text = validationError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = {
                        title = it
                        validationError = null
                    },
                    label = { Text("Title") },
                    isError = validationError != null && title.isBlank(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = artist,
                    onValueChange = {
                        artist = it
                        validationError = null
                    },
                    label = { Text("Artist") },
                    isError = validationError != null && artist.isBlank(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = album,
                    onValueChange = { album = it },
                    label = { Text("Album") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = year,
                    onValueChange = { year = it.filter(Char::isDigit).take(4) },
                    label = { Text("Year") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = genre,
                    onValueChange = { genre = it },
                    label = { Text("Genre") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (track.remoteId != null) {
                    OutlinedButton(
                        onClick = { coverPicker.launch("image/*") },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (coverBase64 != null) "Cover Selected (Tap to Change)" else "Replace Cover Art")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = clearCover,
                            onCheckedChange = {
                                clearCover = it
                                if (it) {
                                    coverBase64 = null
                                    coverMime = null
                                }
                            },
                        )
                        Text("Remove embedded cover", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (title.isBlank() || artist.isBlank()) {
                        validationError = "Title and Artist are required."
                    } else {
                        onSave(
                            title.trim(),
                            artist.trim(),
                            album.trim().ifEmpty { null },
                            year.toIntOrNull(),
                            genre.trim().ifEmpty { null },
                            coverBase64,
                            coverMime,
                            clearCover,
                        )
                    }
                },
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
