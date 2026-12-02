package app.davkeep.error

import app.davkeep.core.ErrorClass
import app.davkeep.core.ResponseEvidence
import app.davkeep.core.SyncError
import app.davkeep.net.loggableUrl
import app.davkeep.net.scrubUrls

/**
 * The taxonomy's summary lines, kept verbatim in one place. They are what the user reads while the
 * Details expander shows the raw evidence, so every one is plain language and none of them claims
 * more than was observed.
 */
internal object ErrorSummary {

    /**
     * The redirect shows that the proxy wanted a sign-in. It does not show which part of the
     * Credentials it was missing: an Access app can be gated by a service token, by a client
     * certificate, or by both, so the line names both and lets the evidence say the rest.
     *
     * Nor does it show what the request carried. An Account set up with only a username and password
     * gets this redirect too, so the line says what the proxy did and names both things to add or
     * check, and never claims the proxy got Headers or a certificate it then turned down. Whether a
     * certificate went out is in the details.
     */
    const val PROXY_REJECTED_CREDENTIALS =
        "The proxy sent the request to its sign-in page instead of passing it on to the server. " +
            "With Edit account, add or check the Headers and the client certificate the proxy expects."
    const val ORIGIN_WANTS_CREDENTIALS =
        "The server asked for a username and password. Check them with Edit account."
    const val CERTIFICATE_UNAVAILABLE =
        "This phone no longer has the client certificate this Account uses. " +
            "Choose the certificate again with Edit account."
    const val CREDENTIALS_UNREADABLE =
        "DAVKeep cannot read the saved Credentials. This happens after a device restore. " +
            "Enter them again with Edit account, or import an export file."
    const val NO_CERTIFICATE_SENT =
        "DAVKeep sent no client certificate, and the secure connection failed. " +
            "Check the certificate chosen for this Account."
    const val TRANSPORT_FAILURE = "DAVKeep could not reach the server. The next sync will try again."
    const val SERVER_ERROR = "The server reported an error. The next sync will try again."
    const val NOT_FOUND =
        "The server has nothing at this address. Use Check collections to find the current one."
    const val METHOD_REFUSED = "The server does not support this kind of request."

    /**
     * A plain `4xx` on a read other than `405`. The status says the server turned the request down;
     * it does not say the server lacks the method, so this line claims only the refusal and leaves
     * the reason to the status in the details.
     */
    const val REQUEST_REFUSED = "The server refused this request. The details show the HTTP status it gave."
    const val MALFORMED_RESPONSE = "DAVKeep could not read the server's response."
    const val PROXY_INTERFERENCE =
        "A web page came back instead of a calendar or contacts reply. " +
            "Check the proxy or filter in front of the server."

    /**
     * A 403 behind an HTML body is the proxy refusing the request outright, which is a different
     * user action from a middlebox mangling a response: check the rule on the hostname, not the
     * network.
     */
    const val PROXY_REFUSED =
        "The server refused the request with a web page instead of a calendar or contacts reply. " +
            "Check the access rules for this hostname."

    /**
     * The same refusal with a certificate presented. Stating that the certificate was sent is what
     * separates "the app never offered one" from "the proxy did not accept the one it got". The two
     * look the same from the block page alone, and that ambiguity is the reason this app exists.
     */
    const val PROXY_REFUSED_WITH_CERTIFICATE =
        "DAVKeep sent the client certificate, and the server still refused the request with a web page " +
            "instead of a calendar or contacts reply. Check that the proxy accepts this certificate."

    /** Class 3 has no single line: the DAV condition the Origin sent names what it refused. */
    const val ORIGIN_REFUSED = "The server refused the request."

    /**
     * The one condition with a distinct line: `<supported-report/>` is the negative answer to the
     * `sync-collection` probe, so the sync engine falls back to polling instead of failing.
     */
    const val SUPPORTED_REPORT =
        "The server does not offer quick sync for this Collection, so DAVKeep compares the full list instead."

