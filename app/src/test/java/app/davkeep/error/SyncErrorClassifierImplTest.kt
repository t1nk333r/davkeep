package app.davkeep.error

import java.io.IOException
import java.net.ProtocolException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.core.ErrorClass
import app.davkeep.core.ResponseEvidence

/**
 * §5's rules are ordered, and the ordering is their whole point: a 403 carrying a DAV error body is
 * informational while a 302 into a proxy login page is a hard credential failure. Both were seen on
 * the real server, so both are pinned here.
 */
class SyncErrorClassifierImplTest {

    private val classifier = SyncErrorClassifierImpl()

    @Test
    fun `403 with a DAV refusal body is informational, not a block`() {
        val body = """
            <?xml version="1.0" encoding="utf-8"?>
            <error xmlns="DAV:"><supported-report /></error>
        """.trimIndent()

        val error = classifier.classify(
            evidence(
                body = body,
                httpStatus = 403,
                requestMethod = "REPORT",
                certificateOffered = true,
                contentType = "application/xml; charset=utf-8",
            )
        )

        assertEquals(ErrorClass.ORIGIN_REFUSED_INFO, error.errorClass)
        assertEquals("supported-report", error.davCondition)
        assertEquals("The server does not offer quick sync for this Collection, so DAVKeep compares the full list instead.", error.summary)
        assertEquals(403, error.httpStatus)
        assertEquals("<?xml version=\"1.0\" encoding=\"utf-8\"?>", error.firstBodyLine)
        assertTrue(error.certificateOffered)
        assertEquals("REPORT", error.requestMethod)
    }

    @Test
    fun `a prefixed error element in any attribute order is still the Origin answering`() {
        val body = """
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:error xmlns:x="urn:example" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <C:supported-calendar-data/>
                </D:error>
              </D:response>
            </D:multistatus>
        """.trimIndent()

        val error = classifier.classify(evidence(body = body, httpStatus = 403, requestMethod = "REPORT"))

        assertEquals(ErrorClass.ORIGIN_REFUSED_INFO, error.errorClass)
        assertEquals("supported-calendar-data", error.davCondition)
    }

    @Test
    fun `a DAV body outranks an HTML content type`() {
        val error = classifier.classify(
            evidence(
                body = "<error xmlns=\"DAV:\"><supported-report/></error>",
                httpStatus = 403,
                contentType = "text/html; charset=utf-8",
                requestMethod = "PROPFIND",
            )
        )

        assertEquals(ErrorClass.ORIGIN_REFUSED_INFO, error.errorClass)
        assertEquals("supported-report", error.davCondition)
    }

    @Test
    fun `a redirect into the proxy login page is a credential rejection`() {
        val error = classifier.classify(
            evidence(
                httpStatus = 302,
                locationHeader = "https://dav.example.invalid/cdn-cgi/access/login?redirect_url=%2Fdav%2F",
                requestMethod = "PROPFIND",
                certificateOffered = true,
            )
        )

        assertEquals(ErrorClass.PROXY_REJECTED_CREDENTIALS, error.errorClass)
        assertEquals("The proxy sent the request to its sign-in page instead of passing it on to the server. " +
                "With Edit account, add or check the Headers and the client certificate the proxy expects.", error.summary)
        assertEquals(302, error.httpStatus)
        assertTrue(error.certificateOffered)
    }

    @Test
    fun `a DAV body outranks the proxy redirect`() {
        val error = classifier.classify(
            evidence(
                httpStatus = 302,
                locationHeader = "https://dav.example.invalid/cdn-cgi/access/login",
                body = "<D:error xmlns:D=\"DAV:\"><D:need-privileges/></D:error>",
                requestMethod = "PROPFIND",
            )
        )

        assertEquals(ErrorClass.ORIGIN_REFUSED_INFO, error.errorClass)
        assertEquals("need-privileges", error.davCondition)
    }

