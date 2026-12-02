package app.davkeep.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.Interceptor
import app.davkeep.core.DavHttpClient
import app.davkeep.core.ResponseEvidence
import app.davkeep.error.isProxyLoginRedirect
import app.davkeep.net.ResponseEvidenceRecorder

/**
 * One sync run's HTTP access to an Account.
 *
 * Two settings are requirements rather than preferences. dav4jvm handles redirects itself, so a
 * client that followed them would hide the response §5 classifies — and the OkHttp engine refuses to
 * run at all without the HttpTimeout plugin installed. The timeouts are finite so that a request
 * that never answers fails as a transport error the framework can retry, instead of blocking the
 * sync thread until the process is killed.
 *
 * The recorder is what makes the failure witnessable: dav4jvm's exceptions carry a status and a body
 * excerpt but never headers, so without it the `Location` and `WWW-Authenticate` rules of §5 could
 * never match in the sync path.
 */
internal class DavHttpSession(
    private val davHttpClient: DavHttpClient,
    val client: HttpClient,
    private val recorder: ResponseEvidenceRecorder,
) {
    /** Evidence of the exchange to report for a failure, or null while none has been answered. */
    val lastExchange: ResponseEvidence?
        get() = reportable(recorder.redirect, recorder.last)

    /** Read live: a handshake later in the run is what answers "was a certificate presented". */
    val certificateOffered: Boolean get() = davHttpClient.certificateOffered

    /**
     * Starts one DAV operation.
     *
     * Evidence belongs to the operation that produced it: without this, a request that was never
     * answered would be described by the response of the request before it — a 207 from the listing
     * would turn a dropped connection into a parse failure, which is not retryable, and a redirect
     * seen earlier in the run would keep answering for every later failure.
     *
     * A dav4jvm operation is one flow collection even when it follows redirects, so this is called
     * once per operation and not per HTTP hop: within an operation the redirect must survive.
     */
    fun startOperation() {
        recorder.reset()
    }

    fun close() {
        client.close()
    }
}

/**
 * Which of an operation's two recorded exchanges describes its failure.
 *
 * A redirect to the proxy's login endpoint wins over the hop that followed it. dav4jvm follows a 3xx
 * by issuing another request, so the decisive `3xx` + `Location` is overwritten by whatever the login
 * page answered — and §5 rule 2, the class that names the proxy's sign-in page, could never match.
 * Any other redirect loses to the latest exchange, because the hop after it is the one that failed.
 *
 * One [ResponseEvidence] carries one status, so only one of them can be handed over. What that
 * status means stays the classifier's decision.
 */
internal fun reportable(redirect: ResponseEvidence?, last: ResponseEvidence?): ResponseEvidence? =
    if (redirect != null && isProxyLoginRedirect(redirect)) redirect else last

internal fun openDavHttpSession(davHttpClient: DavHttpClient): DavHttpSession {
    val recorder = ResponseEvidenceRecorder(davHttpClient)
    return DavHttpSession(
        davHttpClient = davHttpClient,
        client = davKtorClient(davHttpClient.okHttp, recorder),
        recorder = recorder,
    )
}

private fun davKtorClient(okHttp: okhttp3.OkHttpClient, recorder: Interceptor): HttpClient = HttpClient(OkHttp) {
    expectSuccess = false
    followRedirects = false
    install(HttpTimeout) {
        connectTimeoutMillis = CONNECT_TIMEOUT_MS
        socketTimeoutMillis = SOCKET_TIMEOUT_MS
    }
    engine {
        // A copy, so the Account's client keeps deciding what is sent; the recorder only observes.
        preconfigured = okHttp.newBuilder().addInterceptor(recorder).build()
    }
}

private const val CONNECT_TIMEOUT_MS = 30_000L
private const val SOCKET_TIMEOUT_MS = 60_000L
