package app.davkeep.net

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response

/**
 * A request this client refused to send, because it was addressed outside the Account's origin.
 *
 * Usually the result of a redirect, because dav4jvm follows a `Location` by re-issuing the request
 * through this client. Not always: a Collection URL pasted by hand, an `href` a server lists on
 * another host, or a Collection an older build stored from either is a first request outside the
 * origin. So the message says only what happened here, and the evidence (a recorded `3xx`, or none)
 * says whether a redirect led to it.
 *
 * The message names the host and nothing more, because the rest of the URL can carry a token.
 */
class CrossOriginRequestRefused(val url: HttpUrl) : IOException(
    "DAVKeep did not send the request to ${url.host}, because it is not this Account's server address.",
)

/**
 * Keeps every request of an Account at its own origin: scheme, host and port.
 *
 * The two `followRedirects = false` settings this client is built with do not stop redirects being
 * followed — they are what dav4jvm *requires* in order to follow them itself. `DavResource` re-issues
 * a request to a `3xx`'s `Location`, up to five hops, and the only check inside that loop is that a
 * redirect does not downgrade HTTPS to HTTP: there is no same-origin rule. The re-issued request
 * goes through this client, so it carries whatever the interceptors attached to the first one.
 *
 * That is the whole of what this app sends to a server: the Basic password, the proxy service token,
 * and the client certificate. A server that has been compromised, or anything that can answer for
 * it, needs only to redirect.
 *
 * The request is refused rather than sent without them. Stripping the Credentials and sending the
 * rest still told another host which Collection the Account was syncing, and the answer it got back
 * — a sign-in page, usually — was then classified as if the Account's own server had sent it. Failing
 * before the request leaves keeps the redirect itself as the evidence: the recorder still holds the
 * `3xx` and its `Location`, which is what §5's proxy rule reads.
 *
 * Fail closed: an Account whose origin cannot be read has no request this client may send.
 *
 * Added last, so it sees the request as the other interceptors left it; the evidence recorder is
 * added after it, so a refused request never reaches the recorder either.
 */
class OriginGuardInterceptor(private val origin: String?) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!sameOrigin(origin, request.url)) throw CrossOriginRequestRefused(request.url)
        return chain.proceed(request)
    }
}

/**
 * Whether [url] is at [origin]. Host and port are the certificate's rule ([originAllows]); the
 * scheme is compared as well, because a downgrade to `http://` on a port that is not the default
 * keeps both and would send the Credentials in the clear.
 */
private fun sameOrigin(origin: String?, url: HttpUrl): Boolean {
    val expected = origin?.toHttpUrlOrNull() ?: return false
    return expected.scheme == url.scheme && originAllows(origin, Peer(url.host, url.port))
}
