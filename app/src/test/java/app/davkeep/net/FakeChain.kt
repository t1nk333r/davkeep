package app.davkeep.net

import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * An [Interceptor.Chain] that records the request it is handed and answers it, with a bare 200
 * unless [respond] says otherwise. [respond] may also throw, which is how a test stands in for a
 * connection that failed.
 *
 * OkHttp's Android artifact reaches for `android.util.Log` while a *client* is being built, so a test
 * that wanted a real client would need an Android runtime. An interceptor's own contract needs none:
 * what it does is decide what to put in the request it proceeds with, and that decision is what
 * these tests assert on.
 */
internal class FakeChain(
    private val request: Request,
    private val respond: (Request) -> Response,
    private val onProceed: (Request) -> Unit,
) : Interceptor.Chain {

    constructor(request: Request, onProceed: (Request) -> Unit) : this(request, { answer(it, 200) }, onProceed)

    override fun request(): Request = request

    override fun proceed(request: Request): Response {
        onProceed(request)
        return respond(request)
    }

    override fun connection(): Connection? = null

    override fun call(): Call = throw UnsupportedOperationException("interceptors under test never use the call")

    override fun connectTimeoutMillis(): Int = 0

    override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

    override fun readTimeoutMillis(): Int = 0

    override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

    override fun writeTimeoutMillis(): Int = 0

    override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
}

/** A response to [request] with [code] and, when given, a `Location` header. */
internal fun answer(request: Request, code: Int, location: String? = null): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Status $code")
        .apply { location?.let { header("Location", it) } }
        .body("".toResponseBody(null))
        .build()
