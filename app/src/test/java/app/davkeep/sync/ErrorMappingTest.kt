package app.davkeep.sync

import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLHandshakeException
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.core.ErrorClass
import app.davkeep.core.ResponseEvidence
import app.davkeep.error.ErrorSummary
import app.davkeep.error.SyncErrorClassifierImpl
import app.davkeep.net.CrossOriginRequestRefused

/**
 * How a thrown failure becomes the evidence §5 classifies.
 *
 * dav4jvm's half of a failure — a status and a body excerpt — is passed to the internal overload of
 * [ErrorMapping.classify] directly, so no dav4jvm exception has to be built. The other half is the
 * recorder's, and the cases below are the ways the two halves used to be mixed.
 */
class ErrorMappingTest {

    private val classifier = SyncErrorClassifierImpl()

    private fun mapping(
        captured: ResponseEvidence? = null,
        offered: () -> Boolean = { false },
        certificateConfigured: Boolean = false,
    ) = ErrorMapping(classifier, offered, certificateConfigured) { captured }

    private fun exchange(
        status: Int?,
        location: String? = null,
        wwwAuthenticate: String? = null,
        contentType: String? = null,
        body: String? = null,
    ) = ResponseEvidence(
        httpStatus = status,
        locationHeader = location,
        wwwAuthenticate = wwwAuthenticate,
        contentType = contentType,
        body = body,
        requestMethod = "REPORT",
        certificateOffered = false,
    )

    /** A failure dav4jvm raised with a status, standing in for its own exception type. */
    private class HttpFailure : Exception("HTTP failure")

    /**
     * The phone's log, as it was: dav4jvm reported the page a sign-in redirect led to (404, HTML),
     * the recorder held the redirect itself, and the two were mixed into "the server needs a username
     * and password" with a 404. The redirect is one exchange, and it is reported whole.
     */
    @Test
    fun `a captured login redirect is reported whole, not mixed with the page it led to`() {
        val redirect = exchange(
            status = 302,
            location = "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid?kid=x&meta=eyJ",
            wwwAuthenticate = "Bearer realm=\"access\"",
            contentType = "text/html",
            body = "<html><body>Found</body></html>",
        )

        val error = mapping(captured = redirect).classify(HttpFailure(), 404, "<html>", "REPORT")

        assertEquals(ErrorClass.PROXY_REJECTED_CREDENTIALS, error.errorClass)
        assertEquals(302, error.httpStatus)
    }

    /**
     * The phone's log as it is now: the origin guard refuses the hop to the sign-in page, so dav4jvm
     * never reaches that page and names no status, and the cause is an IOException. Only the recorded
     * redirect says what happened, and neither the parse class nor the transport class may take it.
     */
    @Test
    fun `a refused cross-origin hop after a login redirect is the proxy rejecting the Credentials`() {
        val redirect = exchange(
            status = 302,
            location = "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid?kid=x&meta=eyJ",
            contentType = "text/html",
            body = "<html><body>Found</body></html>",
        )
        val refused = CrossOriginRequestRefused(
            "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid?kid=x".toHttpUrl(),
        )

        val error = mapping(captured = redirect).classify(refused, davStatus = null, davExcerpt = null, method = "REPORT")

        assertEquals(ErrorClass.PROXY_REJECTED_CREDENTIALS, error.errorClass)
        assertEquals(302, error.httpStatus)
        assertEquals("https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid", error.location)
    }

    @Test
    fun `a refused cross-origin hop after any other redirect is a redirect not followed`() {
        val redirect = exchange(
            status = 301,
            location = "https://other.invalid/dav/",
            contentType = "text/html",
            body = "<html><body>Moved</body></html>",
        )
        val refused = CrossOriginRequestRefused("https://other.invalid/dav/".toHttpUrl())

        val error = mapping(captured = redirect).classify(refused, davStatus = null, davExcerpt = null, method = "REPORT")

        assertEquals(ErrorClass.PROXY_INTERFERENCE, error.errorClass)
        assertEquals(ErrorSummary.REDIRECT_NOT_FOLLOWED, error.summary)
        assertEquals(301, error.httpStatus)
        assertEquals("https://other.invalid/dav/", error.location)
    }

