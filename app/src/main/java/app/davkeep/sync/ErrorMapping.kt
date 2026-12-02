package app.davkeep.sync

import at.bitfire.dav4jvm.ktor.exception.DavException
import org.xmlpull.v1.XmlPullParserException
import app.davkeep.core.CredentialsUnreadableException
import app.davkeep.core.ResponseEvidence
import app.davkeep.core.SyncError
import app.davkeep.core.SyncErrorClassifier
import app.davkeep.error.certificateUnavailable
import app.davkeep.error.credentialsUnreadable
import app.davkeep.error.malformedResponse
import app.davkeep.error.noCertificateSent
import app.davkeep.net.ClientCertificateUnavailableException
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

/**
 * Turns a thrown failure into a [SyncError] for §5.
 *
 * The HTTP failures go through the classifier over the evidence of one exchange. dav4jvm's exceptions
 * carry a status code and a body excerpt but never headers, and the HTTP layer's recorder carries the
 * headers of the exchange it saw; the two are combined only when they describe the same exchange
 * (see [mergeEvidence]). Mixing them was how a proxy's sign-in redirect came to be reported as
 * "the server needs a username and password" with a 404: the status and body of the page the redirect
 * led to, beside the `WWW-Authenticate` the sign-in page sent.
 *
 * The classes that have no HTTP exchange — the certificate alias is gone, the KeyStore could not
 * decrypt — come from the error layer directly: there is no response to read them from.
 */
internal class ErrorMapping(
    private val classifier: SyncErrorClassifier,
    /**
     * Whether the run's client has presented its certificate, asked at the moment of classifying. A
     * value copied when this mapping was built goes stale with the first handshake.
     */
    private val certificateOffered: () -> Boolean,
    /** Whether the Account selects a client certificate at all; only the app can know this. */
    private val certificateConfigured: Boolean,
    /** Evidence of the exchange to report, or null when the HTTP layer does not record one. */
    private val lastExchange: (() -> ResponseEvidence?)? = null,
) {

    /**
     * @throws CancellationException and [InterruptedException] as they came: a cancelled run is not
     * a failure to classify. An `InterruptedIOException` is not one of them — a socket timeout is
     * one, and it is the transport class.
     */
    fun classify(cause: Throwable, method: String?): SyncError {
        val dav = cause as? DavException
        return classify(cause, dav?.statusCode, dav?.responseExcerpt, method)
    }

    /**
     * [classify] with the dav4jvm half of the evidence given separately, so the rule can be exercised
     * without constructing one of dav4jvm's exceptions.
     */
    internal fun classify(cause: Throwable, davStatus: Int?, davExcerpt: String?, method: String?): SyncError {
        if (cause is CancellationException || cause is InterruptedException) throw cause

        // Read once, so the class 6 check and the evidence the user sees cannot disagree. Two reads
        // either side of a handshake once produced "no certificate was sent" from evidence saying
        // one was, and the error layer refused to build that contradiction by throwing.
        val offered = certificateOffered()
        val evidence = mergeEvidence(
            davStatus = davStatus,
            davExcerpt = davExcerpt,
            captured = lastExchange?.invoke(),
            method = method,
            certificateOffered = offered,
            cause = cause,
        )

        return when {
            cause is ClientCertificateUnavailableException -> certificateUnavailable(cause)
            cause is CredentialsUnreadableException -> credentialsUnreadable(cause)

            // §5 class 6 is an observation, not an inference: a certificate was configured, it was
            // never presented, and the failure happened at the handshake. Both halves are needed.
            // A server that is merely down is the retryable transport class — blaming the certificate
            // there would be wrong, and class 6 is terminal, so the run would never try again.
            certificateConfigured && !offered &&
                evidence.httpStatus == null && hasTlsFailure(cause) ->
                noCertificateSent(evidence)

            // §5 class 11: a response arrived, but its body could not be read to the end.
            isMalformed(cause, evidence) ->
                malformedResponse(evidence, cause)

            else -> classifier.classify(evidence)
        }
    }

    /**
     * True when the cause chain holds a TLS failure, which is the only evidence that a handshake was
     * attempted at all: a certificate can only not have been presented if there was a handshake.
     */
    private fun hasTlsFailure(cause: Throwable): Boolean {
        var current: Throwable? = cause
        while (current != null) {
            if (current is SSLException) return true
            current = current.cause
        }
        return false
    }

    /**
     * §5 class 11: dav4jvm accepted a response as one, then failed to read its body — the XML could not
     * be parsed, or the stream ended before it did.
     *
     * The gate comes first: a parse failure needs something that was parsed, so with no response this
     * is the transport class however the read failed. An `EOFException` while waiting for the status
     * line is a dropped connection, not a body we could not understand, and class 11 would make it
     * non-retryable — the opposite of what a server that went away deserves.
     *
     * Past the gate, the cause chain is the discriminator, and only this side can see it: dav4jvm
     * sometimes wraps the failure in its own [DavException] with no status of its own, and sometimes
     * lets the raw I/O failure through. A redirect is left to the classifier.
     *
     * Without this, a listing cut short mid-body would be classified by the 207 that carried it and —
     * being a success — quietly become informational, passing for a listing that completed.
     */
    private fun isMalformed(cause: Throwable, evidence: ResponseEvidence): Boolean {
        val status = evidence.httpStatus ?: return false
        if (status in 300..399) return false

        var current: Throwable? = cause
        while (current != null) {
            if (current is XmlPullParserException || current is EOFException) return true
            current = current.cause
        }

        return (cause is DavException && cause.statusCode == null) || cause is IOException
    }
}