    /**
     * A 2xx the caller should not have classified. Class 3 is informational, so this cannot mark a
     * Collection failed or fire a notification.
     */
    const val NO_ERROR = "The server accepted the request."

    /**
     * A `3xx` nobody followed: dav4jvm gave up after its hops, or the origin guard refused one. The
     * class stays PROXY_INTERFERENCE, but blaming a proxy or filter for a redirect the server sent on
     * purpose sends the user hunting for a middlebox.
     */
    const val REDIRECT_NOT_FOLLOWED =
        "The server sent the request to another address, and DAVKeep did not follow it."

    /** A `429`. Still the retryable server class; the wording says the server asked for it. */
    const val SERVER_BUSY = "The server asked DAVKeep to slow down. The next sync will try again."

    /**
     * A write refused with a `4xx` other than `403`. Only a `403` can mean the Collection is
     * read-only on the server, so only that line points at the Collection's own setting.
     */
    const val METHOD_REFUSED_WRITE_OTHER = "The server refused to save this change."
}

/** XML and HTML bodies are usually one long line; the cap is what keeps the expander readable. */
private const val BODY_LINE_MAX = 200

/**
 * The first non-blank line of the response body, trimmed, with every address in it cut to scheme,
 * host and path. Null when there was no body.
 *
 * Scrubbed here, at the source, because this line is shown and copied by every screen that renders
 * an error: the log, Test connection's Copy, the setup screen's Details. A redirect page often
 * carries its target in the first line (`<a href="https://team.cloudflareaccess.com/...?meta=...">`),
 * and that query is a signed token. The scrub comes before the cut, so a cut never lands inside a
 * query and leaves half of it behind.
 */
internal fun firstBodyLine(body: String?): String? {
    val line = body?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim() ?: return null
    val scrubbed = scrubUrls(line)
    return if (scrubbed.length <= BODY_LINE_MAX) scrubbed else scrubbed.take(BODY_LINE_MAX)
}

/**
 * Where a `3xx` pointed, as [loggableUrl] shows it, or null for any other answer. A relative
 * `Location` is resolved against the request's own URL; with none to resolve against, its path is
 * kept and its query dropped.
 */
internal fun redirectTarget(evidence: ResponseEvidence): String? {
    val status = evidence.httpStatus ?: return null
    if (status !in 300..399) return null
    val raw = evidence.locationHeader?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (evidence.requestUrl == null && raw.startsWith("/")) return raw.substringBefore('#').substringBefore('?')
    return loggableUrl(raw, evidence.requestUrl)
}

/**
 * Every [SyncError] carries the same four observations, so they are copied from the evidence in
 * exactly one place; only the class, the wording and the DAV condition vary.
 */
internal fun ResponseEvidence.toError(
    errorClass: ErrorClass,
    summary: String,
    cause: Throwable? = null,
    davCondition: String? = null,
): SyncError = SyncError(
    errorClass = errorClass,
    summary = summary,
    httpStatus = httpStatus,
    firstBodyLine = firstBodyLine(body),
    certificateOffered = certificateOffered,
    requestMethod = requestMethod,
    davCondition = davCondition,
    cause = cause,
    location = redirectTarget(this),
)

/**
 * A Header value that HTTP cannot carry, found before anything was sent. Named by the Header and the
 * position of the character, never by the value. The class is the unreadable-Credentials one: the
 * saved Credentials cannot be used as they are, every request would meet the same value, and only
 * typing it again fixes it, so the run stops and the user is told once.
 */
fun illegalHeaderValue(headerName: String, position: Int, cause: Throwable? = null): SyncError = SyncError(
    errorClass = ErrorClass.CREDENTIALS_UNREADABLE,
    summary = "The value of the Header \"$headerName\" has a character that HTTP headers cannot carry, at " +
        "position $position. Type the value again with Edit account.",
    httpStatus = null,
    firstBodyLine = null,
    certificateOffered = false,
    requestMethod = null,
    cause = cause,
)