    @Test
    fun `a challenge means the Origin wants its own credentials`() {
        val error = classifier.classify(
            evidence(
                httpStatus = 401,
                wwwAuthenticate = "Basic realm=\"dav\", charset=\"UTF-8\"",
                requestMethod = "PROPFIND",
            )
        )

        assertEquals(ErrorClass.ORIGIN_WANTS_CREDENTIALS, error.errorClass)
        assertEquals("The server asked for a username and password. Check them with Edit account.", error.summary)
    }

    @Test
    fun `a 403 HTML block page reads as a proxy refusal, not interference`() {
        val body = "<!DOCTYPE html><html><body>Access denied</body></html>"

        val error = classifier.classify(evidence(body = body, httpStatus = 403, requestMethod = "PROPFIND"))

        assertEquals(ErrorClass.PROXY_INTERFERENCE, error.errorClass)
        assertEquals("The server refused the request with a web page instead of a calendar or contacts reply. " +
                "Check the access rules for this hostname.", error.summary)
        assertEquals(body, error.firstBodyLine)
        assertNull(error.davCondition)
    }

    /**
     * Observed against a real client-certificate-gated hostname: the certificate was sent and the
     * proxy still refused. Saying so is what separates "the app never offered one" from "the proxy
     * did not accept the one it got" — indistinguishable from the block page alone, which is the
     * ambiguity this app exists to remove.
     */
    @Test
    fun `a 403 block page with a certificate on the wire says the certificate was not accepted`() {
        val error = classifier.classify(
            evidence(
                body = "<!DOCTYPE html><html><body>Access denied</body></html>",
                httpStatus = 403,
                requestMethod = "PROPFIND",
                certificateOffered = true,
            ),
        )

        assertEquals(ErrorClass.PROXY_INTERFERENCE, error.errorClass)
        assertEquals(
            "DAVKeep sent the client certificate, and the server still refused the request with a web page " +
                "instead of a calendar or contacts reply. Check that the proxy accepts this certificate.",
            error.summary,
        )
    }

    @Test
    fun `a body that only looks like DAV XML falls through instead of throwing`() {
        val error = classifier.classify(
            evidence(
                body = "<error xmlns=\"DAV:\"><supported-report",
                httpStatus = 403,
                requestMethod = "PROPFIND",
            )
        )

        // Not rule 1, and not HTML either: the server refusing the request in its own words.
        assertEquals(ErrorClass.METHOD_REFUSED, error.errorClass)
        assertNull(error.davCondition)
    }

    /**
     * The phone's log: a REPORT that ended on a proxy's sign-in page answered 404 with a challenge
     * attached, and was reported as "the server needs a username and password". A challenge belongs
     * to a 401, and an HTML page in answer to a DAV request is rule 4's.
     */
    @Test
    fun `a challenge on a 404 HTML page is not the server asking for a password`() {
        val error = classifier.classify(
            evidence(
                body = "<html><head><title>Sign in</title></head></html>",
                httpStatus = 404,
                wwwAuthenticate = "Basic realm=\"proxy\"",
                contentType = "text/html",
                requestMethod = "REPORT",
            ),
        )

        assertTrue(error.errorClass != ErrorClass.ORIGIN_WANTS_CREDENTIALS)
        assertEquals(ErrorClass.PROXY_INTERFERENCE, error.errorClass)
    }

    @Test
    fun `a plain-text 403 on a read is the server refusing it, and not terminal`() {
        val error = classifier.classify(
            evidence(body = "Forbidden", httpStatus = 403, contentType = "text/plain", requestMethod = "PROPFIND"),
        )

        assertEquals(ErrorClass.METHOD_REFUSED, error.errorClass)
        assertFalse(error.errorClass.terminal)
    }

    @Test
    fun `a 400 on a REPORT is a refused request`() {
        assertEquals(
            ErrorClass.METHOD_REFUSED,
            classifier.classify(evidence(httpStatus = 400, requestMethod = "REPORT")).errorClass,
        )
    }