/**
 * The evidence of one exchange, out of the two partial descriptions a failure arrives with.
 *
 * [captured] is the recorder's: status, headers and a body peek of one response. dav4jvm's exception
 * gives [davStatus] and [davExcerpt] and nothing else. The captured exchange is used whole when it is
 * the one to report — its status is dav4jvm's, dav4jvm named no status, or it is a redirect, which
 * dav4jvm reports as whatever the hop after it answered. Otherwise only dav4jvm's own status and
 * excerpt are used, and no header at all: a `Location` or a challenge from another response would
 * make the classifier read a rule this response never met.
 */
internal fun mergeEvidence(
    davStatus: Int?,
    davExcerpt: String?,
    captured: ResponseEvidence?,
    method: String?,
    certificateOffered: Boolean,
    cause: Throwable,
): ResponseEvidence {
    val capturedStatus = captured?.httpStatus
    val reportable = captured != null && (
        davStatus == null || capturedStatus == davStatus || (capturedStatus != null && capturedStatus in 300..399)
        )
    return if (reportable) {
        ResponseEvidence(
            httpStatus = capturedStatus,
            locationHeader = captured?.locationHeader,
            wwwAuthenticate = captured?.wwwAuthenticate,
            contentType = captured?.contentType,
            // dav4jvm's excerpt of the same response is the better body when it has one: it was read
            // from the stream dav4jvm parsed rather than from a bounded peek.
            body = (if (capturedStatus == davStatus) davExcerpt else null) ?: captured?.body,
            requestMethod = method,
            certificateOffered = certificateOffered,
            // The cause of a failure that arrived after a response is still what the classifier needs
            // to tell a body cut short from a server verdict; with no status at all it is the transport
            // class, which §5 also describes by the absence of a response.
            transportFailure = cause,
            requestUrl = captured?.requestUrl,
        )
    } else {
        ResponseEvidence(
            httpStatus = davStatus,
            locationHeader = null,
            wwwAuthenticate = null,
            contentType = null,
            body = davExcerpt,
            requestMethod = method,
            certificateOffered = certificateOffered,
            transportFailure = cause,
        )
    }
}
