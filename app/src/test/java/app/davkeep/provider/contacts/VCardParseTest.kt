package app.davkeep.provider.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a vCard's `TYPE` values and group members become on the phone, and back.
 *
 * Every type `res/xml/contacts.xml` declares is one an editor offers, so each has to survive an
 * upload and the next fetch as itself: a work fax that comes back as a home fax, or a label typed on
 * the phone that comes back as "other", is an edit the user made and the sync undid.
 */
class VCardParseTest {

    private val now: Instant = Instant.parse("2026-09-22T06:00:00Z")

    @Test
    fun `every phone type the schema declares survives a round trip`() {
        val types = listOf(
            Phone.TYPE_MOBILE,
            Phone.TYPE_HOME,
            Phone.TYPE_WORK,
            Phone.TYPE_FAX_WORK,
            Phone.TYPE_FAX_HOME,
            Phone.TYPE_PAGER,
            Phone.TYPE_MAIN,
            Phone.TYPE_CAR,
            Phone.TYPE_ISDN,
            Phone.TYPE_TTY_TDD,
            Phone.TYPE_OTHER,
        )
        for (type in types) {
            val row = DataRow(Phone.CONTENT_ITEM_TYPE, mapOf(Phone.NUMBER to "+1 555 0100", Phone.TYPE to type.toString()))
            val back = roundTrip(row, Phone.CONTENT_ITEM_TYPE)
            assertEquals("phone type $type", type.toString(), back.values[Phone.TYPE])
            assertNull("phone type $type has no label", back.values[Phone.LABEL])
        }
    }

    @Test
    fun `a custom phone label survives a round trip in its own case`() {
        val row = DataRow(
            Phone.CONTENT_ITEM_TYPE,
            mapOf(Phone.NUMBER to "+1 555 0100", Phone.TYPE to Phone.TYPE_CUSTOM.toString(), Phone.LABEL to "Satellite"),
        )

        val back = roundTrip(row, Phone.CONTENT_ITEM_TYPE)

        assertEquals(Phone.TYPE_CUSTOM.toString(), back.values[Phone.TYPE])
        assertEquals("Satellite", back.values[Phone.LABEL])
    }

    @Test
    fun `every email type the schema declares survives a round trip`() {
        for (type in listOf(Email.TYPE_HOME, Email.TYPE_WORK, Email.TYPE_MOBILE, Email.TYPE_OTHER)) {
            val row = DataRow(Email.CONTENT_ITEM_TYPE, mapOf(Email.ADDRESS to "jane@example.org", Email.TYPE to type.toString()))
            assertEquals("email type $type", type.toString(), roundTrip(row, Email.CONTENT_ITEM_TYPE).values[Email.TYPE])
        }
        val custom = DataRow(
            Email.CONTENT_ITEM_TYPE,
            mapOf(Email.ADDRESS to "jane@example.org", Email.TYPE to Email.TYPE_CUSTOM.toString(), Email.LABEL to "Verein"),
        )
        val back = roundTrip(custom, Email.CONTENT_ITEM_TYPE)
        assertEquals(Email.TYPE_CUSTOM.toString(), back.values[Email.TYPE])
        assertEquals("Verein", back.values[Email.LABEL])
    }

    @Test
    fun `every address type the schema declares survives a round trip`() {
        for (type in listOf(StructuredPostal.TYPE_HOME, StructuredPostal.TYPE_WORK, StructuredPostal.TYPE_OTHER)) {
            val row = DataRow(
                StructuredPostal.CONTENT_ITEM_TYPE,
                mapOf(StructuredPostal.STREET to "Hauptstr. 1", StructuredPostal.TYPE to type.toString()),
            )
            assertEquals(
                "address type $type",
                type.toString(),
                roundTrip(row, StructuredPostal.CONTENT_ITEM_TYPE).values[StructuredPostal.TYPE],
            )
        }
        val custom = DataRow(
            StructuredPostal.CONTENT_ITEM_TYPE,
            mapOf(
                StructuredPostal.STREET to "Hauptstr. 1",
                StructuredPostal.TYPE to StructuredPostal.TYPE_CUSTOM.toString(),
                StructuredPostal.LABEL to "Ferienhaus",
            ),
        )
        val back = roundTrip(custom, StructuredPostal.CONTENT_ITEM_TYPE)
        assertEquals(StructuredPostal.TYPE_CUSTOM.toString(), back.values[StructuredPostal.TYPE])
        assertEquals("Ferienhaus", back.values[StructuredPostal.LABEL])
    }

