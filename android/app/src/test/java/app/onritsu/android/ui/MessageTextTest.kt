package app.onritsu.android.ui

import app.onritsu.android.data.SharedImport
import app.onritsu.android.data.UploadRow
import app.onritsu.android.data.UploadState
import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.ImportReportDto
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.MatchedDto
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
    fun playlistMessageCountsWhatWasNew() {
        assertEquals("Added 1 song to \"Mix\"", playlistAddMessage("Mix", asked = 1, added = 1))
        assertEquals("Added 3 songs to \"Mix\"", playlistAddMessage("Mix", asked = 3, added = 3))
        assertEquals("Added 1 of 3 songs to \"Mix\"", playlistAddMessage("Mix", asked = 3, added = 1))
        assertEquals("Already in \"Mix\"", playlistAddMessage("Mix", asked = 3, added = 0))
    }

    @Test
    fun playlistThatOnlyExistsOnThePhoneSaysSo() {
        assertEquals("Created on this phone only: Mix", playlistCreatedMessage("Mix", connected = true, onServer = false))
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
        assertEquals("Server unreachable", errorText(UnknownHostException("nas.local")))
        assertEquals("Server certificate not trusted", errorText(SSLHandshakeException("Trust anchor not found")))
        assertEquals("Disk full", errorText(IOException("disk full")))
        assertEquals("Unknown error", errorText(IOException()))
    }

    @Test
    fun passwordMessageCountsDeletedApiKeys() {
        assertEquals("Password changed", passwordChangedText(0))
        assertEquals("Password changed, 1 API key deleted", passwordChangedText(1))
        assertEquals("Password changed, 2 API keys deleted", passwordChangedText(2))
    }

    @Test
    fun shareMessageCountsImportedFiles() {
        fun message(imported: Int, known: Int, failed: Int) = sharedImportMessage(SharedImport(imported, known, failed))
        assertEquals("Imported 1 song", message(1, 0, 0))
        assertEquals("Imported 3 songs", message(3, 1, 0))
        assertEquals("Imported 2 of 3 songs", message(2, 1, 1))
        assertEquals("Import failed", message(0, 1, 3))
        assertEquals("Already in library", message(0, 2, 0))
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
        assertEquals("Uploading 4 / 12, 1 failed", transferLabel("Uploading", total = 12, done = 3, failed = 1))
    }

    @Test
    fun uploadTargetSkipsLibrariesThatCannotTakeFiles() {
        val libs = listOf(library("gone", available = false), library("readonly", canWrite = false), library("a"), library("b"))
        assertEquals("a", pickUploadTarget(libs, ""))
        assertEquals("b", pickUploadTarget(libs, "b"))
        assertEquals("a", pickUploadTarget(libs, "readonly"))
        assertEquals("", pickUploadTarget(libs.take(2), "gone"))
        assertEquals("0 songs / Private / Unavailable", libraryDetails(libs[0]))
        assertEquals("1 song / Shared", libraryDetails(libs[2].copy(isShared = true, trackCount = 1L)))
    }

    @Test
    fun theFolderOfALibraryIsLeftOutWhenTheServerKeepsItSecret() {
        val library = library("a").copy(rootPath = "/music", trackCount = 2L)
        assertEquals("/music\n2 songs / Private", libraryLines(library, isScanning = false))
        assertEquals("/music\nScanning", libraryLines(library, isScanning = true))
        assertEquals("2 songs / Private", libraryLines(library.copy(rootPath = ""), isScanning = false))
        assertEquals("Scanning", libraryLines(library.copy(rootPath = ""), isScanning = true))
    }

    @Test
    fun uploadRowsSayWhatHappened() {
        val row = UploadRow("key", "a.flac")
        assertEquals("Waiting", uploadStateText(row))
        assertEquals("Already in library", uploadStateText(row.copy(state = UploadState.DUPLICATE)))
        assertEquals("Failed", uploadStateText(row.copy(state = UploadState.FAILED)))
        assertEquals("Not readable as audio", uploadStateText(row.copy(state = UploadState.FAILED, error = "unreadable_audio")))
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
    fun warnsAboutPlainHttpOutsideTheOwnNetwork() {
        assertTrue(isUnencryptedUrl(" http://nas.local:8080 "))
        assertTrue(isUnencryptedUrl("http://localhost.example.com"))
        assertTrue(isUnencryptedUrl("http://172.32.0.1"))
        assertTrue(isUnencryptedUrl("http://10.example.com"))
        for (own in listOf("localhost:8080/", "127.0.0.1:8080", "192.168.1.5:6674", "10.0.0.7", "172.16.0.1", "100.64.0.9")) {
            assertFalse(own, isUnencryptedUrl("http://$own"))
        }
        assertFalse(isUnencryptedUrl("https://nas.local"))
    }

    @Test
    fun rejectsShortAndMistypedPasswords() {
        assertEquals("New password must be at least 8 characters", newPasswordError("1234567", "1234567"))
        assertEquals("New passwords do not match", newPasswordError("12345678", "12345679"))
        assertNull(newPasswordError("12345678", "12345678"))
    }

    @Test
    fun anImportSaysHowMuchOfItIsInTheLibrary() {
        assertEquals("Imported 2 playlists, 1 play, 190 songs missing", libraryImportMessage(ImportReportDto(2, MatchedDto(310, 500), MatchedDto(1, 1))))
        assertEquals("Imported 1 song", libraryImportMessage(ImportReportDto(0, MatchedDto(1, 1))))
        assertEquals("Imported 3 songs, 1 song missing", libraryImportMessage(ImportReportDto(0, MatchedDto(2, 3))))
    }
}
