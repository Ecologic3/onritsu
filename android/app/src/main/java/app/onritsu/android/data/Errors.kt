package app.onritsu.android.data

import app.onritsu.android.data.api.ApiHttpException
import kotlinx.coroutines.CancellationException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Failure whose message is meant for the user. */
class UserMessageException(message: String) : Exception(message)

class StorageFullException : IOException("Not enough storage")

/** Like [runCatching], but lets coroutine cancellation through. */
inline fun <T> resultOf(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

/** True when trying the same request again later can succeed. */
fun Throwable.isTransient(): Boolean = when (this) {
    is ApiHttpException -> statusCode == 401 || statusCode == 408 || statusCode == 429 || statusCode >= 500
    is StorageFullException, is FileNotFoundException -> false
    is IOException -> true
    else -> false
}

/** Turns an error code of the server into words. Other text stays as it is. */
fun serverErrorText(code: String): String = when (code) {
    "library_unavailable" -> "Library folder is not available"
    "cannot_write_to_library" -> "No write access to this library"
    "too_large", "payload_too_large" -> "File is too large"
    "insufficient_scope" -> "Not allowed"
    "internal_error" -> "Server error"
    "no_valid_audio", "unreadable_audio" -> "Not a readable audio file"
    "unsupported_format" -> "Unsupported format"
    "write_failed" -> "Server could not save the file"
    "audio_file_read_only" -> "File is read-only on the server"
    "audio_file_missing" -> "File is missing on the server"
    "tags_not_supported_for_format" -> "This format cannot hold tags"
    else -> code
}

fun Throwable.readableMessage(): String = when (this) {
    is ApiHttpException -> {
        val code = message.orEmpty()
        val text = serverErrorText(code)
        when {
            text != code -> text
            statusCode == 401 -> "Session expired"
            statusCode == 403 -> "Not allowed"
            statusCode == 404 -> "Not found on the server"
            else -> code.ifBlank { "HTTP $statusCode" }
        }
    }
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> "Server not reachable"
    is SSLException -> "Secure connection failed"
    is InterruptedIOException -> "Server did not answer"
    is FileNotFoundException -> "File not found"
    is SecurityException -> "No access to this file"
    else -> message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName
}
