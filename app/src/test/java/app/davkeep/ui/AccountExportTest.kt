package app.davkeep.ui

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.core.ClientCertificateSource
import app.davkeep.core.CollectionType
import app.davkeep.core.DavAccount
import app.davkeep.core.DavCollection
import app.davkeep.core.DavHeader
import app.davkeep.core.NotAnExportException

/**
 * The export file: what goes in comes back, and a file that is not one is called that.
 *
 * Every field matters on the far side of a restore. A Collection that comes back read-only stops
 * sending the edits the user allowed; one that comes back writable starts writing to a server nobody
 * offered; a Header that loses its twin is a proxy that turns the Account away.
 */
class AccountExportTest {

    private val passphrase = "correct horse battery staple"

    @Test
    fun `an Account whose imported certificate will not open is offered for repair from a file that carries one`() {
        val archive = AccountExport.ImportedCertificate(archive = "MIIKbase64==", passphrase = "generated-passphrase")
        val carried = AccountExport.Entry(IMPORTED_ACCOUNT, archive)

        assertTrue(certificateNeedsRepair(IMPORTED_ACCOUNT, carried) { false })
        assertFalse(certificateNeedsRepair(IMPORTED_ACCOUNT, carried) { true })
        assertFalse(certificateNeedsRepair(IMPORTED_ACCOUNT, AccountExport.Entry(IMPORTED_ACCOUNT, null)) { false })
        assertFalse(certificateNeedsRepair(KEYCHAIN_ACCOUNT, carried) { error("a KeyChain alias is never opened here") })
    }

    @Test
    fun `every field of every Account survives a round trip`() {
        val archive = AccountExport.ImportedCertificate(archive = "MIIKbase64==", passphrase = "generated-passphrase")
        val file = AccountExport.encode(
            listOf(KEYCHAIN_ACCOUNT, IMPORTED_ACCOUNT),
            mapOf(IMPORTED_ACCOUNT.label to archive),
            passphrase.toCharArray(),
            iterations = FAST,
        )

        val entries = AccountExport.decode(file, passphrase.toCharArray())

        assertEquals(
            listOf(
                AccountExport.Entry(KEYCHAIN_ACCOUNT, null),
                AccountExport.Entry(IMPORTED_ACCOUNT, archive),
            ),
            entries,
        )
        assertFalse(entries[1].certificateMissing)
    }

    @Test
    fun `writable flags come back as they went`() {
        val file = AccountExport.encode(listOf(KEYCHAIN_ACCOUNT), emptyMap(), passphrase.toCharArray(), iterations = FAST)

        val collections = AccountExport.decode(file, passphrase.toCharArray()).single().account.collections

        assertEquals(listOf(true, false), collections.map { it.writable })
    }

    @Test
    fun `an imported certificate this phone could not read is named, on both sides`() {
        assertEquals(
            listOf(IMPORTED_ACCOUNT.label),
            AccountExport.accountsWithoutCertificate(listOf(KEYCHAIN_ACCOUNT, IMPORTED_ACCOUNT), emptyMap()),
        )

        val file = AccountExport.encode(listOf(IMPORTED_ACCOUNT), emptyMap(), passphrase.toCharArray(), iterations = FAST)
        assertTrue(AccountExport.decode(file, passphrase.toCharArray()).single().certificateMissing)
    }

    @Test
    fun `new files are written with the current iteration count`() {
        val file = AccountExport.encode(emptyList(), emptyMap(), passphrase.toCharArray())

        assertTrue(file, file.contains("\"iterations\": ${AccountExport.ITERATIONS}"))
        assertEquals(1_300_000, AccountExport.ITERATIONS)
    }

    /** Files written before the count was raised are the ones a restored phone depends on. */
    @Test
    fun `a file written with the old iteration count still opens`() {
        val file = AccountExport.encode(listOf(KEYCHAIN_ACCOUNT), emptyMap(), passphrase.toCharArray(), iterations = 210_000)

        assertEquals(KEYCHAIN_ACCOUNT, AccountExport.decode(file, passphrase.toCharArray()).single().account)
    }

    /** A count the file declares is bounded before a key is derived from it. */
    @Test
    fun `an iteration count outside the range is not an export`() {
        for (iterations in listOf(0, 99_999, 10_000_001, Int.MAX_VALUE)) {
            val file = envelope(iterations = iterations.toString())
            assertThrows("iterations $iterations", NotAnExportException::class.java) {
                AccountExport.decode(file, passphrase.toCharArray())
            }
        }
    }

    /** Version 1 named a KeyChain alias under a key of its own, and that Account must keep it. */
    @Test
    fun `a version 1 file keeps its KeyChain alias`() {
        val payload = """{"formatVersion":1,"accounts":[{"label":"Old","baseUrl":"https:\/\/dav.example.com\/",""" +
            """"certAlias":"dav-client","headers":[{"name":"X-Token","value":"t"}],"collections":[]}]}"""
        val file = sealed(payload, version = 1)

        val account = AccountExport.decode(file, passphrase.toCharArray()).single().account

        assertEquals(ClientCertificateSource.KeyChainAlias("dav-client"), account.certificate)
        assertEquals("https://dav.example.com/", account.baseUrl)
        assertEquals(listOf(DavHeader("X-Token", "t")), account.headers)
    }