    /** A stored Collection on another server: nothing captured, no status, and no retry promised. */
    @Test
    fun `a refused first request to another server is not retried as a transport failure`() {
        val refused = CrossOriginRequestRefused("https://contacts.other.invalid/home/?token=secret".toHttpUrl())

        val error = mapping().classify(refused, davStatus = null, davExcerpt = null, method = "PROPFIND")

        assertEquals(ErrorClass.PROXY_INTERFERENCE, error.errorClass)
        assertFalse(error.errorClass.retryable)
        assertNull(error.httpStatus)
        assertTrue(error.summary, error.summary.contains("contacts.other.invalid"))
        assertFalse(error.summary, error.summary.contains("token"))
    }

    @Test
    fun `a plain 404 with nothing captured is not found`() {
        val error = mapping().classify(HttpFailure(), 404, null, "PROPFIND")

        assertEquals(ErrorClass.NOT_FOUND, error.errorClass)
        assertEquals(404, error.httpStatus)
    }

    /** A capture of another exchange lends none of its headers to dav4jvm's status. */
    @Test
    fun `headers from a different exchange are not borrowed`() {
        val other = exchange(status = 200, wwwAuthenticate = "Basic realm=\"dav\"")

        val error = mapping(captured = other).classify(HttpFailure(), 401, null, "PROPFIND")

        assertEquals(401, error.httpStatus)
        assertEquals(ErrorClass.ORIGIN_WANTS_CREDENTIALS, error.errorClass)
        assertEquals(
            "a challenge-less 401 keeps no header of the 200",
            null,
            mergeEvidence(401, null, other, "PROPFIND", false, HttpFailure()).wwwAuthenticate,
        )
    }

    /**
     * The certificate flag used to be read twice: once when the mapping was built, before any
     * handshake, and once for the evidence. A handshake in between gave "no certificate was sent"
     * over evidence saying one was, and the error layer threw rather than build that.
     */
    @Test
    fun `a certificate presented before the failure is read once, and the handshake is not blamed`() {
        var presented = false
        val mapping = mapping(offered = { presented }, certificateConfigured = true)
        presented = true

        val error = mapping.classify(SSLHandshakeException("handshake failed"), method = "PROPFIND")

        assertTrue(error.errorClass != ErrorClass.NO_CERTIFICATE_SENT)
        assertTrue(error.certificateOffered)
    }

    @Test
    fun `a cancellation is rethrown, not classified`() {
        val cancelled = CancellationException("cancelled")

        val thrown = assertThrows(CancellationException::class.java) {
            mapping().classify(cancelled, method = "REPORT")
        }

        assertSame(cancelled, thrown)
    }

    /** A timeout is an `InterruptedIOException`, and still the server not answering. */
    @Test
    fun `a socket timeout is the transport class`() {
        val error = mapping().classify(SocketTimeoutException("timeout"), method = "REPORT")

        assertEquals(ErrorClass.TRANSPORT_FAILURE, error.errorClass)
        assertNull(error.httpStatus)
    }

    @Test
    fun `a login redirect beats the hop that followed it`() {
        val login = exchange(status = 302, location = "https://dav.invalid/cdn-cgi/access/login?redirect_url=%2F")
        val page = exchange(status = 200, contentType = "text/html")

        assertSame(login, reportable(login, page))
    }

    @Test
    fun `any other redirect loses to the latest exchange`() {
        val moved = exchange(status = 301, location = "https://dav.invalid/dav/user/")
        val failed = exchange(status = 404)

        assertSame(failed, reportable(moved, failed))
        assertNull(reportable(null, null))
    }
}
