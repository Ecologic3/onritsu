package app.onritsu.android.data

import app.onritsu.android.data.api.ApiHttpException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ErrorsTest {
    @Test
    fun errorTextsAreTheSameAsOnTheWeb() {
        val web = Json.parseToJsonElement(File("../../web/src/lib/errors.json").readText()).jsonObject
        val newAccounts = setOf("invalid_invite", "invite_expired_or_used", "setup_only_on_server", "username_taken")
        assertEquals(web.mapValues { it.value.jsonPrimitive.content } - newAccounts, ERROR_TEXTS)
    }

    @Test
    fun otherCodesAreMadeReadable() {
        assertEquals("Playlist not found", serverErrorText("playlist_not_found"))
        assertEquals("Failed", serverErrorText("failed"))
        assertEquals("HTTP 502", serverErrorText("HTTP 502"))
        assertEquals("Already text", serverErrorText("Already text"))
        assertEquals("", serverErrorText(""))
    }

    @Test
    fun anAnswerWithoutACodeGoesByItsStatus() {
        assertEquals("Session expired", ApiHttpException(401, "HTTP 401").readableMessage())
        assertEquals("Too large", ApiHttpException(413, "HTTP 413: <html>").readableMessage())
        assertEquals("Wrong username or password", ApiHttpException(401, "invalid_credentials").readableMessage())
        assertEquals("HTTP 502", ApiHttpException(502, "").readableMessage())
    }

    @Test
    fun aFullStorageIsSaidInPlainWords() {
        val android = IOException("write failed", IOException("write failed: ENOSPC (No space left on device)"))
        val copying = IOException("write failed: ENOSPC (No space left on device)")
        val tagLibrary = IllegalStateException("No space left on device (os error 28)")
        for (failure in listOf(android, copying, tagLibrary)) {
            assertEquals("Not enough storage", failure.readableMessage())
        }
    }

    @Test
    fun networkFailuresSayThatTheServerIsUnreachable() {
        val failures = listOf(UnknownHostException("nas"), ConnectException(), SocketException("reset"), SocketTimeoutException("timeout"))
        failures.forEach { assertEquals("Server unreachable", it.readableMessage()) }
    }
}
