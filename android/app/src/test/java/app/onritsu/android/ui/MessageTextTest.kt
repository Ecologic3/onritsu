package app.onritsu.android.ui

import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.UploadResponseDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class MessageTextTest {
    private fun library(id: String, canWrite: Boolean = true, available: Boolean = true) =
        LibraryRecordDto(id = id, name = id, rootPath = "/music", canWrite = canWrite, available = available)

    @Test
    fun playlistMessageReflectsTheRealResult() {
        assertEquals("Added to Mix", playlistAddMessage("Mix", Result.success(Unit)))
        assertEquals(
            "Not added to Mix: Song is not on the server",
            playlistAddMessage("Mix", Result.failure(IllegalStateException("Song is not on the server"))),
        )
    }

    @Test
    fun playlistThatOnlyExistsOnThePhoneSaysSo() {
        assertEquals("Created on phone only: Mix", playlistCreatedMessage("Mix", connected = true, onServer = false))
        assertNull(playlistCreatedMessage("Mix", connected = true, onServer = true))
        assertNull(playlistCreatedMessage("Mix", connected = false, onServer = false))
    }

    @Test
    fun translatesServerCodesAndNetworkErrors() {
        assertEquals("Wrong current password", errorText(ApiHttpException(403, "invalid_current_password")))
        assertEquals("Library folder unavailable", errorText(ApiHttpException(409, "library_unavailable")))
        assertEquals("Playlist not found", errorText(ApiHttpException(404, "playlist_not_found")))
        assertEquals("HTTP 502", errorText(ApiHttpException(502, "HTTP 502")))
        assertEquals("HTTP 500", errorText(ApiHttpException(500, "")))
        assertEquals("Server not found", errorText(UnknownHostException("nas.local")))
        assertEquals("Server certificate not trusted", errorText(SSLHandshakeException("Trust anchor not found")))
        assertEquals("disk full", errorText(IOException("disk full")))
        assertEquals("Unknown error", errorText(IOException()))
    }

    @Test
    fun shareMessageCountsImportedFiles() {
        assertEquals("Imported 1 song", sharedImportMessage(1, 1))
        assertEquals("Imported 3 songs", sharedImportMessage(3, 3))
        assertEquals("Imported 2 of 3 songs", sharedImportMessage(2, 3))
        assertEquals("Import failed", sharedImportMessage(0, 3))
    }

    @Test
    fun shareIsHandledOncePerLaunch() {
        assertTrue(shouldHandleLaunchIntent(restored = false, launchedFromHistory = false))
        assertFalse(shouldHandleLaunchIntent(restored = true, launchedFromHistory = false))
        assertFalse(shouldHandleLaunchIntent(restored = false, launchedFromHistory = true))
    }

    @Test
    fun transferLabelShowsFailuresOnlyWhenThereAreSome() {
        assertEquals("Downloading 3 / 12", transferLabel("Downloading", total = 12, done = 3, failed = 0))
        assertEquals("Uploading 4 / 12 · 1 failed", transferLabel("Uploading", total = 12, done = 3, failed = 1))
    }

    @Test
    fun uploadTargetSkipsLibrariesThatCannotTakeFiles() {
        val libs = listOf(library("gone", available = false), library("readonly", canWrite = false), library("a"), library("b"))
        assertEquals("a", pickUploadTarget(libs, ""))
        assertEquals("b", pickUploadTarget(libs, "b"))
        assertEquals("a", pickUploadTarget(libs, "readonly"))
        assertEquals("", pickUploadTarget(libs.take(2), "gone"))
        assertEquals("gone · Unavailable", libraryLabel(libs[0]))
        assertEquals("readonly · Read only", libraryLabel(libs[1]))
        assertEquals("a", libraryLabel(libs[2]))
    }

    @Test
    fun uploadSummaryCountsDuplicatesAndFailures() {
        assertEquals("2 uploaded", uploadSummary(UploadResponseDto(uploaded = listOf("a.flac", "b.flac"))))
        val mixed = UploadResponseDto(uploaded = listOf("a.flac"), duplicates = listOf("b.flac"), failed = listOf("c.txt"))
        assertEquals("1 uploaded · 1 already there · 1 failed", uploadSummary(mixed))
        assertEquals(listOf("c.txt" to null), uploadFailures(mixed))
    }

    @Test
    fun folderLabelsAreReadable() {
        val base = "content://com.android.externalstorage.documents/tree/"
        assertEquals("Music/FLAC", folderLabel("${base}primary%3AMusic%2FFLAC"))
        assertEquals("Internal storage", folderLabel("${base}primary%3A"))
        assertEquals("1A2B-3C4D/Music", folderLabel("${base}1A2B-3C4D%3AMusic"))
        assertEquals("A+B", folderLabel("${base}primary%3AA+B"))
        assertEquals("file:///sdcard/Music", folderLabel("file:///sdcard/Music"))
    }

    @Test
    fun warnsAboutPlainHttpExceptOnThisDevice() {
        assertTrue(isUnencryptedUrl(" http://nas.local:8080 "))
        assertTrue(isUnencryptedUrl("http://localhost.example.com"))
        assertFalse(isUnencryptedUrl("http://localhost:8080/"))
        assertFalse(isUnencryptedUrl("https://nas.local"))
    }

    @Test
    fun rejectsShortPasswords() {
        assertEquals("New password must be at least 8 characters", newPasswordError("1234567"))
        assertNull(newPasswordError("12345678"))
    }
}
