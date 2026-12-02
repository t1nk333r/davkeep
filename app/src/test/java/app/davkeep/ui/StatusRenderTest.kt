package app.davkeep.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.R
import app.davkeep.core.CollectionType
import app.davkeep.core.DavCollection

/**
 * What an Account's card says about it, decided without a device: the chip, its colours, and the
 * detail sentence's case. The card used to count every Collection the last report named, including
 * ones the user had turned off, and to report "Not synced yet" or a verdict for an Account with
 * nothing selected at all.
 */
class StatusRenderTest {

    private fun collection(id: String, selected: Boolean = true, available: Boolean = true) = DavCollection(
        id = id,
        url = "https://dav.example.com/$id/",
        type = CollectionType.ADDRESS_BOOK,
        displayName = id,
        color = null,
        selected = selected,
        available = available,
    )

    private fun report(
        vararg outcomes: Pair<String, CollectionOutcome>,
        status: AccountStatus = AccountStatus.OK,
        summary: String? = null,
    ) = AccountReport(
        status = status,
        lastSyncAt = 1L,
        collections = outcomes.map { (id, outcome) -> CollectionReport(id, outcome) },
        authorities = mapOf("com.android.contacts" to AuthorityReport(status, summary)),
    )

    // ------------------------------------------------------------ the chip

    @Test
    fun `a run in progress outranks every recorded verdict`() {
        AccountStatus.values().forEach { status ->
            assertEquals(StatusChip.SYNCING, statusChip(status, syncing = true, deferred = true))
        }
    }

    @Test
    fun `a deferred run shows the waiting chip while nothing is running`() {
        assertEquals(StatusChip.WAITING, statusChip(AccountStatus.FAILED, syncing = false, deferred = true))
    }

    @Test
    fun `each status has its own chip`() {
        assertEquals(StatusChip.SYNCED, statusChip(AccountStatus.OK, syncing = false, deferred = false))
        assertEquals(StatusChip.PARTIAL, statusChip(AccountStatus.PARTIAL, syncing = false, deferred = false))
        assertEquals(StatusChip.FAILED, statusChip(AccountStatus.FAILED, syncing = false, deferred = false))
        assertEquals(
            StatusChip.NEVER_SYNCED,
            statusChip(AccountStatus.NEVER_SYNCED, syncing = false, deferred = false),
        )
    }

    /** The word goes with the colour, so a colour-blind reader loses nothing; two chips must not share one. */
    @Test
    fun `every chip has a word of its own`() {
        val labels = StatusChip.values().map { it.labelResource() }
        assertEquals(labels.size, labels.toSet().size)
    }

    @Test
    fun `only the failures use the error colours`() {
        val failures = StatusChip.values().filter { it.isFailure() }.toSet()
        assertEquals(setOf(StatusChip.FAILED, StatusChip.PARTIAL), failures)
    }

    @Test
    fun `a failure has the error icon and a success has its own`() {
        assertEquals(R.drawable.ic_status_error, StatusChip.FAILED.iconResource())
        assertEquals(R.drawable.ic_status_error, StatusChip.PARTIAL.iconResource())
        assertEquals(R.drawable.ic_status_ok, StatusChip.SYNCED.iconResource())
    }

    // ------------------------------------------------------------ the detail

    @Test
    fun `an Account with nothing selected says how to start, whatever it last reported`() {
        val collections = listOf(collection("a", selected = false), collection("b", available = false))
        val failed = report("a" to CollectionOutcome.FAILED, status = AccountStatus.FAILED)

        assertEquals(StatusDetail.NothingSelected, cardStatus(failed, collections).detail)
        assertEquals(StatusDetail.NothingSelected, cardStatus(null, collections).detail)
    }

    @Test
    fun `a selected Collection with no report yet has not synced`() {
        val status = cardStatus(null, listOf(collection("a")))

        assertEquals(AccountStatus.NEVER_SYNCED, status.status)
        assertEquals(StatusDetail.NeverSynced, status.detail)
    }

    @Test
    fun `a Collection turned off after it failed no longer counts`() {
        val collections = listOf(collection("a"), collection("b", selected = false))
        val last = report(
            "a" to CollectionOutcome.OK,
            "b" to CollectionOutcome.FAILED,
            status = AccountStatus.PARTIAL,
        )

        val status = cardStatus(last, collections)

        assertEquals(AccountStatus.OK, status.status)
        assertEquals(StatusDetail.Ok, status.detail)
    }

    @Test
    fun `some failed of the selected ones is partial, counted over the selected ones only`() {
        val collections = listOf(collection("a"), collection("b"), collection("c", selected = false))
        val last = report(
            "a" to CollectionOutcome.OK,
            "b" to CollectionOutcome.FAILED,
            "c" to CollectionOutcome.FAILED,
            status = AccountStatus.PARTIAL,
        )

        val status = cardStatus(last, collections)

        assertEquals(AccountStatus.PARTIAL, status.status)
        assertEquals(StatusDetail.Partial(failed = 1, total = 2), status.detail)
    }

