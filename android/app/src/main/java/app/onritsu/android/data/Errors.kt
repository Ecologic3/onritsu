package app.onritsu.android.data

import android.database.sqlite.SQLiteFullException
import app.onritsu.android.data.api.ApiHttpException
import kotlinx.coroutines.CancellationException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Failure whose message is meant for the user. */
class UserMessageException(message: String) : Exception(message)

class StorageFullException : IOException("Not enough storage")

class WaitingForWifiException : Exception("Waiting for Wi-Fi")

/** Like [runCatching], but lets coroutine cancellation through. */
inline fun <T> resultOf(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

/** Android and the tag library say it in their own words. */
private fun Throwable.isStorageFull() = generateSequence(this) { it.cause }.take(8)
    .any { "No space left on device" in it.message.orEmpty() || it is SQLiteFullException }

/** True when trying the same request again later can succeed. */
fun Throwable.isTransient(): Boolean = when (this) {
    is ApiHttpException -> statusCode == 401 || statusCode == 408 || statusCode == 429 || statusCode >= 500
    is StorageFullException, is FileNotFoundException -> false
    is IOException -> true
    else -> false
}

/** The same list as errors.json of the web app. */
internal val ERROR_TEXTS = mapOf(
    "account_disabled" to "Account disabled",
    "admin_required" to "Not allowed",
    "audio_file_missing" to "File is missing",
    "audio_file_read_only" to "File is read-only",
    "bad_response" to "Unexpected server response",
    "cannot_write_to_library" to "No write access to this library",
    "cover_not_supported_for_format" to "Cover image not supported",
    "cover_too_large" to "Cover image too large",
    "file_changed" to "File has changed, try again",
    "file_delete_failed" to "Could not be deleted",
    "forbidden" to "Not allowed",
    "foreign_origin" to "Not allowed from this address",
    "fragmented_mp4" to "Tags of this file cannot be edited",
    "import_stopped" to "Importer stopped",
    "importer_jobs_failed" to "Importer unreachable",
    "importer_search_failed" to "Importer unreachable",
    "importer_trigger_failed" to "Importer unreachable",
    "insufficient_scope" to "Not allowed for this API key",
    "internal_error" to "Server error",
    "invalid_cover_base64" to "Cover image not supported",
    "invalid_cover_image" to "Cover image not supported",
    "invalid_credentials" to "Wrong username or password",
    "invalid_current_password" to "Wrong current password",
    "invalid_invite" to "Invalid invite code",
    "invalid_year" to "Year must be from 1000 to 9999",
    "invite_expired_or_used" to "Invalid invite code",
    "library_unavailable" to "Library folder unavailable",
    "mdta_tags" to "Tags of this file cannot be edited",
    "network_error" to "Server unreachable",
    "no_valid_audio" to "No readable audio files",
    "not_found" to "Not found",
    "payload_too_large" to "Too large",
    "setup_only_on_server" to "Create the first account on the server",
    "tag_write_failed" to "Could not be saved",
    "tags_not_supported_for_format" to "Tags of this file cannot be edited",
    "tags_not_writable" to "Tags of this file cannot be edited",
    "too_large" to "Too large",
    "too_many_attempts" to "Too many attempts",
    "unauthorized" to "Session expired",
    "unreadable_audio" to "Not readable as audio",
    "unsupported_cover_format" to "Cover image not supported",
    "unsupported_format" to "Unsupported format",
    "upload_write_failed" to "Not enough storage or no write access",
    "username_taken" to "Username taken",
    "write_failed" to "Could not be saved",
)

/** The code of an answer that names none. */
private val STATUS_CODES = mapOf(
    401 to "unauthorized",
    403 to "forbidden",
    404 to "not_found",
    413 to "payload_too_large",
    429 to "too_many_attempts",
)

private val ERROR_CODE = Regex("[a-z0-9_]+")

/** Turns an error code of the server into words. Other text stays as it is. */
fun serverErrorText(code: String): String =
    ERROR_TEXTS[code]
        ?: (if (ERROR_CODE.matches(code)) code.replace('_', ' ') else code).replaceFirstChar { it.uppercase() }

/** The server was not reached, or the connection to it was lost. */
fun Throwable.isNetworkFailure(): Boolean =
    this is UnknownHostException || this is SocketException || this is InterruptedIOException

/** How long the server refuses more attempts to sign in. */
fun Throwable.retryAfterSecs(): Long? =
    (this as? ApiHttpException)?.let { Regex(""""retry_after_secs":\s*(\d+)""").find(it.body) }?.groupValues?.get(1)?.toLongOrNull()

fun Throwable.readableMessage(): String = when {
    this is ApiHttpException -> {
        val text = message.orEmpty()
        val code = if (text.isBlank() || text.startsWith("HTTP $statusCode")) STATUS_CODES[statusCode] else null
        serverErrorText(code ?: text.ifBlank { "HTTP $statusCode" })
    }
    isNetworkFailure() -> serverErrorText("network_error")
    isStorageFull() -> StorageFullException().message!!
    this is SSLException -> "Secure connection failed"
    this is FileNotFoundException -> "File not found"
    this is SecurityException -> "No access to this file"
    else -> message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName
}
