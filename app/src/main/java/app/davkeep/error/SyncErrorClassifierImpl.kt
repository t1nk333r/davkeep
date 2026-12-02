package app.davkeep.error

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import app.davkeep.core.ErrorClass
import app.davkeep.core.ResponseEvidence
import app.davkeep.core.SyncError
import app.davkeep.core.SyncErrorClassifier
import app.davkeep.net.CrossOriginRequestRefused
import app.davkeep.net.IllegalHeaderException
import app.davkeep.net.IllegalHeaderNameException
import app.davkeep.net.IllegalHeaderValueException

private const val DAV_NAMESPACE = "DAV:"

/**
 * The proxy's own login page: being redirected here means the token, not the Origin, refused us.
 *
 * The page is served on the team's own domain (`<team>.cloudflareaccess.com`) as often as on the
 * protected hostname, so only the path is matched, never the host.
 */
internal const val ACCESS_LOGIN_PATH = "/cdn-cgi/access/login"

/**
 * Whether a `Location` points at the proxy's login page.
 *
 * Read from the path alone: the query and the fragment are cut off before matching, so a redirect
 * that merely mentions the login path in a `redirect_url` parameter is not mistaken for one. A
 * relative `Location` is a path already and matches the same way.
 *
 * Shared with the sync path, which must prefer a redirect carrying this location over the hop that
 * followed it, and with discovery's probe, which names the redirect it refused.
 */
internal fun isProxyLoginLocation(location: String?): Boolean {
    val path = location?.substringBefore('#')?.substringBefore('?') ?: return false
    return path.contains(ACCESS_LOGIN_PATH, ignoreCase = true)
}

/** §5 rule 2's evidence: a `3xx` whose `Location` is the proxy's login page. */
internal fun isProxyLoginRedirect(e: ResponseEvidence): Boolean {
    val status = e.httpStatus ?: return false
    return status in 300..399 && isProxyLoginLocation(e.locationHeader)
}

/**
 * §5's rules, in order, first match wins.
 *
 * The status code alone never decides severity. A 403 carrying a DAV error body is the Origin
 * answering and is informational; a 302 into a proxy login page is a hard credential failure. Both
 * were observed on the real server, and any implementation that switches on status first
 * reproduces the opacity this app exists to remove.
 */
class SyncErrorClassifierImpl : SyncErrorClassifier {

