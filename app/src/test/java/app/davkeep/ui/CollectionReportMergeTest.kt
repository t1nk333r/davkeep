package app.davkeep.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Contacts and calendars sync as two separate runs, each reporting only its own Collections. These
 * pin the rule that keeps the second from erasing the first: replacing the list made a calendar
 * that had just synced render as "not synced yet", because the contacts run that followed wrote a
 * list it was not in.
 */
class CollectionReportMergeTest {

    private fun report(id: String, outcome: CollectionOutcome = CollectionOutcome.OK) =
        CollectionReport(collectionId = id, outcome = outcome)

    @Test
    fun `a run keeps the Collections it did not report`() {
        val calendar = report("dav-calendar")
        val contacts = report("dav-contacts")

        val merged = mergeCollectionReports(listOf(calendar), listOf(contacts))

        assertEquals(listOf("dav-calendar", "dav-contacts"), merged.map { it.collectionId })
    }

    @Test
    fun `a later answer for the same Collection wins`() {
        val failed = report("dav-contacts", CollectionOutcome.FAILED)
        val ok = report("dav-contacts", CollectionOutcome.OK)

        val merged = mergeCollectionReports(listOf(failed), listOf(ok))

        assertEquals(1, merged.size)
        assertEquals(CollectionOutcome.OK, merged.single().outcome)
    }

    @Test
    fun `a Collection keeps its position so the list does not reshuffle`() {
        val merged = mergeCollectionReports(
            listOf(report("a"), report("b"), report("c")),
            listOf(report("b"), report("d")),
        )

        assertEquals(listOf("a", "b", "c", "d"), merged.map { it.collectionId })
    }

    @Test
    fun `the first run is stored as it came`() {
        val reported = listOf(report("a"), report("b"))

        assertEquals(reported, mergeCollectionReports(emptyList(), reported))
    }

    // ------------------------------------------------------------ records other builds wrote (screens-14)

    @Test
    fun `a stored entry with an error class this build does not know keeps the rest`() {
        val entry = AccountReportJson.collectionReportOf(
            id = "dav-1",
            outcome = "FAILED",
            errorClass = "A_CLASS_FROM_A_LATER_BUILD",
            summary = "The server refused the request.",
        )

        assertEquals(CollectionReport("dav-1", CollectionOutcome.FAILED, null, "The server refused the request."), entry)
    }

    @Test
    fun `a stored entry that names no Collection or an unknown outcome is dropped on its own`() {
        assertNull(AccountReportJson.collectionReportOf(id = "", outcome = "OK", errorClass = "", summary = ""))
        assertNull(AccountReportJson.collectionReportOf(id = "dav-1", outcome = "EXPLODED", errorClass = "", summary = ""))
        // Empty is what org.json hands back for a field that is absent.
        assertEquals(
            CollectionReport("dav-1", CollectionOutcome.OK),
            AccountReportJson.collectionReportOf(id = "dav-1", outcome = "OK", errorClass = "", summary = ""),
        )
    }

    @Test
    fun `a status this build does not know is no status`() {
        assertNull(AccountReportJson.statusOf("ON_FIRE"))
        assertNull(AccountReportJson.statusOf(""))
        assertEquals(AccountStatus.PARTIAL, AccountReportJson.statusOf("PARTIAL"))
    }

    /** A verdict from before success times were stored: an OK or Partial run did succeed, at its last try. */
    @Test
    fun `an older verdict borrows the last try as its success only when it succeeded`() {
        assertEquals(5_000L, AccountReportJson.authorityReportOf("OK", "", 0L, 5_000L)?.lastSuccessAt)
        assertEquals(5_000L, AccountReportJson.authorityReportOf("PARTIAL", "", 0L, 5_000L)?.lastSuccessAt)
        assertNull(AccountReportJson.authorityReportOf("FAILED", "", 0L, 5_000L)?.lastSuccessAt)
        assertEquals(4_000L, AccountReportJson.authorityReportOf("FAILED", "", 4_000L, 5_000L)?.lastSuccessAt)
        assertNull(AccountReportJson.authorityReportOf("ON_FIRE", "", 0L, 5_000L))
    }
}

