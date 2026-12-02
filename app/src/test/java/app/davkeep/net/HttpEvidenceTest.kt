package app.davkeep.net

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.ui.ReadResult
import app.davkeep.ui.WebDavXml

/**
 * The two readings of a response body, and why the walk needs the second one.
 *
 * [HttpEvidence.BODY_PEEK_BYTES] bounds what diagnostics keep, on purpose. Discovery used to parse
 * *that* body: a home set's listing past the bound was cut off mid-element, so it read as malformed
 * rather than as a listing — a walk that had worked with four Collections enumerated none at all
 * once there were six. The bound is for the log; it must never become the parser's limit.
 */
class HttpEvidenceTest {

    private val base = "https://dav.invalid/dav/user/"
    private val xml = "application/xml".toMediaType()

    private fun multistatus(calendars: Int): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<multistatus xmlns=\"DAV:\" xmlns:C=\"urn:ietf:params:xml:ns:caldav\">")
        append(
            "<response><href>/dav/</href><propstat><prop><resourcetype>" +
                "<principal/><collection/></resourcetype></prop>" +
                "<status>HTTP/1.1 200 OK</status></propstat></response>",
        )
        for (index in 1..calendars) {
            append("<response><href>/dav/user/cal-$index/</href>")
            append(
                "<propstat><prop><resourcetype><C:calendar/><collection/></resourcetype>" +
                    "<displayname>Calendar $index</displayname></prop>" +
                    "<status>HTTP/1.1 200 OK</status></propstat>",
            )
            append(
                "<propstat><prop><C:calendar-color/></prop>" +
                    "<status>HTTP/1.1 404 Not Found</status></propstat>",
            )
            append("</response>")
        }
        append("</multistatus>")
    }

    private fun responseWith(body: String): Response = Response.Builder()
        .request(Request.Builder().url(base).build())
        .protocol(Protocol.HTTP_1_1)
        .code(207)
        .message("Multi-Status")
        .body(body.toResponseBody(xml))
        .build()

    @Test
    fun `a listing past the diagnostic bound is still read whole, and every Collection enumerates`() {
        // Enough Collections that the listing is far longer than the diagnostics would keep.
        val listing = multistatus(calendars = 12)
        assertTrue(
            "the fixture must exceed the bound to exercise the defect",
            listing.length > HttpEvidence.BODY_PEEK_BYTES,
        )

        val kept = HttpEvidence.of(responseWith(listing), certificateOffered = false).body.orEmpty()
        assertTrue("diagnostics stay bounded", kept.length <= HttpEvidence.BODY_PEEK_BYTES)
        assertTrue("and the fixture is longer than that", kept.length < listing.length)

        val parsed = WebDavXml.collections(
            HttpEvidence.ofWholeBody(responseWith(listing), certificateOffered = false).body,
            base,
        )
        val found = (parsed as? ReadResult.Read)?.value
        assertEquals(
            "the whole listing is what a parser gets, so none of it is lost",
            (1..12).map { "${base}cal-$it/" },
            found?.map { it.url },
        )
    }

    @Test
    fun `the whole body is returned unchanged, not trimmed to a prefix`() {
        val listing = multistatus(calendars = 8)
        assertEquals(
            listing,
            HttpEvidence.ofWholeBody(responseWith(listing), certificateOffered = false).body,
        )
    }

    /**
     * The other half of the same rule: having learned not to truncate, the read must still stop
     * somewhere. A body past the ceiling is refused, which is a different outcome from a shorter
     * one — the response is reported, and what it said is not guessed at.
     */
    @Test
    fun `a body past the ceiling is refused rather than cut short`() {
        val enormous = "<multistatus xmlns=\"DAV:\">" + " ".repeat(9 * 1024 * 1024) + "</multistatus>"

        val evidence = HttpEvidence.ofWholeBody(responseWith(enormous), certificateOffered = false)

        assertNull("a body this size is not something to parse", evidence.body)
        assertEquals("the response itself is still reported", 207, evidence.httpStatus)
    }

    /**
     * The address the phone's log showed four times every fifteen minutes, query and all: a proxy's
     * sign-in page on another host, with a signed token in `meta`. The path is what names the page,
     * and it stays; the query is the token, and it goes.
     */
    @Test
    fun `a loggable address keeps the path of an Access login and drops its query`() {
        assertEquals(
            "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.example",
            loggableUrl(
                "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.example" +
                    "?kid=0123abcd&redirect_url=%2Fdav%2F&meta=eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln",
            ),
        )
    }

    @Test
    fun `a loggable address drops userinfo and the fragment`() {
        assertEquals(
            "https://dav.example/dav/user/",
            loggableUrl("https://user:hunter2@dav.example/dav/user/#section"),
        )
    }

    @Test
    fun `a loggable address keeps a port that is not the default`() {
        assertEquals("https://dav.example:8443/dav/", loggableUrl("https://dav.example:8443/dav/?x=1"))
        assertEquals("http://dav.example/dav/", loggableUrl("http://dav.example:80/dav/"))
    }

    @Test
    fun `a relative Location is resolved against the request it answered`() {
        assertEquals(
            "https://dav.example/cdn-cgi/access/login/dav.example",
            loggableUrl("/cdn-cgi/access/login/dav.example?meta=eyJ", base = "https://dav.example/dav/user/"),
        )
        assertEquals(
            "https://dav.example/dav/other/",
            loggableUrl("../other/", base = "https://dav.example/dav/user/"),
        )
    }

    @Test
    fun `an address that does not parse shows none of itself`() {
        assertEquals("(an address DAVKeep could not read)", loggableUrl("not a url ?token=secret"))
        assertEquals("(an address DAVKeep could not read)", loggableUrl("relative/path?token=secret"))
    }
}