    /** The upload is read back into the rows, so a label typed on the phone has to come back as itself. */
    @Test
    fun `a custom website label survives a round trip in its own case`() {
        val row = DataRow(
            Website.CONTENT_ITEM_TYPE,
            mapOf(Website.URL to "https://example.org", Website.TYPE to Website.TYPE_CUSTOM.toString(), Website.LABEL to "Portfolio"),
        )

        val back = roundTrip(row, Website.CONTENT_ITEM_TYPE)

        assertEquals(Website.TYPE_CUSTOM.toString(), back.values[Website.TYPE])
        assertEquals("Portfolio", back.values[Website.LABEL])
    }

    @Test
    fun `a website type is decided by the whole set of values`() {
        assertEquals(Website.TYPE_HOMEPAGE, websiteTypeOf(listOf("home")).type)
        assertEquals(Website.TYPE_WORK, websiteTypeOf(listOf("PREF", "WORK")).type)
        assertEquals(Website.TYPE_BLOG, websiteTypeOf(listOf("BLOG")).type)
        assertEquals(Website.TYPE_OTHER, websiteTypeOf(emptyList()).type)
        assertNull(websiteTypeOf(listOf("OTHER")).label)

        val custom = websiteTypeOf(listOf("PREF", "Portfolio"))
        assertEquals(Website.TYPE_CUSTOM, custom.type)
        assertEquals("Portfolio", custom.label)
    }

    /** The type is read from the whole set: the order a server lists the values in means nothing. */
    @Test
    fun `a phone type is decided by the whole set of values`() {
        assertEquals(Phone.TYPE_FAX_WORK, phoneTypeOf(listOf("WORK", "FAX")).type)
        assertEquals(Phone.TYPE_FAX_WORK, phoneTypeOf(listOf("fax", "work")).type)
        assertEquals(Phone.TYPE_FAX_HOME, phoneTypeOf(listOf("HOME", "FAX")).type)
        assertEquals(Phone.TYPE_FAX_HOME, phoneTypeOf(listOf("FAX")).type)
        assertEquals(Phone.TYPE_TTY_TDD, phoneTypeOf(listOf("TEXTPHONE")).type)
        // TEXT says the number takes messages, not what kind of number it is.
        assertEquals(Phone.TYPE_MOBILE, phoneTypeOf(listOf("TEXT", "CELL")).type)
        assertEquals(Phone.TYPE_WORK, phoneTypeOf(listOf("VOICE", "PREF", "WORK")).type)
        assertEquals(Phone.TYPE_OTHER, phoneTypeOf(listOf("TEXT")).type)

        val custom = phoneTypeOf(listOf("PREF", "Satellite"))
        assertEquals(Phone.TYPE_CUSTOM, custom.type)
        assertEquals("Satellite", custom.label)
    }

    /** RFC 6350 names a 4.0 group's members with `MEMBER`, usually as a `urn:uuid:` reference. */
    @Test
    fun `a 4_0 group's MEMBER is read as the bare UID`() {
        val text = listOf(
            "BEGIN:VCARD",
            "VERSION:4.0",
            "KIND:group",
            "FN:Freunde",
            "UID:urn:uuid:group-1",
            "MEMBER:urn:uuid:4d6b0f9e-0000-4000-8000-000000000001",
            "END:VCARD",
        ).joinToString("\r\n", postfix = "\r\n")

        val parsed = parseVCard(text)

        assertNotNull(parsed)
        assertTrue(parsed!!.isGroup)
        assertEquals(listOf("4d6b0f9e-0000-4000-8000-000000000001"), parsed.members)
    }

    /** The parser says nothing to logcat, so malformed input is a plain JVM test like any other. */
    @Test
    fun `input that is not a vCard parses to nothing`() {
        assertNull(parseVCard("not a vCard"))
        assertNull(parseVCard(""))
    }

    @Test
    fun `memberUid takes off the urn prefix in any case and nothing else`() {
        assertEquals("abc", memberUid("urn:uuid:abc"))
        assertEquals("abc", memberUid(" URN:UUID:abc "))
        assertEquals("abc", memberUid("abc"))
    }

    // ------------------------------------------------------------------ fixtures

    /** [row] written into a new contact's vCard, then read back as the fetch would read it. */
    private fun roundTrip(row: DataRow, mimeType: String): DataRow {
        val bytes = patchContact(null, listOf(row), PhotoEdit.Dropped, CategoryEdit(emptyList(), emptySet()), UID, now)
        assertNotNull("a create has bytes", bytes)
        val parsed = parseVCard(bytes!!.text)
        assertNotNull("and they parse back:\n${bytes.text}", parsed)
        return parsed!!.rows.single { it.mimeType == mimeType }
    }

    private companion object {
        const val UID = "1f0d5f2a-0000-4000-8000-000000000002"
    }
}
