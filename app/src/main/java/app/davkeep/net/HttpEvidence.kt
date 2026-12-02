package app.davkeep.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import app.davkeep.core.DavHttpClient
import app.davkeep.core.ResponseEvidence

/**
 * Turns what the transport saw into the evidence the error classifier consumes, so that the
 * classifier never has to know what an OkHttp response looks like.
 */
object HttpEvidence {

    /**
     * Enough of a body to recognise a `DAV:` condition or an HTML page from a proxy, small enough
     * that a multistatus is never held in memory for diagnostics.
     */
    const val BODY_PEEK_BYTES = 2048L

    /**
     * The most a body parsed out of evidence may hold.
     *
     * Generous on purpose. A home set holding thousands of Collections is a real answer, so this is
     * not a second, smaller version of the peek bound above — it is a ceiling against a server that
     * answers with something else entirely, and the reason [bufferedBody] stops reading at it.
     */
    private const val MAX_WHOLE_BODY_BYTES = 8L * 1024 * 1024

    /**
     * Reads the response without consuming it: the body is still there for dav4jvm to parse, which
     * is what makes this safe to call on every response of a sync.
     */
    fun of(response: Response, certificateOffered: Boolean): ResponseEvidence =
        evidence(response, certificateOffered, peekBody(response))

    fun of(response: Response, client: DavHttpClient): ResponseEvidence = of(response, client.certificateOffered)

    /**
     * The same evidence with the body read whole rather than peeked.
     *
     * For a caller that *parses* the body out of this evidence — both probes do — because a peek is
     * bounded on purpose and anything past the bound is gone. A multistatus cut off mid-element is
     * not a truncated answer, it is a malformed one: a home set holding enough Collections pushed
     * its listing past [BODY_PEEK_BYTES], and the walk read the whole thing as unreadable and
     * enumerated no Collections at all. Reading a body to parse it and bounding a body to log it are
     * different needs, so they are different functions rather than one length that has to suit both.
     */
    fun ofWholeBody(response: Response, client: DavHttpClient): ResponseEvidence =
        ofWholeBody(response, client.certificateOffered)

    fun ofWholeBody(response: Response, certificateOffered: Boolean): ResponseEvidence =
        evidence(response, certificateOffered, wholeBody(response))

    private fun evidence(
        response: Response,
        certificateOffered: Boolean,
        body: String?,
    ): ResponseEvidence = ResponseEvidence(
        httpStatus = response.code,
        locationHeader = response.header("Location"),
        wwwAuthenticate = response.header("WWW-Authenticate"),
        contentType = response.header("Content-Type"),
        body = body,
        requestMethod = response.request.method,
        certificateOffered = certificateOffered,
        requestUrl = response.request.url.toString(),
    )

    /** The no-response case: the transport class is defined by the absence of a response. */
    fun transportFailure(method: String?, certificateOffered: Boolean, cause: Throwable): ResponseEvidence =
        ResponseEvidence(
            httpStatus = null,
            locationHeader = null,
            wwwAuthenticate = null,
            contentType = null,
            body = null,
            requestMethod = method,
            certificateOffered = certificateOffered,
            transportFailure = cause,
        )

    /** Diagnostic reading only: a body that will not peek is never the failure being reported. */
    private fun peekBody(response: Response): String? = try {
        val text = response.peekBody(BODY_PEEK_BYTES).string().trim()
        if (text.isEmpty()) null else text
    } catch (e: Exception) {
        null
    }

    /**
     * Everything the server sent, for the caller that parses it.
     *
     * Consumes the body, so it belongs only to a caller that owns the response and has nothing else
     * to hand it to — which is both probes.
     *
     * Refused rather than truncated past [MAX_WHOLE_BODY_BYTES]. A truncated multistatus is not a
     * shorter answer, it is a malformed one — that is what the bound above [BODY_PEEK_BYTES] taught
     * this file the first time — so a limit that kept the first N bytes would bring back the bug it
     * was meant to catch. Refusing is a different outcome: the caller reports a response it could
     * not read, which is true, instead of enumerating nothing, which is not.
     *
     * The read is bounded in what it *holds*, not only in what it keeps: [bufferedBody] asks for one
     * byte past the limit and stops there, so a server cannot make this allocate by sending more.
     */
    private fun wholeBody(response: Response): String? = try {
        val text = bufferedBody(response)?.trim()
        if (text.isNullOrEmpty()) null else text
    } catch (e: Exception) {
        null
    }

    /** The body, or null when there is none or it exceeds [MAX_WHOLE_BODY_BYTES]. */
    private fun bufferedBody(response: Response): String? {
        val source = response.body?.source() ?: return null
        // Blocking, and deliberately so: this is asked for a caller that is about to parse the body.
        source.request(MAX_WHOLE_BODY_BYTES + 1)
        if (source.buffer.size > MAX_WHOLE_BODY_BYTES) return null
        return source.readUtf8()
    }
}

/** What [loggableUrl] returns for an address it cannot parse, so nothing of it is shown. */
private const val UNREADABLE_ADDRESS = "(an address DAVKeep could not read)"

/**
 * An address as the log, a notification or a shared report may show it: scheme, host, port when it
 * is not the scheme's default, and path.
 *
 * Everything else is dropped. A proxy's sign-in redirect carries a signed token in its query (a
 * Cloudflare Access login URL holds a JWT in `meta`), userinfo is a password, and a fragment is
 * nobody's business; the path is what tells one endpoint from another, and it is kept.
 *
 * [raw] may be relative — a `Location` header often is — and is then resolved against [base], the
 * URL of the request it answered. An address that parses as neither gives a fixed phrase rather
 * than any part of itself, because the part that would be shown is the part that failed to parse.
 */
fun loggableUrl(raw: String, base: String? = null): String {
    val trimmed = raw.trim()
    val url = base?.toHttpUrlOrNull()?.resolve(trimmed)
        ?: trimmed.toHttpUrlOrNull()
        ?: return UNREADABLE_ADDRESS
    val host = if (':' in url.host) "[${url.host}]" else url.host
    val port = if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
    return "${url.scheme}://$host$port${url.encodedPath}"
}

/** Every `http://` or `https://` address in a run of text. */
private val URL_TOKEN = Regex("""(?i)\bhttps?://[^\s"'<>]+""")

/**
 * [text] with every web address in it cut to scheme, host and path: the userinfo, the query and the
 * fragment go. A proxy's login redirect carries a signed token in its query, and an address typed
 * with a password in it carries the password, and neither belongs in a log.
 *
 * Applied to every free-text field when a line is written and again when it is read, so lines an
 * older build wrote are cleaned for the screen and for Share without rewriting the file. The
 * error layer applies it to a response body's first line as well, because that line is shown and
 * copied out of the app by every screen that renders an error, not only by the log.
 */
fun scrubUrls(text: String): String {
    if (!text.contains("://")) return text
    return URL_TOKEN.replace(text) { match -> scrubUrl(match.value) }
}

private fun scrubUrl(url: String): String {
    val schemeEnd = url.indexOf("://") + 3
    // The userinfo first, while the delimiters that could sit inside a password are still there to
    // be skipped over: the authority ends at the first slash after the last '@' before it.
    val pathStart = url.indexOf('/', schemeEnd).let { if (it < 0) url.length else it }
    val at = url.lastIndexOf('@', pathStart - 1)
    val withoutUser = if (at >= schemeEnd) url.substring(0, schemeEnd) + url.substring(at + 1) else url
    val cut = withoutUser.indexOfFirst { it == '?' || it == '#' }
    return if (cut < 0) withoutUser else withoutUser.substring(0, cut)
}