/**
 * A Header name that HTTP cannot carry, found before anything was sent. The same class as
 * [illegalHeaderValue], for the same reasons. Named by the part of the name before the bad character
 * and its position, never the whole field, because a field that fails this check may hold a pasted
 * `Name: value` line with the token in it.
 */
fun illegalHeaderName(nameBefore: String, position: Int, cause: Throwable? = null): SyncError = SyncError(
    errorClass = ErrorClass.CREDENTIALS_UNREADABLE,
    summary = if (nameBefore.isEmpty()) {
        "A Header name starts with a character that HTTP headers cannot carry. Type the name again with Edit account."
    } else {
        "The Header name that starts with \"$nameBefore\" has a character that HTTP headers cannot carry, at " +
            "position $position. Type the name again with Edit account."
    },
    httpStatus = null,
    firstBodyLine = null,
    certificateOffered = false,
    requestMethod = null,
    cause = cause,
)

/**
 * The line for a request the origin guard refused with no redirect before it: the URL itself was on
 * another server. Names the host only, because the rest of the URL can carry a token. It does not say
 * a redirect happened, because none did, and it does not promise a retry, because the next sync asks
 * for the same URL.
 */
internal fun crossOriginRefusedSummary(host: String): String =
    "DAVKeep did not send this request to $host, because it is not this Account's server address."

/** Class 3's line, wording the refusal by the condition that carried it. */
internal fun originRefusedSummary(condition: String?): String = when (condition) {
    null -> ErrorSummary.ORIGIN_REFUSED
    "supported-report" -> ErrorSummary.SUPPORTED_REPORT
    else -> "${ErrorSummary.ORIGIN_REFUSED} It gave the reason \"$condition\"."
}

/**
 * KeyChain returned no certificate or threw while producing one, so nothing was ever offered.
 * The failure happens before a request exists, hence the empty evidence.
 */
fun certificateUnavailable(cause: Throwable? = null): SyncError = SyncError(
    errorClass = ErrorClass.CERTIFICATE_UNAVAILABLE,
    summary = ErrorSummary.CERTIFICATE_UNAVAILABLE,
    httpStatus = null,
    firstBodyLine = null,
    certificateOffered = false,
    requestMethod = null,
    cause = cause,
)

/**
 * Keystore decryption failed. Expected after a device restore, because the Keystore key does not
 * travel with the Account (ADR-0001) — which is why this is a prompt to re-enter, not an auth error.
 */
fun credentialsUnreadable(cause: Throwable? = null): SyncError = SyncError(
    errorClass = ErrorClass.CREDENTIALS_UNREADABLE,
    summary = ErrorSummary.CREDENTIALS_UNREADABLE,
    httpStatus = null,
    firstBodyLine = null,
    certificateOffered = false,
    requestMethod = null,
    cause = cause,
)

/**
 * A request failed and the KeyManager alias callback never fired. Worded as the observation "No
 * certificate was sent" because TLS cannot report what the server would have accepted — only what
 * was offered.
 *
 * @throws IllegalArgumentException if [evidence] says a certificate was offered; then this is not
 * the class that describes the failure.
 */
fun noCertificateSent(evidence: ResponseEvidence): SyncError {
    require(!evidence.certificateOffered) {
        "NO_CERTIFICATE_SENT describes a request that offered no certificate"
    }
    return evidence.toError(ErrorClass.NO_CERTIFICATE_SENT, ErrorSummary.NO_CERTIFICATE_SENT)
}

/** A response arrived but could not be understood: XML, iCalendar or vCard level parse failure. */
fun malformedResponse(evidence: ResponseEvidence, cause: Throwable? = null): SyncError =
    evidence.toError(ErrorClass.MALFORMED_RESPONSE, ErrorSummary.MALFORMED_RESPONSE, cause)
