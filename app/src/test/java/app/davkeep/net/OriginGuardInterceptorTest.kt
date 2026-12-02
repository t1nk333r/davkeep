package app.davkeep.net

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every request of an Account stays at its own origin, or is not sent.
 *
 * This interceptor is the only thing standing between a `Location` and the proxy service token:
 * dav4jvm follows redirects itself, by re-issuing the request through the same client, and the only
 * check in its loop is that HTTPS is not downgraded to HTTP.
 */
class OriginGuardInterceptorTest {

    private fun request(url: String): Request = Request.Builder()
        .url(url)
        .header("Authorization", BASIC)
        .header("CF-Access-Client-Secret", "service-token")
        .build()

    /** The request the next step of the chain received, or null when the guard refused it. */
    private fun outgoing(origin: String?, url: String): Request? {
        var outgoing: Request? = null
        OriginGuardInterceptor(origin).intercept(FakeChain(request(url)) { outgoing = it })
        return outgoing
    }

    private fun refused(origin: String?, url: String): CrossOriginRequestRefused {
        var proceeded = false
        val error = assertThrows(CrossOriginRequestRefused::class.java) {
            OriginGuardInterceptor(origin).intercept(FakeChain(request(url)) { proceeded = true })
        }
        assertFalse("a refused request must never reach the network", proceeded)
        return error
    }

    @Test
    fun `a request to the account's own origin keeps everything`() {
        val outgoing = checkNotNull(outgoing(ORIGIN, "https://dav.example/addressbooks/user/contacts/"))

        assertEquals(BASIC, outgoing.header("Authorization"))
        assertEquals("service-token", outgoing.header("CF-Access-Client-Secret"))
    }

    /** The origin always names its port; a request URL need not. Both spell the same origin. */
    @Test
    fun `a URL that names no port is still the account's own origin`() {
        val outgoing = checkNotNull(outgoing(ORIGIN, "https://dav.example/addressbooks/user/"))

        assertEquals(BASIC, outgoing.header("Authorization"))
    }

    @Test
    fun `a request to another host is refused before it is sent`() {
        val error = refused(ORIGIN, "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.example?meta=eyJ")

        assertEquals("team.cloudflareaccess.com", error.url.host)
        // The message names the host, and nothing of the query that carries the proxy's token.
        val message = error.message.orEmpty()
        assertTrue(message, message.contains("team.cloudflareaccess.com"))
        assertFalse(message, message.contains("eyJ"))
        assertFalse(message, message.contains("cdn-cgi"))
        // A first request to another server is refused the same way, so the message does not claim a redirect.
        assertFalse(message, message.contains("redirect"))
    }

    /** Another port on the same host is another origin, which is what the certificate rule says too. */
    @Test
    fun `a request to another port is refused`() {
        refused(ORIGIN, "https://dav.example:8443/addressbooks/user/contacts/")
    }

    @Test
    fun `a downgrade from https to http is refused`() {
        refused(ORIGIN, "http://dav.example/addressbooks/user/contacts/")
    }

    /**
     * The case host and port alone cannot see: the Account names a port, so `http://` on that port
     * has the same host and the same port, and only the scheme tells them apart.
     */
    @Test
    fun `a downgrade on a port that is not the default is refused`() {
        refused("https://dav.example:8443", "http://dav.example:8443/")
    }

    /** Fail closed: an origin that cannot be read is not an origin to send anything to. */
    @Test
    fun `an account whose origin cannot be parsed sends nothing`() {
        refused(null, "https://dav.example/addressbooks/user/contacts/")
    }

    private companion object {
        /** What `DavAccount.origin` holds: the port is resolved, so an origin always names one. */
        const val ORIGIN = "https://dav.example:443"
        const val BASIC = "Basic dXNlcjpwYXNzd29yZA=="
    }
}
