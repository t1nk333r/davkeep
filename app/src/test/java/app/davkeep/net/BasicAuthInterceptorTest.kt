package app.davkeep.net

import java.util.Base64
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the Basic interceptor puts on a request, through a chain that needs no client. */
class BasicAuthInterceptorTest {

    private fun authorization(interceptor: BasicAuthInterceptor, request: Request = plain()): String? {
        var outgoing: Request? = null
        interceptor.intercept(FakeChain(request) { outgoing = it })
        return checkNotNull(outgoing) { "the interceptor never proceeded" }.header("Authorization")
    }

    private fun plain(): Request = Request.Builder().url("https://dav.example/dav/").build()

    private fun basic(credentials: String): String =
        "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.UTF_8))

    /** OkHttp's default is ISO-8859-1, which sends "?" for every character outside Latin-1. */
    @Test
    fun `a password outside Latin-1 is encoded as UTF-8`() {
        assertEquals(basic("user:пароль€"), authorization(BasicAuthInterceptor("user", "пароль€")))
    }

    @Test
    fun `a request that already carries Authorization is left alone`() {
        val request = Request.Builder().url("https://dav.example/dav/").header("Authorization", "Bearer x").build()

        assertEquals("Bearer x", authorization(BasicAuthInterceptor("user", "secret"), request))
    }

    @Test
    fun `no password is an empty one`() {
        assertEquals(basic("user:"), authorization(BasicAuthInterceptor("user", null)))
    }
}