    override fun classify(evidence: ResponseEvidence): SyncError {

        // 0. A Header name or value HTTP cannot carry stopped the request before it was sent. Nothing
        //    reached the server, so neither the transport class ("could not reach the server") nor its
        //    retry is true: the next sync meets the same Header until it is typed again.
        when (val illegal = inChain<IllegalHeaderException>(evidence.transportFailure)) {
            is IllegalHeaderValueException -> return illegalHeaderValue(illegal.headerName, illegal.position, illegal)
            is IllegalHeaderNameException -> return illegalHeaderName(illegal.nameBefore, illegal.position, illegal)
            null -> Unit
        }

        // 1. A DAV error body means the Origin itself answered, whatever the status says.
        val davError = parseDavError(evidence.body)
        if (davError != null) {
            return evidence.toError(
                errorClass = ErrorClass.ORIGIN_REFUSED_INFO,
                summary = originRefusedSummary(davError.condition),
                davCondition = davError.condition,
            )
        }

        val status = evidence.httpStatus

        // 2. A redirect into the proxy's login page: the Credentials never reached the Origin.
        if (isProxyLoginRedirect(evidence)) {
            return evidence.toError(
                ErrorClass.PROXY_REJECTED_CREDENTIALS,
                ErrorSummary.PROXY_REJECTED_CREDENTIALS,
            )
        }

        // 3. An authentication challenge: the Origin wants Credentials of its own.
        //
        // Only on a 401, which is the one status a challenge belongs to (RFC 9110 §11.6.1). A proxy's
        // sign-in page answers a 404 or a 302 with `WWW-Authenticate` attached as often as not, and
        // reading the header alone reported "the server needs a username and password" for a request
        // the server never saw.
        if (status == 401 && !evidence.wwwAuthenticate.isNullOrBlank()) {
            return evidence.toError(
                ErrorClass.ORIGIN_WANTS_CREDENTIALS,
                ErrorSummary.ORIGIN_WANTS_CREDENTIALS,
            )
        }

        // 4. HTML where a DAV response was expected: the request did not reach the Origin.
        //
        // A 403 here is a deliberate refusal by the proxy, not a rewritten response, and saying so
        // matters: observed against a real client-certificate-gated hostname, where the certificate
        // WAS sent and the proxy still refused. Blaming a proxy or filter that changed the response
        // sends the user hunting for a broken middlebox instead of an unaccepted certificate.
        //
        // A redirect is left to rule 6: its body is the server's "moved, click here" page, and the
        // redirect itself is what happened.
        if (isDavRequest(evidence.requestMethod) && evidence.looksLikeHtml() &&
            (status == null || status !in 300..399)
        ) {
            val summary = when {
                status == 403 && evidence.certificateOffered -> ErrorSummary.PROXY_REFUSED_WITH_CERTIFICATE
                status == 403 -> ErrorSummary.PROXY_REFUSED
                else -> ErrorSummary.PROXY_INTERFERENCE
            }
            return evidence.toError(ErrorClass.PROXY_INTERFERENCE, summary)
        }

        // 5. No response at all is the transport class, not a server verdict.
        //
        // Except for a request the origin guard refused with nothing recorded before it: the URL was
        // on another server from the start (a pasted Collection URL, an `href` on another host, or a
        // Collection an older build stored). The request never left the phone, and the next sync asks
        // for the same URL, so "could not reach the server, the next sync will try again" would be
        // wrong twice. Class 12 is not retried. A refusal after a redirect has the redirect's `3xx`
        // as its status and is read by rules 2 and 6 instead.
        val transportFailure = evidence.transportFailure
        if (status == null) {
            inChain<CrossOriginRequestRefused>(transportFailure)?.let { refused ->
                return evidence.toError(
                    ErrorClass.PROXY_INTERFERENCE,
                    crossOriginRefusedSummary(refused.url.host),
                    cause = refused,
                )
            }
            return evidence.toError(
                ErrorClass.TRANSPORT_FAILURE,
                ErrorSummary.TRANSPORT_FAILURE,
                cause = transportFailure,
            )
        }

        // A failure raised with a status did reach the server, so "DAVKeep could not reach the server" would
        // be false. When that status is a success, the exchange gave out after the response was
        // received — a body cut short — and reporting it as "no error" would present a truncated
        // listing as a complete one. That is the parse class. Any other status is still the server's
        // verdict and is classified as such below.
        if (transportFailure != null && status in 200..299) {
            return evidence.toError(
                ErrorClass.MALFORMED_RESPONSE,
                ErrorSummary.MALFORMED_RESPONSE,
                cause = transportFailure,
            )
        }

        // 6. Only now does the status decide.
        return when {
            status >= 500 ->
                evidence.toError(ErrorClass.SERVER_ERROR, ErrorSummary.SERVER_ERROR)

            status == 429 ->
                evidence.toError(ErrorClass.SERVER_ERROR, ErrorSummary.SERVER_BUSY)

            status == 404 ->
                evidence.toError(ErrorClass.NOT_FOUND, ErrorSummary.NOT_FOUND)

            status == 405 || (status == 400 && evidence.requestMethod.equals("OPTIONS", ignoreCase = true)) ->
                evidence.toError(ErrorClass.METHOD_REFUSED, ErrorSummary.METHOD_REFUSED)

            // A challenge-less 401 is still a server asking for Credentials the request did not carry.
            status == 401 ->
                evidence.toError(ErrorClass.ORIGIN_WANTS_CREDENTIALS, ErrorSummary.ORIGIN_WANTS_CREDENTIALS)

            // Success: the classifier is not meant to be called here, and a DAV error body (rule 1)
            // is the only thing that would have made it an error. Class 3 keeps this informational,
            // so classifying a success by mistake can never mark a Collection failed.
            status in 200..299 ->
                evidence.toError(ErrorClass.ORIGIN_REFUSED_INFO, ErrorSummary.NO_ERROR)

            // A bare 4xx on a write is the Origin refusing to write, not something rewriting the
            // response: rule 4 has already caught the HTML case, and a 403 on a PUT is access
            // control. Class 12 would word it "a web page came back instead of a calendar or contacts
            // reply" and send the user hunting for a broken middlebox, when what happened is that
            // the server will not take this request. Class 10 says that, and it is neither terminal
            // nor retryable, so the item is reported and the rest of the run carries on.
            status in 400..499 && isDavWrite(evidence.requestMethod) ->
                evidence.toError(
                    ErrorClass.METHOD_REFUSED,
                    if (status == 403) METHOD_REFUSED_WRITE else ErrorSummary.METHOD_REFUSED_WRITE_OTHER,
                )

            // A bare 4xx on a read is the Origin refusing this request, in the same words as a write:
            // rule 4 has caught a proxy's HTML page already, so what is left is a plain-text or empty
            // answer from the server itself. Class 12 is terminal and blames a middlebox; class 10 is
            // neither terminal nor retryable, so the Collection is reported and the run carries on.
            status in 400..499 && !evidence.looksLikeHtml() ->
                evidence.toError(ErrorClass.METHOD_REFUSED, ErrorSummary.REQUEST_REFUSED)

            // A redirect nobody followed: dav4jvm ran out of hops, or the origin guard refused one.
            status in 300..399 ->
                evidence.toError(ErrorClass.PROXY_INTERFERENCE, ErrorSummary.REDIRECT_NOT_FOLLOWED)

            // Anything left — a 1xx, or an HTML 4xx on a plain GET — is a response the Origin's
            // contract does not explain. The status still shows verbatim.
            else ->
                evidence.toError(ErrorClass.PROXY_INTERFERENCE, ErrorSummary.PROXY_INTERFERENCE)
        }
    }
}

