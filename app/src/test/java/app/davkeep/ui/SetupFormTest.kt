package app.davkeep.ui

import app.davkeep.core.DavHeader
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The setup screen's rules about what was typed into the address: what becomes a URL, and where a
 * username and password typed into it end up. The address is stored as the base URL and written to
 * the log as evidence, so a password left in it would travel to both.
 */
class SetupFormTest {

    // ------------------------------------------------------------ normalizeBaseUrl

    @Test
    fun `an address without a scheme gets https`() {
        assertEquals("https://dav.example.com/", normalizeBaseUrl("dav.example.com").toString())
        assertEquals(
            "https://dav.example.com:8443/dav/",
            normalizeBaseUrl("dav.example.com:8443/dav/").toString(),
        )
    }

    @Test
    fun `surrounding spaces are not part of the address`() {
        assertEquals("https://dav.example.com/", normalizeBaseUrl("  https://dav.example.com  ").toString())
    }

    @Test
    fun `http is kept when it is typed`() {
        assertEquals("http", normalizeBaseUrl("http://dav.lan/")?.scheme)
    }

    @Test
    fun `a scheme nothing reaches a DAV server with is refused`() {
        assertNull(normalizeBaseUrl("ftp://dav.example.com/"))
        assertNull(normalizeBaseUrl("webcal://dav.example.com/"))
    }

    @Test
    fun `text that is not an address is refused`() {
        assertNull(normalizeBaseUrl(""))
        assertNull(normalizeBaseUrl("   "))
        assertNull(normalizeBaseUrl("https://"))
    }

    // ------------------------------------------------------------ moveUserInfo

    @Test
    fun `a username and password in the address move into empty fields`() {
        val move = moveUserInfo("https://ana:s3cret@dav.example.com/dav/".toHttpUrl(), "", "")

        assertTrue(move.moved)
        assertEquals("https://dav.example.com/dav/", move.url.toString())
        assertEquals("ana", move.username)
        assertEquals("s3cret", move.password)
    }

    @Test
    fun `escaped characters arrive in the fields as typed`() {
        val move = moveUserInfo("https://ana%40home:p%3Ass@dav.example.com/".toHttpUrl(), "", "")

        assertEquals("ana@home", move.username)
        assertEquals("p:ss", move.password)
    }

    /** The field is the deliberate answer; the address is the accident. */
    @Test
    fun `a field the user filled keeps what they typed, and the address still loses it`() {
        val move = moveUserInfo("https://ana:old@dav.example.com/".toHttpUrl(), "bea", "new")

        assertTrue(move.moved)
        assertEquals("https://dav.example.com/", move.url.toString())
        assertEquals("bea", move.username)
        assertEquals("new", move.password)
    }

    @Test
    fun `a username alone moves and leaves the password field as it was`() {
        val move = moveUserInfo("https://ana@dav.example.com/".toHttpUrl(), "", "typed")

        assertTrue(move.moved)
        assertEquals("ana", move.username)
        assertEquals("typed", move.password)
        assertEquals("https://dav.example.com/", move.url.toString())
    }

    @Test
    fun `an address without user information is left alone`() {
        val url = "https://dav.example.com/".toHttpUrl()
        val move = moveUserInfo(url, "ana", "")

        assertFalse(move.moved)
        assertEquals(url, move.url)
        assertEquals("ana", move.username)
        assertEquals("", move.password)
    }

    // ------------------------------------------------------------ isSameOrigin

    @Test
    fun `a move to another path on the same host is the same origin`() {
        assertTrue(isSameOrigin("https://dav.example.com/", "https://dav.example.com:443/remote.php/dav/"))
    }

    @Test
    fun `another host, scheme or port is not`() {
        assertFalse(isSameOrigin("https://dav.example.com/", "https://team.cloudflareaccess.com/"))
        assertFalse(isSameOrigin("https://dav.example.com/", "http://dav.example.com/"))
        assertFalse(isSameOrigin("https://dav.example.com/", "https://dav.example.com:8443/"))
    }

    @Test
    fun `something that is not a URL is never the same origin`() {
        assertFalse(isSameOrigin("https://dav.example.com/", "/relative/path"))
    }

    // ------------------------------------------------------------ headersToSave

    private val twins = listOf(DavHeader("X-Twin", "first"), DavHeader("X-Twin", "second"))

    @Test
    fun `two Headers that share a name keep their own values when nothing is typed`() {
        val rows = listOf(HeaderRowInput("X-Twin", "", 0), HeaderRowInput("X-Twin", "", 1))

        assertEquals(twins, headersToSave(rows, twins))
    }

    @Test
    fun `removing one of two Headers that share a name keeps the other's value`() {
        val rows = listOf(HeaderRowInput("X-Twin", "", 1))

        assertEquals(listOf(DavHeader("X-Twin", "second")), headersToSave(rows, twins))
    }

    @Test
    fun `a typed value replaces the stored one and is trimmed`() {
        val rows = listOf(HeaderRowInput(" X-Twin ", "  fresh ", 0), HeaderRowInput("X-Twin", "", 1))

        assertEquals(
            listOf(DavHeader("X-Twin", "fresh"), DavHeader("X-Twin", "second")),
            headersToSave(rows, twins),
        )
    }

    @Test
    fun `rows with a blank name are dropped`() {
        val rows = listOf(HeaderRowInput("  ", "value", null), HeaderRowInput("X-Twin", "", 0))

        assertEquals(listOf(DavHeader("X-Twin", "first")), headersToSave(rows, twins))
    }

    @Test
    fun `an empty row without a position takes the first stored value of its name no other row keeps`() {
        val rows = listOf(HeaderRowInput("X-Twin", "", 0), HeaderRowInput("X-Twin", "", null))

        assertEquals(twins, headersToSave(rows, twins))
    }

    @Test
    fun `a row whose stored position now holds another name falls back to its own name`() {
        val stored = listOf(DavHeader("X-One", "1"), DavHeader("X-Two", "2"))
        // The first saved row was renamed to the second one's name, and the second row removed.
        val rows = listOf(HeaderRowInput("X-Two", "", 0))

        assertEquals(listOf(DavHeader("X-Two", "2")), headersToSave(rows, stored))
    }

    @Test
    fun `the first save, with nothing stored, takes every value as typed`() {
        val rows = listOf(HeaderRowInput("CF-Access-Client-Id", "id", null), HeaderRowInput("CF-Access-Client-Secret", "s", null))

        assertEquals(
            listOf(DavHeader("CF-Access-Client-Id", "id"), DavHeader("CF-Access-Client-Secret", "s")),
            headersToSave(rows, emptyList()),
        )
    }

    // ------------------------------------------------------------ storedPositions

    @Test
    fun `a second row added under a stored name has no stored value to keep`() {
        val rows = listOf(HeaderRowInput("X-Token", "", 0), HeaderRowInput("X-Token", "", null))

        assertEquals(listOf(0, null), storedPositions(rows, listOf("X-Token")))
    }

    @Test
    fun `a row added under a stored name keeps its value once the saved row is removed`() {
        val rows = listOf(HeaderRowInput(" X-Token ", "", null))

        assertEquals(listOf<Int?>(0), storedPositions(rows, listOf("X-Token")))
    }

    @Test
    fun `rows with a typed value or a blank name keep no stored value`() {
        val rows = listOf(HeaderRowInput("X-Twin", "typed", 0), HeaderRowInput(" ", "", 1), HeaderRowInput("X-Twin", "", null))

        assertEquals(listOf(null, null, 0), storedPositions(rows, listOf("X-Twin", "X-Twin")))
    }
}
