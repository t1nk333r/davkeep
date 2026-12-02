package app.davkeep.ui

import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.security.SecureRandom
import app.davkeep.core.ClientCertificateSource
import app.davkeep.core.CollectionType
import app.davkeep.core.DavAccount
import app.davkeep.core.DavCollection
import app.davkeep.core.DavHeader
import app.davkeep.core.NotAnExportException

/**
 * Every Account in one passphrase-encrypted file, secrets included, through the system file picker.
 *
 * The on-device store is deliberately not portable — ADR-0001 wraps credentials in a Keystore key
 * that a device-to-device restore does not carry over — so this file is the copy that can be
 * carried to another device, and it is the reason the passphrase exists rather than the Keystore.
 *
 * The certificate is carried as far as it can be. An **imported** identity travels whole: the
 * re-wrapped archive and the passphrase that opens it are written beside the Account, so a restored
 * device can present it without the file being picked and opened again. A **KeyChain** identity
 * travels as the alias alone, because that is all this app ever holds — the key stays in the system
 * Keystore of the device that has it, so the alias is restored but resolves to nothing after a
 * restore, which is precisely the failure the imported route exists to fix. What is *not* carried
 * anywhere is the user's own file passphrase: it is used once, at import, and never stored.
 *
 * The envelope is plain JSON so the reader can refuse an unknown `formatVersion` *before* being
 * asked for a passphrase; nothing is guessed from a file, and an unknown version is refused whole.
 * The payload names the key-derivation algorithm and its iteration count so that raising the count
 * later stays readable.
 *
 * The JSON is read and written by [Json] below rather than by org.json. The file is plain JSON either
 * way, and files written by earlier builds through org.json read the same, but a reader of its own is
 * one that runs under a plain JVM test, and one whose every failure this object can turn into
 * [NotAnExportException] rather than an exception type a screen would have to know about.
 */
internal object AccountExport {

    /** Written by this build. Raised from 1 when the imported identity joined the payload. */
    const val FORMAT_VERSION = 2

    /**
     * Versions this build reads. v1 predates the imported identity, so its Accounts simply have no
     * certificate of their own; reading it is not a guess. Refusing it would strand the export a
     * restored device depends on, which is the one file that must survive an upgrade.
     */
    private val READABLE_VERSIONS = setOf(1, FORMAT_VERSION)

    /**
     * The app-held half of an imported identity, verbatim as the CredentialStore holds it: the
     * archive this app re-wrapped, and the passphrase that opens that copy of it. Both rank with a
     * password, so both only ever appear inside the encrypted payload.
     */
    data class ImportedCertificate(val archive: String, val passphrase: String)

    /** One Account, and the imported identity that has to be put back beside it on restore. */
    data class Entry(val account: DavAccount, val importedCertificate: ImportedCertificate?) {
        /**
         * The Account uses an imported certificate and the file holds none for it: it was exported
         * from a phone that could no longer read the archive. It imports, and has to be given its
         * certificate again.
         */
        val certificateMissing: Boolean
            get() = account.certificate == ClientCertificateSource.Imported && importedCertificate == null
    }

    /**
     * PBKDF2-HMAC-SHA1 is the strongest PBKDF2 this app's minimum platform ships; its security
     * here rests on HMAC, and the iteration count, not the hash, is what costs an attacker.
     */
    private const val KDF = "PBKDF2WithHmacSHA1"

    /** The count new files are written with: OWASP's 2023 figure for PBKDF2-HMAC-SHA1. */
    const val ITERATIONS = 1_300_000

    /** What files written before the count was declared, if any were, are read with. */
    private const val LEGACY_ITERATIONS = 210_000

    /**
     * The counts a file may declare. Below, the file was not written by this app, which never wrote
     * fewer; above, a file could make the phone derive a key for minutes before saying anything.
     */
    private val ITERATION_RANGE = 100_000..10_000_000
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12

    /** Written by a format this build does not know. [version] is what the file declared. */
    class UnknownFormatVersionException(val version: Int) :
        Exception("Unknown export format version $version")

