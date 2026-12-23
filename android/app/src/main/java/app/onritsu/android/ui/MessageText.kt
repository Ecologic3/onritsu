package app.onritsu.android.ui

import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.ImportM3u8ResponseDto
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.UploadResponseDto
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.UnknownHostException
import javax.net.ssl.SSLException

fun countOf(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${noun}s"

/** Turns server error codes and network exceptions into one short line. */
fun errorText(error: Throwable): String = when (error) {
    is UnknownHostException -> "Server not found"
    is ConnectException -> "Server not reachable"
    is SocketTimeoutException -> "Server timed out"
    is SSLException -> "Server certificate not trusted"
    is ApiHttpException -> errorCodeText(error.message.orEmpty()).ifBlank { "HTTP ${error.statusCode}" }
    else -> error.message?.takeIf { it.isNotBlank() }?.let { errorCodeText(it) } ?: "Unknown error"
}

fun errorCodeText(code: String): String = when (code) {
    "invalid_credentials" -> "Wrong username or password"
    "invalid_current_password" -> "Wrong current password"
    "too_many_attempts" -> "Too many attempts"
    "account_disabled" -> "Account disabled"
    "username_taken" -> "Username taken"
    "invalid_invite", "invite_expired_or_used" -> "Invite not valid"
    "library_unavailable" -> "Library folder unavailable"
    "cannot_write_to_library" -> "No write access to this library"
    "insufficient_scope" -> "Not allowed"
    "no_valid_audio" -> "No readable audio files"
    "unsupported_format" -> "Unsupported format"
    "unreadable_audio" -> "Not readable as audio"
    "write_failed" -> "Could not be saved"
    "too_large", "payload_too_large" -> "Too large"
    "invalid_cover_image", "invalid_cover_base64", "unsupported_cover_format" -> "Cover image not supported"
    "importer_unreachable" -> "Importer not reachable"
    "internal_error" -> "Server error"
    else -> if (ERROR_CODE.matches(code)) code.replace('_', ' ').replaceFirstChar { it.uppercase() } else code
}

private val ERROR_CODE = Regex("[a-z0-9]+(_[a-z0-9]+)+")

fun playlistAddMessage(playlistName: String, result: Result<Unit>): String =
    result.fold({ "Added to $playlistName" }, { "Not added to $playlistName: ${errorText(it)}" })

/** [onServer] is false when the server refused or was offline and the playlist exists on this phone only. */
fun playlistCreatedMessage(name: String, connected: Boolean, onServer: Boolean): String? =
    if (connected && !onServer) "Created on phone only: $name" else null

fun sharedImportMessage(imported: Int, total: Int): String = when {
    imported <= 0 -> "Import failed"
    imported < total -> "Imported $imported of ${countOf(total, "song")}"
    else -> "Imported ${countOf(imported, "song")}"
}

fun deviceScanMessage(tracks: Int, permissionGranted: Boolean): String {
    val scanned = "Scanned ${countOf(tracks, "track")}"
    return if (permissionGranted) scanned else "Audio permission denied. $scanned"
}

fun m3u8ImportMessage(result: ImportM3u8ResponseDto): String =
    "Imported \"${result.name}\": ${result.matched} matched, ${result.unmatched} unmatched"

/** Failed files with a readable reason; names the server listed without one come last. */
fun uploadFailures(result: UploadResponseDto): List<Pair<String, String?>> {
    val explained = result.failedDetails.map { it.name to errorCodeText(it.error) }
    val names = explained.map { it.first }.toSet()
    return explained + result.failed.filter { it !in names }.map { it to null }
}

fun uploadSummary(result: UploadResponseDto): String {
    val failed = uploadFailures(result).size
    return listOfNotNull(
        "${result.uploaded.size} uploaded",
        "${result.duplicates.size} already there".takeIf { result.duplicates.isNotEmpty() },
        "$failed failed".takeIf { failed > 0 },
    ).joinToString(" · ")
}

fun transferLabel(verb: String, total: Int, done: Int, failed: Int): String {
    val progress = "$verb ${done + failed} / $total"
    return if (failed > 0) "$progress · $failed failed" else progress
}

fun libraryLabel(library: LibraryRecordDto): String = when {
    !library.available -> "${library.name} · Unavailable"
    !library.canWrite -> "${library.name} · Read only"
    else -> library.name
}

fun acceptsUploads(library: LibraryRecordDto): Boolean = library.available && library.canWrite

/** Keeps the chosen library while it accepts files, else the first one that does. */
fun pickUploadTarget(libraries: List<LibraryRecordDto>, currentId: String): String {
    val usable = libraries.filter { acceptsUploads(it) }
    return (usable.firstOrNull { it.id == currentId } ?: usable.firstOrNull())?.id.orEmpty()
}

fun isUnencryptedUrl(serverUrl: String): Boolean {
    val url = serverUrl.trim().lowercase()
    if (!url.startsWith("http://")) return false
    val host = url.removePrefix("http://").substringBefore('/').substringBefore(':')
    return host != "127.0.0.1" && host != "localhost"
}

fun newPasswordError(password: String): String? =
    if (password.length < 8) "New password must be at least 8 characters" else null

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