    /** The Access login is served on the team's own domain, so only its path can name it. */
    @Test
    fun `a redirect to the login page on another host is a credential rejection`() {
        val error = classifier.classify(
            evidence(
                httpStatus = 302,
                locationHeader = "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid?kid=x&meta=y",
                body = "<html><body>Found</body></html>",
                contentType = "text/html",
                requestMethod = "REPORT",
            ),
        )

        assertEquals(ErrorClass.PROXY_REJECTED_CREDENTIALS, error.errorClass)
        assertEquals(302, error.httpStatus)
    }

    @Test
    fun `the login path in a query parameter is not a login redirect`() {
        assertFalse(isProxyLoginLocation("https://dav.invalid/dav/?next=/cdn-cgi/access/login"))
        assertTrue(isProxyLoginLocation("/cdn-cgi/access/login?redirect_url=%2Fdav%2F"))
        assertFalse(isProxyLoginLocation(null))
    }

    @Test
    fun `a redirect nobody followed is its own line, not a rewritten response`() {
        val error = classifier.classify(
            evidence(
                httpStatus = 301,
                locationHeader = "https://elsewhere.invalid/dav/",
                body = "<html><body>Moved</body></html>",
                contentType = "text/html",
                requestMethod = "PROPFIND",
            ),
        )

        assertEquals(ErrorClass.PROXY_INTERFERENCE, error.errorClass)
        assertEquals(ErrorSummary.REDIRECT_NOT_FOLLOWED, error.summary)
    }

    @Test
    fun `a 429 is the retryable server class with its own line`() {
        val error = classifier.classify(evidence(httpStatus = 429, requestMethod = "REPORT"))

        assertEquals(ErrorClass.SERVER_ERROR, error.errorClass)
        assertTrue(error.errorClass.retryable)
        assertEquals(ErrorSummary.SERVER_BUSY, error.summary)
    }

    @Test
    fun `only a 403 on a write points at the read-only setting`() {
        val forbidden = classifier.classify(evidence(httpStatus = 403, requestMethod = "PUT"))
        val tooLarge = classifier.classify(evidence(httpStatus = 413, requestMethod = "PUT"))

        assertEquals(ErrorClass.METHOD_REFUSED, forbidden.errorClass)
        assertEquals(ErrorClass.METHOD_REFUSED, tooLarge.errorClass)
        assertEquals(ErrorSummary.METHOD_REFUSED_WRITE_OTHER, tooLarge.summary)
        assertTrue(forbidden.summary != tooLarge.summary)
    }

    @Test
    fun `a success is informational, never a failure`() {
        val error = classifier.classify(evidence(httpStatus = 200, requestMethod = "PROPFIND"))

        assertEquals(ErrorClass.ORIGIN_REFUSED_INFO, error.errorClass)
        assertFalse(error.errorClass.terminal)
        assertEquals(200, error.httpStatus)
    }

    @Test
    fun `400 on OPTIONS is a refused method`() {
        val error = classifier.classify(evidence(httpStatus = 400, requestMethod = "OPTIONS"))

        assertEquals(ErrorClass.METHOD_REFUSED, error.errorClass)
        assertEquals("The server does not support this kind of request.", error.summary)
        assertEquals("OPTIONS", error.requestMethod)
    }

    @Test
    fun `500 is the server's trouble and is retryable`() {
        val error = classifier.classify(evidence(httpStatus = 503, requestMethod = "PROPFIND"))

        assertEquals(ErrorClass.SERVER_ERROR, error.errorClass)
        assertEquals(503, error.httpStatus)
        assertTrue(error.errorClass.retryable)
    }

    @Test
    fun `no response is the transport class`() {
        val error = classifier.classify(
            evidence(
                transportFailure = IOException("connection reset by peer"),
                requestMethod = "PROPFIND",
                certificateOffered = true,
            )
        )

        assertEquals(ErrorClass.TRANSPORT_FAILURE, error.errorClass)
        assertEquals("DAVKeep could not reach the server. The next sync will try again.", error.summary)
        assertNull(error.httpStatus)
        assertTrue(error.certificateOffered)
    }

