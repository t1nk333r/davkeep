package app.davkeep.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.core.CollectionType
import app.davkeep.core.DavCollection
import app.davkeep.core.ErrorClass
import app.davkeep.core.HeldReason
import app.davkeep.core.SyncError

/**
 * When a Collection counts as finished.
 *
 * This flag is what the account card reads as Partial and what the log line reads as an error, so it
 * is the one place where "no request failed" and "the Collection is done" are told apart. A change
 * still on the phone is not done, whether or not the listing was perfect; a conflict is done,
 * because the row was given up and the same run fetched the server's version onto it.
 */
class CollectionOutcomeTest {

    private fun outcome(
        missing: Int = 0,
        truncated: Boolean = false,
        pending: Int = 0,
        conflicts: List<String> = emptyList(),
        errorClass: ErrorClass? = null,
        held: Map<HeldReason, Int> = emptyMap(),
        undone: Int = 0,
        heldBack: Int = 0,
        unreadable: Int = 0,
    ) = CollectionOutcome(
        collectionId = "books",
        error = errorClass?.let {
            SyncError(
                errorClass = it,
                summary = "summary",
                httpStatus = null,
                firstBodyLine = null,
                certificateOffered = false,
                requestMethod = null,
            )
        },
        pending = pending,
        conflicts = conflicts,
        missing = missing,
        truncated = truncated,
        held = held,
        undone = undone,
        heldBack = heldBack,
        unreadable = unreadable,
    )

    @Test
    fun `a change that did not leave the phone leaves the Collection unfinished`() {
        // Neither the listing nor the card may read as "synced" while the phone is still holding
        // something the user changed.
        assertTrue(outcome(pending = 1).failed)
    }

    @Test
    fun `a conflict is reported without failing the Collection`() {
        // Nothing is left to retry, and nothing about the server is unknown: the difference between
        // "come back" and "this is what the server has".
        assertFalse(outcome(conflicts = listOf("/books/main/x.vcf")).failed)
    }

    @Test
    fun `an informational class still does not fail a Collection`() {
        // §5 class 3 is the server answering; the read-only backstop's replacement must not turn it
        // into a failure now that writes exist as well.
        assertFalse(outcome(errorClass = ErrorClass.ORIGIN_REFUSED_INFO).failed)
    }

    @Test
    fun `a listing that left something unfetched still fails the Collection`() {
        assertTrue(outcome(missing = 1).failed)
        assertTrue(outcome(truncated = true).failed)
    }

    @Test
    fun `a held change fails the Collection through pending, whatever its reason`() {
        // The reasons say why; pending is still what counts every edit that did not leave.
        assertTrue(outcome(pending = 1, held = mapOf(HeldReason.OVERSIZE to 1)).failed)
    }

    @Test
    fun `an undone change does not fail the Collection`() {
        // A meeting edit undone has the server's version back on the phone: nothing is left to send.
        assertFalse(outcome(undone = 2).failed)
    }

    @Test
    fun `the new counts default to nothing and survive the internal constructor`() {
        val collection = DavCollection(
            id = "books",
            url = "https://dav.invalid/books/",
            type = CollectionType.ADDRESS_BOOK,
            displayName = "Contacts",
            color = null,
        )

        val built = CollectionOutcome(
            collection,
            held = mapOf(HeldReason.NO_STORED_COPY to 1),
            undone = 1,
            heldBack = 2,
            unreadable = 3,
        )

        assertEquals("Contacts", built.displayName)
        assertEquals(mapOf(HeldReason.NO_STORED_COPY to 1), built.held)
        assertEquals(1, built.undone)
        assertEquals(2, built.heldBack)
        assertEquals(3, built.unreadable)
        assertEquals(emptyMap<HeldReason, Int>(), CollectionOutcome(collectionId = "x").held)
    }
}
