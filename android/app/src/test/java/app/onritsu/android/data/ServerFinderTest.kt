package app.onritsu.android.data

import app.onritsu.android.ui.isUnencryptedUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerFinderTest {
    private fun found(id: String?, url: String?) =
        foundServer("PC", mapOf("id" to id?.toByteArray(), "url" to url?.toByteArray()))

    @Test
    fun onlyCompleteAnnouncementsCount() {
        assertEquals(FoundServer("a", "PC", "http://192.168.1.5:6674"), found("a", "http://192.168.1.5:6674/"))
        assertEquals("https://music.example.com", found("a", "https://music.example.com")!!.url)
        for ((id, url) in listOf(null to "http://a", "" to "http://a", "a" to null, "a" to "ftp://a", "a" to "http://a/b", "a" to "javascript:x")) {
            assertNull("$id $url", found(id, url))
        }
    }

    @Test
    fun anAddressCannotOnlyLookLikeTheOwnNetwork() {
        for (own in listOf("http://192.168.1.5:6674", "http://10.0.0.1/", " http://172.16.0.1:80 ", "http://100.64.0.1", "http://127.0.0.1:6674")) {
            assertTrue(own, isPrivateAddress(own))
        }
        val foreign = listOf(
            "http://192.168.1.5:6674@example.com", "http://192.168.1.5@example.com:80", "http://a:b@192.168.1.5", "http://127.0.0.1:80%40example.com",
            "http://example.com/192.168.1.5", "http://example.com#192.168.1.5", "http://example.com?://192.168.1.5", "http://192.168.1.5.example.com", "http://[::1]:80@example.com",
        )
        for (url in foreign) {
            assertFalse(url, isPrivateAddress(url))
            assertTrue(url, isUnencryptedUrl(url))
        }
        for (url in listOf("http://192.168.1.5:6674@example.com", "http://192.168.1.5?@example.com", "http://192.168.1.5#@example.com", "http://192.168.1.5\\@example.com", "http://a:99999")) {
            assertNull(url, found("a", url))
        }
        assertTrue(isUnencryptedUrl("http://localhost@example.com"))
    }
}