    @Test
    fun `every selected one failing is a failure`() {
        val collections = listOf(collection("a"), collection("b"))
        val last = report("a" to CollectionOutcome.FAILED, "b" to CollectionOutcome.FAILED, status = AccountStatus.FAILED)

        assertEquals(StatusDetail.Failed(total = 2), cardStatus(last, collections).detail)
    }

    /** A run-level reason is about the run, so counts of zero must not replace it. */
    @Test
    fun `a run-level reason wins over the counts`() {
        val last = report(status = AccountStatus.FAILED, summary = "The proxy sent the request to its sign-in page.")

        val status = cardStatus(last, listOf(collection("a")))

        assertEquals(AccountStatus.FAILED, status.status)
        assertEquals(StatusDetail.Summary("The proxy sent the request to its sign-in page."), status.detail)
    }

    /**
     * An authority with nothing selected no longer runs, so its last failure would never be replaced.
     * The calendar failed, then every calendar was turned off: the address books decide the card.
     */
    @Test
    fun `a failure of an authority with nothing selected no longer decides the card`() {
        val last = AccountReport(
            status = AccountStatus.FAILED,
            lastSyncAt = 1L,
            collections = listOf(CollectionReport("a", CollectionOutcome.OK)),
            summary = "The server asked for a username and password.",
            authorities = mapOf(
                "com.android.contacts" to AuthorityReport(AccountStatus.OK),
                "com.android.calendar" to AuthorityReport(AccountStatus.FAILED, "The server asked for a username and password."),
            ),
        )

        val status = cardStatus(last, listOf(collection("a")))

        assertEquals(AccountStatus.OK, status.status)
        assertEquals(StatusDetail.Ok, status.detail)
    }

    /** The forgotten authority's sentence must not come back through the last run's own summary. */
    @Test
    fun `a forgotten authority's sentence does not survive as the last run's summary`() {
        val record = AccountReport(
            status = AccountStatus.FAILED,
            lastSyncAt = 1L,
            collections = listOf(CollectionReport("a", CollectionOutcome.OK)),
            summary = "The server asked for a username and password.",
            authorities = mapOf(
                "com.android.contacts" to AuthorityReport(AccountStatus.OK),
                "com.android.calendar" to AuthorityReport(AccountStatus.FAILED, "The server asked for a username and password."),
            ),
        )
        val forgotten = record.withAuthorities(setOf("com.android.contacts"))

        assertNull(forgotten.composedSummary)
        assertEquals(AccountStatus.OK, forgotten.composedStatus)
        assertEquals(StatusDetail.Ok, cardStatus(forgotten, listOf(collection("a"))).detail)
    }

    @Test
    fun `a Collection row says a failure in one word`() {
        val failed = CollectionReport("a", CollectionOutcome.FAILED, summary = "The proxy sent the request to its sign-in page.")

        assertEquals(R.string.collection_failed, collectionRowStateResource(collection("a"), failed))
        assertEquals(R.string.collection_gone, collectionRowStateResource(collection("a", available = false), failed))
        assertEquals(R.string.collection_synced, collectionRowStateResource(collection("a"), CollectionReport("a", CollectionOutcome.OK)))
    }

    @Test
    fun `information only is still a success`() {
        val last = report("a" to CollectionOutcome.SKIPPED)

        assertEquals(StatusDetail.Ok, cardStatus(last, listOf(collection("a"))).detail)
    }

    @Test
    fun `last tried shows only beside a failure`() {
        assertTrue(showsLastTried(AccountStatus.FAILED))
        assertTrue(showsLastTried(AccountStatus.PARTIAL))
        assertFalse(showsLastTried(AccountStatus.OK))
        assertFalse(showsLastTried(AccountStatus.NEVER_SYNCED))
    }

    // ------------------------------------------------------------ a Collection's state

    @Test
    fun `an unavailable Collection says so before anything else`() {
        val gone = collection("a", selected = false, available = false)

        assertEquals(R.string.collection_unavailable, collectionStateResource(gone, null))
    }

    /** A report from before the Collection was turned off describes a sync that is no longer happening. */
    @Test
    fun `a deselected Collection reads as not synced, whatever it last reported`() {
        val off = collection("a", selected = false)
        val failed = CollectionReport("a", CollectionOutcome.FAILED, summary = "The server refused the request.")

        assertEquals(R.string.collection_off, collectionStateResource(off, failed))
    }

    @Test
    fun `a selected Collection shows its own outcome`() {
        val on = collection("a")

        assertEquals(R.string.collection_not_synced, collectionStateResource(on, null))
        assertEquals(R.string.collection_synced, collectionStateResource(on, CollectionReport("a", CollectionOutcome.OK)))
        assertNull(
            collectionStateResource(on, CollectionReport("a", CollectionOutcome.FAILED, summary = "It failed.")),
        )
    }
}
