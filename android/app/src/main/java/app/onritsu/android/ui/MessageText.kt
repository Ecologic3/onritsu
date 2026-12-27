package app.onritsu.android.ui

import app.onritsu.android.data.SharedImport
import app.onritsu.android.data.UploadRow
import app.onritsu.android.data.UploadState
import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.ImportM3u8ResponseDto
import app.onritsu.android.data.api.ImportReportDto
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.ScanReportDto
import app.onritsu.android.data.isNetworkFailure
import app.onritsu.android.data.hostOf
import app.onritsu.android.data.isPrivateAddress
import app.onritsu.android.data.readableMessage
import app.onritsu.android.data.serverErrorText
import java.net.URLDecoder
import javax.net.ssl.SSLException

fun countOf(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${noun}s"

/** Turns server error codes and network exceptions into one short line. */
fun errorText(error: Throwable): String = when {
    error is ApiHttpException || error.isNetworkFailure() -> error.readableMessage()
    error is SSLException -> "Server certificate not trusted"
    else -> error.message?.takeIf { it.isNotBlank() }?.let { errorCodeText(it) } ?: "Unknown error"
}

fun errorCodeText(code: String): String = serverErrorText(code)

/** [asked] songs were chosen, [added] of them were not in the playlist yet. */
fun playlistAddMessage(playlistName: String, asked: Int, added: Int): String = when (added) {
    0 -> "Already in \"$playlistName\""
    asked -> "Added ${countOf(asked, "song")} to \"$playlistName\""
    else -> "Added $added of ${countOf(asked, "song")} to \"$playlistName\""
}

/** [onServer] is false when the server refused the playlist, not when it is only waiting to be sent. */
fun playlistCreatedMessage(name: String, connected: Boolean, onServer: Boolean): String? =
    if (connected && !onServer) "Created on this phone only: $name" else null

fun sharedImportMessage(result: SharedImport): String = when {
    result.imported > 0 && result.failed > 0 -> "Imported ${result.imported} of ${countOf(result.imported + result.failed, "song")}"
    result.imported > 0 -> "Imported ${countOf(result.imported, "song")}"
    result.failed > 0 -> "Import failed"
    else -> "Already in library"
}

fun deviceScanMessage(songs: Int, permissionGranted: Boolean): String {
    val scanned = "Scanned ${countOf(songs, "song")}"
    return if (permissionGranted) scanned else "Audio permission denied. $scanned"
}

fun m3u8ImportMessage(result: ImportM3u8ResponseDto): String =
    "Imported ${result.matched} of ${countOf(result.matched + result.unmatched, "song")}"

/** For example "Imported 2 playlists, 5000 plays, 190 songs missing". */
fun libraryImportMessage(result: ImportReportDto): String {
    val missing = result.songs.total - result.songs.matched
    val imported = listOfNotNull(
        result.playlists.takeIf { it > 0 }?.let { countOf(it, "playlist") },
        result.plays.total.takeIf { it > 0 }?.let { countOf(it, "play") },
    ).ifEmpty { listOf(countOf(result.songs.total, "song")) }
    val open = if (missing > 0) listOf("${countOf(missing, "song")} missing") else emptyList()
    return "Imported ${(imported + open).joinToString()}"
}

fun passwordChangedText(deletedApiKeys: Int): String =
    if (deletedApiKeys > 0) "Password changed, ${countOf(deletedApiKeys, "API key")} deleted" else "Password changed"

/** What the row of a file says on the right. */
fun uploadStateText(row: UploadRow): String = when (row.state) {
    UploadState.WAITING -> "Waiting"
    UploadState.UPLOADING -> "Uploading"
    UploadState.ADDED -> "Added"
    UploadState.DUPLICATE -> "Already in library"
    UploadState.CANCELLED -> "Cancelled"
    UploadState.FAILED -> row.error?.let { errorCodeText(it) } ?: "Failed"
}

fun transferLabel(verb: String, total: Int, done: Int, failed: Int): String {
    val progress = "$verb ${done + failed} / $total"
    return if (failed > 0) "$progress, $failed failed" else progress
}

/** The folder is only known to people who manage the server. */
fun libraryLines(library: LibraryRecordDto, isScanning: Boolean): String =
    listOf(library.rootPath, if (isScanning) "Scanning" else libraryDetails(library)).filter { it.isNotEmpty() }.joinToString("\n")

/** For example "42 songs / Shared". */
fun libraryDetails(library: LibraryRecordDto): String = listOfNotNull(
    countOf(library.trackCount.toInt(), "song"),
    if (library.isShared) "Shared" else "Private",
    "Unavailable".takeIf { !library.available },
).joinToString(" / ")

fun libraryScanMessage(report: ScanReportDto): String = listOfNotNull(
    "${report.added} added",
    "${report.updated} updated",
    "${report.removed} removed",
    "${report.moved} moved".takeIf { report.moved > 0 },
    "${report.restored} restored".takeIf { report.restored > 0 },
    countOf(report.errors, "error").takeIf { report.errors > 0 },
).joinToString(", ")

fun acceptsUploads(library: LibraryRecordDto): Boolean = library.available && library.canWrite

/** Keeps the chosen library while it accepts files, else the first one that does. */
fun pickUploadTarget(libraries: List<LibraryRecordDto>, currentId: String): String {
    val usable = libraries.filter { acceptsUploads(it) }
    return (usable.firstOrNull { it.id == currentId } ?: usable.firstOrNull())?.id.orEmpty()
}

fun isUnencryptedUrl(serverUrl: String): Boolean {
    val url = serverUrl.trim().lowercase()
    return url.startsWith("http://") && hostOf(url) != "localhost" && !isPrivateAddress(url)
}

fun newPasswordError(password: String, repeated: String): String? = when {
    password.length < 8 -> "New password must be at least 8 characters"
    password != repeated -> "New passwords do not match"
    else -> null
}

/** Readable path of a document tree URI, for example "Music/FLAC" or "1A2B-3C4D/Music". */
fun folderLabel(treeUri: String): String {
    val raw = treeUri.substringAfter("/tree/", "").substringBefore('/')
    if (raw.isEmpty()) return treeUri
    val decoded = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
    val volume = decoded.substringBefore(':', "")
    val path = decoded.substringAfter(':').trim('/')
    return when {
        volume.isEmpty() -> path
        volume == "primary" -> path.ifEmpty { "Internal storage" }
        path.isEmpty() -> volume
        else -> "$volume/$path"
    }
}

/** A share is handled on first launch only: not after rotation, and not when reopened from Recents. */
fun shouldHandleLaunchIntent(restored: Boolean, launchedFromHistory: Boolean): Boolean =
    !restored && !launchedFromHistory