    @Test
    fun `a 207 whose body gave out is a malformed response, not a success`() {
        val error = classifier.classify(
            evidence(
                body = "<D:multistatus xmlns:D=\"DAV:\"><D:response>",
                httpStatus = 207,
                requestMethod = "REPORT",
                certificateOffered = true,
                transportFailure = ProtocolException("unexpected end of stream"),
            )
        )

        assertEquals(ErrorClass.MALFORMED_RESPONSE, error.errorClass)
        assertEquals("DAVKeep could not read the server's response.", error.summary)
        assertEquals(207, error.httpStatus)
    }

    @Test
    fun `a body that gave out after a 5xx is still the server's verdict`() {
        val error = classifier.classify(
            evidence(
                httpStatus = 503,
                requestMethod = "PROPFIND",
                transportFailure = ProtocolException("unexpected end of stream"),
            )
        )

        assertEquals(ErrorClass.SERVER_ERROR, error.errorClass)
        assertTrue(error.errorClass.retryable)
    }

    @Test
    fun `a request that offered no certificate reports the observation, not the server's requirement`() {
        val error = noCertificateSent(
            evidence(body = "\n\n  Forbidden\nmore", httpStatus = 403, requestMethod = "PROPFIND")
        )

        assertEquals(ErrorClass.NO_CERTIFICATE_SENT, error.errorClass)
        assertEquals("DAVKeep sent no client certificate, and the secure connection failed. " +
                "Check the certificate chosen for this Account.", error.summary)
        assertEquals(403, error.httpStatus)
        assertEquals("Forbidden", error.firstBodyLine)
        assertEquals("PROPFIND", error.requestMethod)
        assertEquals(false, error.certificateOffered)
    }

    @Test
    fun `no-certificate-sent is refused when a certificate was in fact offered`() {
        assertThrows(IllegalArgumentException::class.java) {
            noCertificateSent(evidence(httpStatus = 403, certificateOffered = true))
        }
    }

    @Test
    fun `classes raised without a response carry their own class and wording`() {
        assertEquals(ErrorClass.CERTIFICATE_UNAVAILABLE, certificateUnavailable().errorClass)
        assertEquals("This phone no longer has the client certificate this Account uses. " +
                "Choose the certificate again with Edit account.", certificateUnavailable().summary)

        val unreadable = credentialsUnreadable(IllegalStateException("keystore"))
        assertEquals(ErrorClass.CREDENTIALS_UNREADABLE, unreadable.errorClass)
        assertEquals(
            "DAVKeep cannot read the saved Credentials. This happens after a device restore. " +
                "Enter them again with Edit account, or import an export file.",
            unreadable.summary,
        )

        val malformed = malformedResponse(evidence(httpStatus = 207, certificateOffered = true), IllegalArgumentException("bad xml"))
        assertEquals(ErrorClass.MALFORMED_RESPONSE, malformed.errorClass)
        assertEquals("DAVKeep could not read the server's response.", malformed.summary)
        assertEquals(207, malformed.httpStatus)
    }

    private fun evidence(
        body: String? = null,
        httpStatus: Int? = null,
        locationHeader: String? = null,
        wwwAuthenticate: String? = null,
        contentType: String? = null,
        requestMethod: String? = null,
        certificateOffered: Boolean = false,
        transportFailure: Throwable? = null,
    ): ResponseEvidence = ResponseEvidence(
        httpStatus = httpStatus,
        locationHeader = locationHeader,
        wwwAuthenticate = wwwAuthenticate,
        contentType = contentType,
        body = body,
        requestMethod = requestMethod,
        certificateOffered = certificateOffered,
        transportFailure = transportFailure,
    )

    @Test
    fun `a plain 4xx on a read says the server refused it, not that it lacks the method`() {
        val error = classifier.classify(evidence(httpStatus = 403, requestMethod = "PROPFIND", body = "Forbidden"))

        assertEquals(ErrorClass.METHOD_REFUSED, error.errorClass)
        assertEquals("The server refused this request. The details show the HTTP status it gave.", error.summary)
    }