/** The first [T] in [cause]'s chain, wherever the HTTP engine wrapped it. */
private inline fun <reified T : Throwable> inChain(cause: Throwable?): T? {
    var current = cause
    var depth = 0
    while (current != null && depth < 8) {
        if (current is T) return current
        current = current.cause?.takeIf { it !== current }
        depth++
    }
    return null
}

/**
 * The Origin's own error report, or null when the body is not one.
 *
 * Detection keys on the DAV namespace rather than the literal tag text: the element may use any
 * prefix, declare its namespace in any attribute order, and sit inside a multistatus body rather
 * than at the root.
 */
private class DavErrorBody(val condition: String?)

private fun parseDavError(body: String?): DavErrorBody? {
    // Cheap reject first: a proxy's block page never declares the DAV namespace, and the XML
    // parser is not free. An empty body is the common case for a bare status failure.
    if (body == null || !body.contains(DAV_NAMESPACE)) return null
    // Classifying an error must never itself throw: a truncated or hostile body means rule 1 does
    // not apply, and the rules below still describe what was observed.
    return runCatching { readDavError(body) }.getOrNull()
}

private fun readDavError(body: String): DavErrorBody? {
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        // Server-supplied XML: never let it fetch a URL or expand entities. Not every feature is
        // implemented on every platform, and refusing the document is worse than parsing it.
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { isExpandEntityReferences = false }
        runCatching { isXIncludeAware = false }
    }
    val builder = factory.newDocumentBuilder().apply {
        // An unparseable body is an expected outcome here — it only means rule 1 does not apply —
        // so the parser must not print it. Fatal errors still surface through the call below.
        setErrorHandler(object : ErrorHandler {
            override fun warning(exception: SAXParseException) = Unit
            override fun error(exception: SAXParseException) = Unit
            override fun fatalError(exception: SAXParseException): Unit = throw exception
        })
    }
    val document = builder.parse(InputSource(StringReader(body)))
    val error = document.getElementsByTagNameNS(DAV_NAMESPACE, "error").item(0) as? Element
        ?: return null
    return DavErrorBody(firstConditionName(error))
}

/** The DAV precondition element inside `<error>`; its name is the condition the server reported. */
private fun firstConditionName(error: Element): String? {
    var child: Node? = error.firstChild
    while (child != null) {
        if (child.nodeType == Node.ELEMENT_NODE) {
            val element = child as Element
            return element.localName ?: element.tagName
        }
        child = child.nextSibling
    }
    return null
}

/**
 * Rule 4 is scoped to DAV methods. A plain GET legitimately returns HTML — a discovery probe of a
 * web root, or a photo — so HTML there is the server's answer rather than interference. Every other
 * method this app issues is a DAV method, and an unreported method is treated as one.
 */
private fun isDavRequest(method: String?): Boolean =
    method == null || !(method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true))

/**
 * True for the two methods that change a resource.
 *
 * A null method is not one of them: the engine records the method of every request it makes, so a
 * classification with none is a failure that never reached a request, and those keep the class they
 * have today.
 */
private fun isDavWrite(method: String?): Boolean =
    method.equals("PUT", ignoreCase = true) || method.equals("DELETE", ignoreCase = true)

/**
 * Class 10's line for a write: the same class as [ErrorSummary.METHOD_REFUSED] with the one thing
 * the user can do about it, which for a write is the Collection's own setting.
 *
 * It sits here rather than beside the taxonomy's other lines because it is the one line that differs
 * by direction: [ErrorSummary.METHOD_REFUSED] describes a method the server does not implement,
 * which is what a refused read means; this describes a resource it will not write.
 */
private const val METHOD_REFUSED_WRITE =
    "The server refused to save this change. If the Collection is read-only on the server, " +
        "turn off \"Send edits made on this phone to the server\" for it."

private fun ResponseEvidence.looksLikeHtml(): Boolean {
    if (contentType?.contains("text/html", ignoreCase = true) == true) return true
    val head = body?.trimStart(' ', '\t', '\r', '\n', '\uFEFF') ?: return false
    return head.startsWith("<html", ignoreCase = true) ||
        head.startsWith("<!DOCTYPE html", ignoreCase = true)
}
