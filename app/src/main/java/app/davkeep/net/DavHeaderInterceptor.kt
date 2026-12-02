package app.davkeep.net

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response
import app.davkeep.core.DavHeader

/**
 * Sends every [DavHeader] of the Account on every request, whatever the method.
 *
 * A Header replaces any value the caller set under the same name. The Account is the authority on
 * what goes out: a proxy service token silently overridden by a caller's default is exactly the
 * failure this feature exists to remove, and it is indistinguishable from a wrong token when the
 * proxy answers.
 *
 * A value HTTP cannot carry is refused here, before OkHttp sees it. OkHttp refuses it too, but its
 * message quotes the value for every header it does not know to be sensitive, and a service token is
 * not one of the names it knows — so the token would reach the log and every shared copy of it.
 *
 * A name HTTP cannot carry is refused here too, and for a second reason: OkHttp refuses it with an
 * `IllegalArgumentException`, which is not an `IOException`. On the sync path OkHttp rethrows that on
 * its dispatcher thread and the process dies; in the setup and settings probes it escapes the
 * `IOException` handlers and does the same. The check below is stricter than OkHttp's (a token, as
 * RFC 9110 defines one), so `builder.header` cannot throw for a name that passed it, and the value
 * check is OkHttp's own rule, so it cannot throw for a value either. A blank name is skipped: the
 * setup form drops one, and there is nothing to send under it.
 */
class DavHeaderInterceptor(private val headers: List<DavHeader>) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (headers.isEmpty()) return chain.proceed(request)

        val builder = request.newBuilder()
        for (header in headers) {
            if (header.name.isEmpty()) continue
            val badName = firstIllegalHeaderNameChar(header.name)
            if (badName != null) throw IllegalHeaderNameException(header.name.take(badName), badName + 1)
            // Names only. The value is a secret, and the position is enough to find the character.
            val illegal = firstIllegalHeaderChar(header.value)
            if (illegal != null) throw IllegalHeaderValueException(header.name, illegal + 1)
            builder.header(header.name, header.value)
        }
        return chain.proceed(builder.build())
    }
}

/**
 * A Header that HTTP cannot carry, found before the request was sent.
 *
 * An [IOException], because that is what an OkHttp interceptor may throw without taking the dispatcher
 * thread down; and a class of its own, because the error layer has to tell it from a network failure.
 * The server was never contacted, so "could not reach the server, the next sync will try again" would
 * be wrong twice: nothing was tried, and the next sync fails the same way until the Header is typed
 * again.
 *
 * [position] is the 1-based position of the first character HTTP does not allow. No message quotes a
 * value, so every one is safe in the log and in a shared copy of it.
 */
sealed class IllegalHeaderException(val position: Int, message: String) : IOException(message)

/** A Header value with a character HTTP does not allow. The message names the Header, never the value. */
class IllegalHeaderValueException(val headerName: String, position: Int) : IllegalHeaderException(
    position,
    "The value of the Header $headerName has a character HTTP does not allow, at position $position.",
)

/**
 * A Header name with a character HTTP does not allow.
 *
 * Named by [nameBefore], the part of the name before that character, and never the whole name. A name
 * is not a secret, but a field that fails this check often holds more than a name: a whole
 * `Name: value` line pasted into it puts the token after the colon, and the colon is the character
 * this check stops at.
 */
class IllegalHeaderNameException(val nameBefore: String, position: Int) : IllegalHeaderException(
    position,
    if (nameBefore.isEmpty()) {
        "A Header name starts with a character HTTP does not allow."
    } else {
        "The Header name that starts with $nameBefore has a character HTTP does not allow, at position $position."
    },
)

/**
 * The 0-based index of the first character a header name may not hold, or null when every one is
 * allowed. An empty name has no such character; the caller decides what an empty name means.
 *
 * Allowed is a token character as RFC 9110 §5.6.2 defines it: a letter or a digit in ASCII, or one of
 * `` !#$%&'*+-.^_`|~ ``. A space, a colon, a non-breaking hyphen copied from a web page and every other
 * character outside ASCII are not.
 */
internal fun firstIllegalHeaderNameChar(name: String): Int? {
    for ((index, char) in name.withIndex()) {
        val token = char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in TOKEN_MARKS
        if (!token) return index
    }
    return null
}

private const val TOKEN_MARKS = "!#\$%&'*+-.^_`|~"

/**
 * The 0-based index of the first character a header value may not hold, or null when every one is
 * allowed.
 *
 * Allowed is a tab or printable ASCII (0x20 to 0x7e), which is what OkHttp accepts. A space is legal,
 * leading or not; a non-breaking space or a zero-width space pasted along with a token is not.
 */
internal fun firstIllegalHeaderChar(value: String): Int? {
    for ((index, char) in value.withIndex()) {
        if (char != '\t' && char !in ' '..'~') return index
    }
    return null
}