    @Test
    fun `a file with no format version is not an export`() {
        assertThrows(NotAnExportException::class.java) {
            AccountExport.decode(envelope(version = null), passphrase.toCharArray())
        }
        assertThrows(NotAnExportException::class.java) {
            AccountExport.decode(envelope(version = "\"2\""), passphrase.toCharArray())
        }
    }

    @Test
    fun `a newer integer version is reported as one`() {
        val refused = assertThrows(AccountExport.UnknownFormatVersionException::class.java) {
            AccountExport.decode(envelope(version = "3"), passphrase.toCharArray())
        }

        assertEquals(3, refused.version)
    }

    @Test
    fun `a key derivation this app never uses is not an export`() {
        assertThrows(NotAnExportException::class.java) {
            AccountExport.decode(envelope(kdf = "PBKDF2WithHmacMD5"), passphrase.toCharArray())
        }
    }

    @Test
    fun `Base64 that does not decode is not an export`() {
        assertThrows(NotAnExportException::class.java) {
            AccountExport.decode(envelope(salt = "***not base64***"), passphrase.toCharArray())
        }
    }

    @Test
    fun `text that is not JSON is not an export`() {
        for (text in listOf("", "not json", "[1, 2]", "{\"formatVersion\": 2", "{\"a\": [[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[1]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]}")) {
            assertThrows(text, NotAnExportException::class.java) {
                AccountExport.decode(text, passphrase.toCharArray())
            }
        }
    }

    @Test
    fun `the wrong passphrase is told apart from the wrong file`() {
        val file = AccountExport.encode(listOf(KEYCHAIN_ACCOUNT), emptyMap(), passphrase.toCharArray(), iterations = FAST)

        assertThrows(AccountExport.WrongPassphraseException::class.java) {
            AccountExport.decode(file, "another passphrase".toCharArray())
        }
    }

    // ------------------------------------------------------------------ fixtures

    /** An envelope with every field this app writes, and any of them replaced. */
    private fun envelope(
        version: String? = "2",
        kdf: String = "PBKDF2WithHmacSHA1",
        iterations: String = FAST.toString(),
        salt: String = Base64.getEncoder().encodeToString(ByteArray(16)),
    ): String {
        val fields = ArrayList<String>()
        version?.let { fields += "\"formatVersion\": $it" }
        fields += "\"kdf\": \"$kdf\""
        fields += "\"iterations\": $iterations"
        fields += "\"cipher\": \"AES/GCM/NoPadding\""
        fields += "\"salt\": \"$salt\""
        fields += "\"iv\": \"${Base64.getEncoder().encodeToString(ByteArray(12))}\""
        fields += "\"payload\": \"${Base64.getEncoder().encodeToString(ByteArray(32))}\""
        return fields.joinToString(",\n  ", prefix = "{\n  ", postfix = "\n}")
    }

    /**
     * [payload] sealed the way the export format is documented, by a writer of the test's own: what a
     * file from an earlier build looks like, which the current writer can no longer produce.
     */
    private fun sealed(payload: String, version: Int): String {
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, FAST, 256)
        val key = SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val encoder = Base64.getEncoder()
        return """{"formatVersion": $version, "kdf": "PBKDF2WithHmacSHA1", "iterations": $FAST, """ +
            """"cipher": "AES/GCM/NoPadding", "salt": "${encoder.encodeToString(salt)}", """ +
            """"iv": "${encoder.encodeToString(iv)}", """ +
            """"payload": "${encoder.encodeToString(cipher.doFinal(payload.toByteArray(Charsets.UTF_8)))}"}"""
    }

    private companion object {
        /** The fewest iterations a file may declare, so the tests derive keys quickly. */
        const val FAST = 100_000

        val KEYCHAIN_ACCOUNT = DavAccount(
            label = "Home \"server\" \\ ünïcode",
            baseUrl = "https://dav.example.com/remote.php/dav/",
            headers = listOf(
                DavHeader("CF-Access-Client-Id", "id.access"),
                // Two Headers may share a name, and each keeps its own value.
                DavHeader("X-Twin", "first"),
                DavHeader("X-Twin", "second\nline"),
            ),
            certificate = ClientCertificateSource.KeyChainAlias("dav-client"),
            username = "jane",
            password = "päss\"word ",
            collections = listOf(
                DavCollection(
                    id = "addressbook-1",
                    url = "https://dav.example.com/remote.php/dav/addressbooks/jane/contacts/",
                    type = CollectionType.ADDRESS_BOOK,
                    displayName = "Contacts",
                    color = -16_776_961,
                    selected = true,
                    available = true,
                    pinned = true,
                    writable = true,
                ),
                DavCollection(
                    id = "calendar-1",
                    url = "https://dav.example.com/remote.php/dav/calendars/jane/personal/",
                    type = CollectionType.CALENDAR,
                    displayName = null,
                    color = null,
                    selected = false,
                    available = false,
                    pinned = false,
                    writable = false,
                ),
            ),
        )

        val IMPORTED_ACCOUNT = DavAccount(
            label = "Work",
            baseUrl = "https://work.example.org/",
            certificate = ClientCertificateSource.Imported,
        )
    }
}