    @Test
    fun `a redirect's body line and target carry no query`() {
        val error = classifier.classify(
            evidence(
                httpStatus = 302,
                locationHeader = "https://x.cloudflareaccess.com/cdn-cgi/access/login/h?kid=1&meta=eyJabc",
                body = "<a href=\"https://x.cloudflareaccess.com/cdn-cgi/access/login/h?meta=eyJabc\">Found</a>.",
                requestMethod = "PROPFIND",
            ),
        )

        assertEquals(ErrorClass.PROXY_REJECTED_CREDENTIALS, error.errorClass)
        assertFalse(error.firstBodyLine!!, error.firstBodyLine!!.contains("meta="))
        assertEquals("https://x.cloudflareaccess.com/cdn-cgi/access/login/h", error.location)
    }

    @Test
    fun `a Header value HTTP cannot carry is named, terminal and never a transport failure`() {
        val error = classifier.classify(
            evidence(
                httpStatus = null,
                requestMethod = "PROPFIND",
                transportFailure = app.davkeep.net.IllegalHeaderValueException("X-Token", 4),
            ),
        )

        assertEquals(ErrorClass.CREDENTIALS_UNREADABLE, error.errorClass)
        assertTrue(error.errorClass.terminal)
        assertTrue(error.summary, error.summary.contains("\"X-Token\""))
        assertTrue(error.summary, error.summary.contains("position 4"))
    }

    @Test
    fun `a Header name HTTP cannot carry is the same terminal class, named by the part before the character`() {
        val error = classifier.classify(
            evidence(
                httpStatus = null,
                requestMethod = "PROPFIND",
                // As an HTTP engine hands it on: wrapped, with the interceptor's exception as the cause.
                transportFailure = IOException("call failed", app.davkeep.net.IllegalHeaderNameException("CF-Access-Client", 17)),
            ),
        )

        assertEquals(ErrorClass.CREDENTIALS_UNREADABLE, error.errorClass)
        assertTrue(error.errorClass.terminal)
        assertFalse(error.errorClass.retryable)
        assertEquals(
            "The Header name that starts with \"CF-Access-Client\" has a character that HTTP headers cannot carry, " +
                "at position 17. Type the name again with Edit account.",
            error.summary,
        )
    }

    /**
     * A pasted Collection URL or an `href` on another host: the origin guard refused the first request,
     * so nothing was recorded and there is no status. The request never left the phone and the next
     * sync asks for the same URL, so it is neither "could not reach the server" nor retried.
     */
    @Test
    fun `a refused first request to another server is not a transport failure`() {
        val refused = app.davkeep.net.CrossOriginRequestRefused(
            okhttp3.HttpUrl.Builder().scheme("https").host("contacts.example.invalid").encodedPath("/home/").build(),
        )

        val error = classifier.classify(
            evidence(httpStatus = null, requestMethod = "PROPFIND", transportFailure = IOException("wrapped", refused)),
        )

        assertEquals(ErrorClass.PROXY_INTERFERENCE, error.errorClass)
        assertFalse(error.errorClass.retryable)
        assertEquals(
            "DAVKeep did not send this request to contacts.example.invalid, because it is not this Account's server address.",
            error.summary,
        )
        assertNull(error.httpStatus)
    }

    /** After a login redirect the refused hop is not what happened: the redirect is, and rule 2 reads it. */
    @Test
    fun `a refused hop after a login redirect is still the proxy rejecting the Credentials`() {
        val refused = app.davkeep.net.CrossOriginRequestRefused(
            okhttp3.HttpUrl.Builder().scheme("https").host("team.cloudflareaccess.com")
                .encodedPath("/cdn-cgi/access/login/dav.invalid").build(),
        )

        val error = classifier.classify(
            evidence(
                httpStatus = 302,
                locationHeader = "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid?kid=x",
                requestMethod = "REPORT",
                transportFailure = refused,
            ),
        )

        assertEquals(ErrorClass.PROXY_REJECTED_CREDENTIALS, error.errorClass)
    }
}
