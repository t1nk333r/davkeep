package app.davkeep.core

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * The most a picked file may hold.
 *
 * A PKCS#12 archive is a certificate, a key and a chain; an account export is JSON with a handful of
 * secrets. Both are kilobytes, and neither has any business being megabytes.
 */
const val MAX_PICKED_FILE_BYTES: Int = 8 * 1024 * 1024

/**
 * Reads a file the user picked, refusing one larger than [max] before it is held.
 *
 * The picker offers every file type on purpose — a `.p12` has no MIME type a picker can be trusted
 * with — so the file is whatever was picked, or whatever was sent to the device. Everything
 * downstream parses these bytes into a certificate store or a JSON document, and this is the only
 * bound before a parser sees them. A file that is too large is refused rather than truncated: half
 * an archive is not a smaller archive.
 *
 * @throws FileTooLargeException when the file is larger than [max].
 */
fun readBounded(input: InputStream, max: Int = MAX_PICKED_FILE_BYTES): ByteArray {
    val bytes = ByteArrayOutputStream()
    val chunk = ByteArray(64 * 1024)
    while (true) {
        val read = input.read(chunk)
        if (read < 0) break
        bytes.write(chunk, 0, read)
        // Checked as it grows and not after: a file past the ceiling is never held, which is the
        // whole of what the ceiling is for.
        if (bytes.size() > max) throw FileTooLargeException(max / (1024 * 1024))
    }
    return bytes.toByteArray()
}

/**
 * A picked file was larger than the ceiling, which is [maxMegabytes] whole megabytes.
 *
 * Its own type so that a screen can name the limit in its own words rather than show this message:
 * the message is for logcat. Still an [IllegalStateException], which is what callers caught before
 * the type existed.
 */
class FileTooLargeException(val maxMegabytes: Int) :
    IllegalStateException("the file is larger than $maxMegabytes MB")

/**
 * A picked file is not an account export this app wrote: not JSON, no integer `formatVersion`, a
 * key derivation or cipher it never uses, an iteration count outside the range, Base64 that does not
 * decode, or a payload that does not have the shape an export has.
 *
 * Beside [FileTooLargeException] because both are what a picked file can turn out to be, and a
 * screen answers both the same way: by naming the file, not the exception. The message is for
 * logcat, and names no class.
 */
class NotAnExportException(message: String, cause: Throwable? = null) : Exception(message, cause)