    /** Wrong passphrase or a file altered after it was written; GCM cannot tell the two apart. */
    class WrongPassphraseException(cause: Throwable?) :
        Exception("The passphrase does not open this file", cause)

    /**
     * [certificates] holds the app-held half of each imported identity, keyed by Account label —
     * the same key the file's Accounts are keyed on, so an archive cannot land on another Account.
     *
     * [iterations] is for tests that read files written with an older count; every caller of the app
     * writes with [ITERATIONS].
     */
    fun encode(
        accounts: List<DavAccount>,
        certificates: Map<String, ImportedCertificate>,
        passphrase: CharArray,
        iterations: Int = ITERATIONS,
    ): String {
        val salt = randomBytes(SALT_BYTES)
        val iv = randomBytes(IV_BYTES)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key(passphrase, salt, iterations), GCMParameterSpec(TAG_BITS, iv))
        val sealed = cipher.doFinal(payload(accounts, certificates).toByteArray(Charsets.UTF_8))
        val envelope = linkedMapOf<String, Any?>(
            KEY_FORMAT_VERSION to FORMAT_VERSION,
            KEY_KDF to KDF,
            KEY_ITERATIONS to iterations,
            KEY_CIPHER to CIPHER,
            KEY_SALT to base64(salt),
            KEY_IV to base64(iv),
            KEY_PAYLOAD to base64(sealed),
        )
        return Json.write(envelope, pretty = true)
    }

    /**
     * The labels of the Accounts an export of [accounts] carries no certificate for: they use an
     * imported certificate, and [certificates] has no archive for them because this phone could not
     * read it. A KeyChain alias is not listed — the alias travels, and only the key stays behind,
     * which the export's note already says about every one of them.
     */
    fun accountsWithoutCertificate(
        accounts: List<DavAccount>,
        certificates: Map<String, ImportedCertificate>,
    ): List<String> = accounts
        .filter { it.certificate == ClientCertificateSource.Imported && it.label !in certificates }
        .map { it.label }

    /**
     * The Accounts in [file].
     *
     * @throws NotAnExportException when the file is not an export this app wrote.
     * @throws UnknownFormatVersionException when it declares an integer version this build does not
     * read — a newer app wrote it.
     * @throws WrongPassphraseException when [passphrase] does not open it, or it was altered.
     */
    fun decode(file: String, passphrase: CharArray): List<Entry> {
        val envelope = Json.parse(file) as? Map<*, *> ?: throw NotAnExportException("the file is not a JSON object")
        // Read before anything else, and before a passphrase is used: a newer format may name a key
        // derivation or a cipher this build has never heard of, and that is a version to report.
        val version = (envelope[KEY_FORMAT_VERSION] as? Long)
            ?.takeIf { it in 1..Int.MAX_VALUE.toLong() }
            ?.toInt()
            ?: throw NotAnExportException("the file declares no format version")
        if (version !in READABLE_VERSIONS) throw UnknownFormatVersionException(version)
        if (envelope[KEY_KDF] != KDF || envelope[KEY_CIPHER] != CIPHER) {
            throw NotAnExportException("the file names a key derivation or cipher this app does not write")
        }
        val iterations = when (val declared = envelope[KEY_ITERATIONS]) {
            null -> LEGACY_ITERATIONS
            is Long -> declared.takeIf { it in ITERATION_RANGE.first.toLong()..ITERATION_RANGE.last.toLong() }?.toInt()
            else -> null
        } ?: throw NotAnExportException("the file declares an iteration count outside the range this app writes")
        val salt = unBase64(envelope.requireString(KEY_SALT))
        val iv = unBase64(envelope.requireString(KEY_IV))
        val sealed = unBase64(envelope.requireString(KEY_PAYLOAD))
        val cleartext = try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key(passphrase, salt, iterations), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(sealed)
        } catch (e: AEADBadTagException) {
            throw WrongPassphraseException(e)
        } catch (e: GeneralSecurityException) {
            // An IV or salt of a length GCM and PBKDF2 refuse: not a file this app sealed.
            throw NotAnExportException("the file's encryption parameters are not ones this app writes", e)
        } catch (e: IllegalArgumentException) {
            // The same, for an empty salt or IV, which the key and parameter specs refuse unchecked.
            throw NotAnExportException("the file's encryption parameters are not ones this app writes", e)
        }
        val root = Json.parse(String(cleartext, Charsets.UTF_8)) as? Map<*, *>
            ?: throw NotAnExportException("the payload is not a JSON object")
        return try {
            accounts(root, version)
        } catch (e: RuntimeException) {
            // A field of the wrong type, an unknown Collection type or certificate source, half an
            // archive: the payload opened under the right passphrase, but it is not an export's.
            throw NotAnExportException("the payload does not have the shape of an account export", e)
        }
    }

    private fun payload(accounts: List<DavAccount>, certificates: Map<String, ImportedCertificate>): String {
        val array = accounts.map { account ->
            linkedMapOf<String, Any?>().apply {
                put(KEY_LABEL, account.label)
                put(KEY_BASE_URL, account.baseUrl)
                account.certificate?.let { put(KEY_CERTIFICATE, certificate(it)) }
                certificates[account.label]?.let { importedCertificate ->
                    put(KEY_CERTIFICATE_ARCHIVE, importedCertificate.archive)
                    put(KEY_CERTIFICATE_PASSPHRASE, importedCertificate.passphrase)
                }
                account.username?.let { put(KEY_USERNAME, it) }
                // The secret fields are the point of the passphrase.
                account.password?.let { put(KEY_PASSWORD, it) }
                put(
                    KEY_HEADERS,
                    account.headers.map { header ->
                        linkedMapOf<String, Any?>(KEY_HEADER_NAME to header.name, KEY_HEADER_VALUE to header.value)
                    },
                )
                put(
                    KEY_COLLECTIONS,
                    account.collections.map { collection ->
                        linkedMapOf<String, Any?>().apply {
                            put(KEY_COLLECTION_ID, collection.id)
                            put(KEY_COLLECTION_URL, collection.url)
                            put(KEY_COLLECTION_TYPE, collection.type.name)
                            collection.displayName?.let { put(KEY_DISPLAY_NAME, it) }
                            collection.color?.let { put(KEY_COLOR, it) }
                            put(KEY_SELECTED, collection.selected)
                            put(KEY_AVAILABLE, collection.available)
                            put(KEY_PINNED, collection.pinned)
                            // A Collection the user let send edits must still send them after a
                            // restore, and one left read-only must not start writing.
                            put(KEY_WRITABLE, collection.writable)
                        }
                    },
                )
            }
        }
        return Json.write(linkedMapOf(KEY_FORMAT_VERSION to FORMAT_VERSION, KEY_ACCOUNTS to array), pretty = false)
    }

    private fun accounts(root: Map<*, *>, version: Int): List<Entry> {
        val array = root.optList(KEY_ACCOUNTS)
        val entries = ArrayList<Entry>(array.size)
        for (item in array) {
            val account = item.asObject("an Account")
            // Header order is position, not name: two headers may share a name.
            val headerList = account.optList(KEY_HEADERS).map { entry ->
                val header = entry.asObject("a Header")
                DavHeader(header.requireString(KEY_HEADER_NAME), header.optString(KEY_HEADER_VALUE))
            }
            val collectionList = account.optList(KEY_COLLECTIONS).map { entry ->
                val collection = entry.asObject("a Collection")
                DavCollection(
                    id = collection.requireString(KEY_COLLECTION_ID),
                    url = collection.requireString(KEY_COLLECTION_URL),
                    type = CollectionType.valueOf(collection.requireString(KEY_COLLECTION_TYPE)),
                    displayName = collection.optString(KEY_DISPLAY_NAME).takeIf { it.isNotEmpty() },
                    color = (collection[KEY_COLOR] as? Long)?.toInt(),
                    selected = collection.optBoolean(KEY_SELECTED, false),
                    available = collection.optBoolean(KEY_AVAILABLE, true),
                    pinned = collection.optBoolean(KEY_PINNED, false),
                    // Absent from files written before it was exported: read-only is the truth about
                    // them, as it is for the record (AccountRecordJson).
                    writable = collection.optBoolean(KEY_WRITABLE, false),
                )
            }
            entries += Entry(
                account = DavAccount(
                    label = account.requireString(KEY_LABEL),
                    baseUrl = account.requireString(KEY_BASE_URL),
                    headers = headerList,
                    certificate = certificate(account, version),
                    username = account.optString(KEY_USERNAME).takeIf { it.isNotEmpty() },
                    password = account.optString(KEY_PASSWORD).takeIf { it.isNotEmpty() },
                    collections = collectionList,
                ),
                importedCertificate = importedCertificate(account),
            )
        }
        return entries
    }

    /**
     * The Account's certificate as the payload declares it.
     *
     * A v1 file predates the imported identity and named a KeyChain alias under its own key, so that
     * key is read for a v1 file — dropping it would silently turn a configured Account into an
     * unconfigured one. The field is not a guess: it is what this app itself wrote at version 1.
     */
    private fun certificate(account: Map<*, *>, version: Int): ClientCertificateSource? {
        val fields = account[KEY_CERTIFICATE]?.asObject("a certificate")
        if (fields == null) {
            if (version >= FORMAT_VERSION) return null
            return account.optString(KEY_LEGACY_CERT_ALIAS).takeIf { it.isNotEmpty() }
                ?.let { ClientCertificateSource.KeyChainAlias(it) }
        }
        return when (val source = fields.optString(KEY_SOURCE)) {
            SOURCE_KEYCHAIN -> ClientCertificateSource.KeyChainAlias(
                fields.optString(KEY_CERT_ALIAS).takeIf { it.isNotEmpty() }
                    ?: throw NotAnExportException("a KeyChain certificate with no alias"),
            )

            SOURCE_IMPORTED -> ClientCertificateSource.Imported
            // Never guessed: an identity is either one this build knows or the file is refused.
            else -> throw NotAnExportException("a certificate source this app does not write: \"$source\"")
        }
    }

    private fun importedCertificate(account: Map<*, *>): ImportedCertificate? {
        val archive = account.optString(KEY_CERTIFICATE_ARCHIVE)
        val passphrase = account.optString(KEY_CERTIFICATE_PASSPHRASE)
        if (archive.isEmpty() && passphrase.isEmpty()) return null
        // Half an archive is not half an identity: both halves are written, or neither is.
        if (archive.isEmpty() || passphrase.isEmpty()) throw NotAnExportException("an imported certificate is missing a half")
        return ImportedCertificate(archive, passphrase)
    }

    private fun certificate(source: ClientCertificateSource): Map<String, Any?> = when (source) {
        is ClientCertificateSource.KeyChainAlias -> linkedMapOf(KEY_SOURCE to SOURCE_KEYCHAIN, KEY_CERT_ALIAS to source.alias)
        ClientCertificateSource.Imported -> linkedMapOf(KEY_SOURCE to SOURCE_IMPORTED)
    }

    private fun key(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        val secret = try {
            SecretKeyFactory.getInstance(KDF).generateSecret(spec)
        } finally {
            spec.clearPassword()
        }
        // SecretKeySpec keeps a copy of its own, so the one `encoded` hands out is wiped here rather
        // than left for the collector.
        val raw = secret.encoded
        try {
            return SecretKeySpec(raw, "AES")
        } finally {
            raw.fill(0)
        }
    }

    private fun randomBytes(size: Int): ByteArray = ByteArray(size).also { SecureRandom().nextBytes(it) }

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun unBase64(text: String): ByteArray = try {
        Base64.getDecoder().decode(text)
    } catch (e: IllegalArgumentException) {
        throw NotAnExportException("the file holds Base64 that does not decode", e)
    }

    // ------------------------------------------------------------------ field access

    private fun Any?.asObject(what: String): Map<*, *> =
        this as? Map<*, *> ?: throw NotAnExportException("$what is not a JSON object")

    private fun Map<*, *>.requireString(key: String): String =
        this[key] as? String ?: throw NotAnExportException("the field \"$key\" is missing")

    private fun Map<*, *>.optString(key: String): String = this[key] as? String ?: ""

    private fun Map<*, *>.optBoolean(key: String, default: Boolean): Boolean = this[key] as? Boolean ?: default

    private fun Map<*, *>.optList(key: String): List<*> = when (val value = this[key]) {
        null -> emptyList<Any?>()
        is List<*> -> value
        else -> throw NotAnExportException("the field \"$key\" is not a list")
    }

    private const val KEY_FORMAT_VERSION = "formatVersion"
    private const val KEY_KDF = "kdf"
    private const val KEY_ITERATIONS = "iterations"
    private const val KEY_CIPHER = "cipher"
    private const val KEY_SALT = "salt"
    private const val KEY_IV = "iv"
    private const val KEY_PAYLOAD = "payload"
    private const val KEY_ACCOUNTS = "accounts"
    private const val KEY_LABEL = "label"
    private const val KEY_BASE_URL = "baseUrl"
    private const val KEY_CERTIFICATE = "certificate"
    private const val KEY_SOURCE = "source"
    private const val SOURCE_KEYCHAIN = "keychain"
    private const val SOURCE_IMPORTED = "imported"
    private const val KEY_CERT_ALIAS = "alias"
    /** What version 1 called a KeyChain alias, before an Account could hold an identity of its own. */
    private const val KEY_LEGACY_CERT_ALIAS = "certAlias"
    private const val KEY_CERTIFICATE_ARCHIVE = "certificateArchive"
    private const val KEY_CERTIFICATE_PASSPHRASE = "certificatePassphrase"
    private const val KEY_USERNAME = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_HEADERS = "headers"
    private const val KEY_HEADER_NAME = "name"
    private const val KEY_HEADER_VALUE = "value"
    private const val KEY_COLLECTIONS = "collections"
    private const val KEY_COLLECTION_ID = "id"
    private const val KEY_COLLECTION_URL = "url"
    private const val KEY_COLLECTION_TYPE = "type"
    private const val KEY_DISPLAY_NAME = "displayName"
    private const val KEY_COLOR = "color"
    private const val KEY_SELECTED = "selected"
    private const val KEY_AVAILABLE = "available"
    private const val KEY_PINNED = "pinned"
    private const val KEY_WRITABLE = "writable"

    /**
     * RFC 8259 JSON, as far as an export needs it: objects become [LinkedHashMap]s, arrays [List]s,
     * integers [Long]s, other numbers [Double]s.
     *
     * Every failure to read is a [NotAnExportException], and so is nesting deeper than any export
     * has: the file is whatever was picked, and a parser that recursed on it without a bound could
     * be made to overflow the stack.
     */
    private object Json {

        private const val MAX_DEPTH = 32

        fun parse(text: String): Any? {
            val reader = Reader(text)
            val value = reader.value(0)
            reader.skipWhitespace()
            if (!reader.atEnd()) throw NotAnExportException("the file has text after its JSON")
            return value
        }

        fun write(value: Any?, pretty: Boolean): String = StringBuilder().also { write(it, value, pretty, 0) }.toString()

        private fun write(out: StringBuilder, value: Any?, pretty: Boolean, depth: Int) {
            when (value) {
                null -> out.append("null")
                is String -> quote(out, value)
                is Boolean, is Int, is Long -> out.append(value.toString())
                is Map<*, *> -> container(out, '{', '}', value.entries.toList(), pretty, depth) { entry ->
                    quote(out, entry.key.toString())
                    out.append(if (pretty) ": " else ":")
                    write(out, entry.value, pretty, depth + 1)
                }

                is List<*> -> container(out, '[', ']', value, pretty, depth) { write(out, it, pretty, depth + 1) }
                else -> error("no JSON spelling for a ${value::class.java.simpleName}")
            }
        }

        private inline fun <T> container(
            out: StringBuilder,
            open: Char,
            close: Char,
            items: List<T>,
            pretty: Boolean,
            depth: Int,
            item: (T) -> Unit,
        ) {
            out.append(open)
            if (items.isEmpty()) {
                out.append(close)
                return
            }
            for ((index, element) in items.withIndex()) {
                if (index > 0) out.append(',')
                if (pretty) out.append('\n').append("  ".repeat(depth + 1))
                item(element)
            }
            if (pretty) out.append('\n').append("  ".repeat(depth))
            out.append(close)
        }

        private fun quote(out: StringBuilder, text: String) {
            out.append('"')
            for (char in text) {
                when (char) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    else -> if (char < ' ' || char == ' ' || char == ' ') {
                        out.append("\\u").append(String.format(java.util.Locale.ROOT, "%04x", char.code))
                    } else {
                        out.append(char)
                    }
                }
            }
            out.append('"')
        }

        private class Reader(private val text: String) {
            private var at = 0

            fun atEnd(): Boolean = at >= text.length

            fun skipWhitespace() {
                while (at < text.length && text[at] in " \t\r\n") at++
            }

            fun value(depth: Int): Any? {
                if (depth > MAX_DEPTH) fail("nesting deeper than an export has")
                skipWhitespace()
                if (atEnd()) fail("the JSON ends early")
                return when (text[at]) {
                    '{' -> obj(depth)
                    '[' -> array(depth)
                    '"' -> string()
                    't' -> literal("true", true)
                    'f' -> literal("false", false)
                    'n' -> literal("null", null)
                    else -> number()
                }
            }

            private fun obj(depth: Int): Map<String, Any?> {
                val fields = LinkedHashMap<String, Any?>()
                at++
                skipWhitespace()
                if (peek() == '}') {
                    at++
                    return fields
                }
                while (true) {
                    skipWhitespace()
                    if (peek() != '"') fail("a field name is not a string")
                    val key = string()
                    skipWhitespace()
                    expect(':')
                    fields[key] = value(depth + 1)
                    skipWhitespace()
                    when (next()) {
                        ',' -> continue
                        '}' -> return fields
                        else -> fail("an object is not closed")
                    }
                }
            }

            private fun array(depth: Int): List<Any?> {
                val items = ArrayList<Any?>()
                at++
                skipWhitespace()
                if (peek() == ']') {
                    at++
                    return items
                }
                while (true) {
                    items += value(depth + 1)
                    skipWhitespace()
                    when (next()) {
                        ',' -> continue
                        ']' -> return items
                        else -> fail("an array is not closed")
                    }
                }
            }

            private fun string(): String {
                expect('"')
                val out = StringBuilder()
                while (true) {
                    val char = next()
                    when {
                        char == '"' -> return out.toString()
                        char == '\\' -> when (val escape = next()) {
                            '"', '\\', '/' -> out.append(escape)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (at + 4 > text.length) fail("a \\u escape ends early")
                                val code = text.substring(at, at + 4).toIntOrNull(16) ?: fail("a \\u escape is not hex")
                                out.append(code.toChar())
                                at += 4
                            }

                            else -> fail("an unknown escape")
                        }

                        char < ' ' -> fail("a control character inside a string")
                        else -> out.append(char)
                    }
                }
            }

            private fun number(): Any {
                val start = at
                if (peek() == '-') at++
                while (at < text.length && (text[at].isDigit() || text[at] in ".eE+-")) at++
                val token = text.substring(start, at)
                if (token.isEmpty() || token == "-") fail("an unexpected character")
                val integral = token.none { it == '.' || it == 'e' || it == 'E' }
                if (integral) token.toLongOrNull()?.let { return it }
                return token.toDoubleOrNull() ?: fail("a number that does not parse")
            }

            private fun literal(word: String, value: Any?): Any? {
                if (!text.startsWith(word, at)) fail("an unexpected word")
                at += word.length
                return value
            }

            private fun peek(): Char? = text.getOrNull(at)

            private fun next(): Char {
                if (atEnd()) fail("the JSON ends early")
                return text[at++]
            }

            private fun expect(char: Char) {
                if (next() != char) fail("expected '$char'")
            }

            private fun fail(why: String): Nothing = throw NotAnExportException("the file is not valid JSON: $why")
        }
    }
}
