package app.davkeep.net

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import app.davkeep.core.DavHttpClient

/**
 * What the recorder keeps of an operation's exchanges: the latest one, and the latest redirect.
 *
 * The client is never built: the recorder reads only [DavHttpClient.certificateOffered], and an
 * [OkHttpClient] would need the Android runtime OkHttp's Android artifact asks for.
 */
class ResponseEvidenceRecorderTest {

    private val client = object : DavHttpClient {
        override val okHttp: OkHttpClient get() = throw UnsupportedOperationException("not built in a JVM test")
        override val certificateOffered: Boolean = false
    }

    private val request = Request.Builder().url("https://dav.example/dav/").method("PROPFIND", null).build()

    private fun exchange(recorder: ResponseEvidenceRecorder, respond: (Request) -> Response) {
        recorder.intercept(FakeChain(request, respond) { })
    }

    @Test
    fun `a redirect survives the hop that follows it`() {
        val recorder = ResponseEvidenceRecorder(client)

        exchange(recorder) { answer(it, 302, location = "https://dav.example/dav/user/") }
        exchange(recorder) { answer(it, 200) }

        assertEquals(200, recorder.last?.httpStatus)
        assertEquals(302, recorder.redirect?.httpStatus)
        assertEquals("https://dav.example/dav/user/", recorder.redirect?.locationHeader)
    }

    @Test
    fun `reset forgets both`() {
        val recorder = ResponseEvidenceRecorder(client)
        exchange(recorder) { answer(it, 302, location = "https://dav.example/dav/user/") }

        recorder.reset()

        assertNull(recorder.last)
        assertNull(recorder.redirect)
    }

    /**
     * A connection that dropped after a redirect got no answer, and the latest exchange says so.
     * Before, the 302 was still the latest response, and a dropped connection was reported with it.
     */
    @Test
    fun `a failure after a redirect leaves no status on the latest exchange`() {
        val recorder = ResponseEvidenceRecorder(client)
        val dropped = IOException("connection reset")

        exchange(recorder) { answer(it, 302, location = "https://dav.example/dav/user/") }
        val thrown = assertThrows(IOException::class.java) { exchange(recorder) { throw dropped } }

        assertSame(dropped, thrown)
        assertNull(recorder.last?.httpStatus)
        assertSame(dropped, recorder.last?.transportFailure)
        assertEquals("PROPFIND", recorder.last?.requestMethod)
        assertEquals(302, recorder.redirect?.httpStatus)
    }
}
