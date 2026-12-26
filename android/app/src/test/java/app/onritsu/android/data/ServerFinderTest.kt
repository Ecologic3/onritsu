package app.onritsu.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
