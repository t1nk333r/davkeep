package app.davkeep.net

import java.io.IOException
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.core.DavHeader

/**
 * Drives the interceptor directly and asserts on the request the next chain step would receive.
 *
 * The chain is a fake because OkHttp's Android artifact reaches for `android.util.Log` while a client
 * is being built: the interceptor's own contract needs no client, no network and no Android runtime.
 */
class DavHeaderInterceptorTest {

    private fun outgoingRequest(headers: List<DavHeader>, request: Request): Request {
        var outgoing: Request? = null
        DavHeaderInterceptor(headers).intercept(FakeChain(request) { outgoing = it })
        return checkNotNull(outgoing) { "the interceptor never proceeded" }
    }

    @Test
    fun `adds every configured header to an outgoing request`() {
        val headers = listOf(
            DavHeader("CF-Access-Client-Id", "service-token-id.access"),
            DavHeader("CF-Access-Client-Secret", "service-token-secret"),
            DavHeader("X-Tenant", "acme"),
        )

        val outgoing = outgoingRequest(headers, Request.Builder().url(PROPFIND_URL).method("PROPFIND", null).build())

        assertEquals("PROPFIND", outgoing.method)
        for (header in headers) assertEquals(header.value, outgoing.header(header.name))
        assertEquals(headers.size, outgoing.headers.size)
    }

    @Test
    fun `a configured header replaces the value the caller already set`() {
        val outgoing = outgoingRequest(
            listOf(DavHeader("Authorization", "Bearer configured")),
            Request.Builder().url(PROPFIND_URL).header("Authorization", "Bearer caller").build(),
        )

        assertEquals("Bearer configured", outgoing.header("Authorization"))
    }

    @Test
    fun `an account without headers leaves the request untouched`() {
        val outgoing = outgoingRequest(
            emptyList(),
            Request.Builder().url(PROPFIND_URL).header("Accept", "application/xml").build(),
        )

        assertEquals("application/xml", outgoing.header("Accept"))
        assertEquals(1, outgoing.headers.size)
    }

    @Test
    fun `a space is a legal character, leading or not`() {
        assertNull(firstIllegalHeaderChar(" abc"))
        assertNull(firstIllegalHeaderChar("a b\tc"))
    }

    @Test
    fun `a zero-width or non-breaking space is found by its position`() {
        assertEquals(1, firstIllegalHeaderChar("a\u200Bb"))
        assertEquals(1, firstIllegalHeaderChar("a\u00A0b"))
        assertEquals(0, firstIllegalHeaderChar("\nabc"))
    }

    /**
     * OkHttp refuses such a value too, but quotes it in its message for any header it does not know
     * to be sensitive, and a service token is not one it knows. The message here names the Header.
     */
    @Test
    fun `a value HTTP cannot carry is refused without quoting the value`() {
        val secret = "service\u200Btoken-secret"
        val request = Request.Builder().url(PROPFIND_URL).build()

        val error = assertThrows(IOException::class.java) {
            DavHeaderInterceptor(listOf(DavHeader("CF-Access-Client-Secret", secret)))
                .intercept(FakeChain(request) { })
        }

        val message = error.message.orEmpty()
        assertTrue(message, message.contains("CF-Access-Client-Secret"))
        assertFalse(message, message.contains("service"))
        assertFalse(message, message.contains("token-secret"))
    }

    @Test
    fun `a header name is a token, as RFC 9110 defines one`() {
        assertNull(firstIllegalHeaderNameChar("CF-Access-Client-Id"))
        assertNull(firstIllegalHeaderNameChar("X_Odd.Name!#\$%&'*+^`|~9"))
        assertEquals(16, firstIllegalHeaderNameChar("CF-Access-Client Id"))
        assertEquals(1, firstIllegalHeaderNameChar("X:Y"))
        // A non-breaking hyphen copied from a web page looks like the real one.
        assertEquals(2, firstIllegalHeaderNameChar("CF‑Access"))
        assertNull(firstIllegalHeaderNameChar(""))
    }

    /**
     * OkHttp refuses such a name with an IllegalArgumentException, which is not an IOException: on the
     * dispatcher thread that kills the process. Refused here as an IOException instead, before OkHttp
     * sees it.
     */
    @Test
    fun `a name HTTP cannot carry is refused as an IOException before the request goes out`() {
        val request = Request.Builder().url(PROPFIND_URL).build()
        var proceeded = false

        val error = assertThrows(IllegalHeaderNameException::class.java) {
            DavHeaderInterceptor(listOf(DavHeader("CF-Access-Client Id", "service-token-id")))
                .intercept(FakeChain(request) { proceeded = true })
        }

        // An IOException by type, which is what lets OkHttp and the probes handle it.
        val asIo: IOException = error
        assertEquals(error, asIo)
        assertFalse(proceeded)
        assertEquals("CF-Access-Client", error.nameBefore)
        assertEquals(17, error.position)
    }

    /** A whole "Name: value" line pasted into the name field puts the token after the colon. */
    @Test
    fun `a pasted name and value line is refused without quoting the value`() {
        val request = Request.Builder().url(PROPFIND_URL).build()

        val error = assertThrows(IllegalHeaderNameException::class.java) {
            DavHeaderInterceptor(listOf(DavHeader("CF-Access-Client-Secret: token-secret", "x")))
                .intercept(FakeChain(request) { })
        }

        val message = error.message.orEmpty()
        assertTrue(message, message.contains("CF-Access-Client-Secret"))
        assertFalse(message, message.contains("token-secret"))
    }

    @Test
    fun `a blank name is skipped, and the other headers still go out`() {
        val outgoing = outgoingRequest(
            listOf(DavHeader("", "orphan"), DavHeader("X-Tenant", "acme")),
            Request.Builder().url(PROPFIND_URL).build(),
        )

        assertEquals("acme", outgoing.header("X-Tenant"))
        assertEquals(1, outgoing.headers.size)
    }

    private companion object {
        const val PROPFIND_URL = "https://dav.example/addressbooks/user/contacts/"
    }
}
