package app.davkeep.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import app.davkeep.sync.RunEnd
import app.davkeep.sync.RunKind
import app.davkeep.sync.StopCause

/**
 * Contacts and calendars run separately, and each writes only its own verdict. These pin the rule
 * that the card reports the worst of them rather than whichever happened to run last: a failing
 * calendar was displayed as "All Collections synced" whenever the contacts run succeeded after it,
 * so the headline contradicted the Collection line printed underneath it.
 */
class AccountReportCompositionTest {

    private fun report(
        status: AccountStatus,
        vararg authorities: Pair<String, AuthorityReport>,
    ) = AccountReport(
        status = status,
        lastSyncAt = 0L,
        collections = emptyList(),
        authorities = authorities.toMap(),
    )

    private fun verdict(status: AccountStatus, summary: String? = null) = AuthorityReport(status, summary)

    @Test
    fun `a failed calendar is not hidden by a contacts run that came after it`() {
        val composed = report(
            status = AccountStatus.OK,
            "com.android.calendar" to verdict(AccountStatus.FAILED),
            "com.android.contacts" to verdict(AccountStatus.OK),
        ).composedStatus

        assertEquals(AccountStatus.FAILED, composed)
    }

    /** The same two runs in the other order must read the same, which is what the bug broke. */
    @Test
    fun `the order the authorities ran in does not change the verdict`() {
        val calendarFirst = report(
            status = AccountStatus.OK,
            "com.android.calendar" to verdict(AccountStatus.FAILED),
            "com.android.contacts" to verdict(AccountStatus.OK),
        ).composedStatus
        val contactsFirst = report(
            status = AccountStatus.OK,
            "com.android.contacts" to verdict(AccountStatus.OK),
            "com.android.calendar" to verdict(AccountStatus.FAILED),
        ).composedStatus

        assertEquals(calendarFirst, contactsFirst)
    }

    /** A failure must clear when its own authority recovers, or the card would lie the other way. */
    @Test
    fun `an authority that recovers stops being reported as failed`() {
        val recovered = report(
            status = AccountStatus.OK,
            "com.android.calendar" to verdict(AccountStatus.OK),
            "com.android.contacts" to verdict(AccountStatus.OK),
        )

        assertEquals(AccountStatus.OK, recovered.composedStatus)
    }

    @Test
    fun `a partial run outranks a clean one but not a failure`() {
        val partialAndOk = report(
            status = AccountStatus.OK,
            "com.android.calendar" to verdict(AccountStatus.PARTIAL),
            "com.android.contacts" to verdict(AccountStatus.OK),
        )
        val failedAndPartial = report(
            status = AccountStatus.OK,
            "com.android.calendar" to verdict(AccountStatus.FAILED),
            "com.android.contacts" to verdict(AccountStatus.PARTIAL),
        )

        assertEquals(AccountStatus.PARTIAL, partialAndOk.composedStatus)
        assertEquals(AccountStatus.FAILED, failedAndPartial.composedStatus)
    }

    /**
     * A record written before the per-authority verdicts existed carries only the top-level fields.
     * Decoding one is not an error, and it must keep rendering what it has.
     */
    @Test
    fun `a record with no per-authority verdicts falls back to its own status`() {
        val legacy = AccountReport(
            status = AccountStatus.PARTIAL,
            lastSyncAt = 0L,
            collections = emptyList(),
            summary = "the run stopped early",
        )

        assertEquals(AccountStatus.PARTIAL, legacy.composedStatus)
        assertEquals("the run stopped early", legacy.composedSummary)
    }

    @Test
    fun `the reported reason is the failing authority's, not the last run's`() {
        val composed = report(
            status = AccountStatus.OK,
            "com.android.contacts" to verdict(AccountStatus.OK, summary = null),
            "com.android.calendar" to verdict(AccountStatus.FAILED, summary = "503 from the server"),
        )

        assertEquals("503 from the server", composed.composedSummary)
    }

    @Test
    fun `a clean run carries no reason to show`() {
        val composed = report(
            status = AccountStatus.OK,
            "com.android.contacts" to verdict(AccountStatus.OK),
            "com.android.calendar" to verdict(AccountStatus.OK),
        )

        assertNull(composed.composedSummary)
    }

    // ------------------------------------------------------------ last synced (screens-4)

    @Test
    fun `last synced is the oldest success of the authorities asked about`() {
        val composed = report(
            status = AccountStatus.OK,
            CONTACTS to AuthorityReport(AccountStatus.OK, lastSuccessAt = 3_000L),
            CALENDAR to AuthorityReport(AccountStatus.OK, lastSuccessAt = 1_000L),
        )

        assertEquals(1_000L, composed.lastSuccessAt(setOf(CONTACTS, CALENDAR)))
        assertEquals(3_000L, composed.lastSuccessAt(setOf(CONTACTS)))
    }

    /** A calendar's success must not stand in for contacts that have never synced. */
    @Test
    fun `an authority that ran and never succeeded leaves nothing to show`() {
        val composed = report(
            status = AccountStatus.FAILED,
            CONTACTS to AuthorityReport(AccountStatus.FAILED, lastSuccessAt = null),
            CALENDAR to AuthorityReport(AccountStatus.OK, lastSuccessAt = 1_000L),
        )

        assertNull(composed.lastSuccessAt(setOf(CONTACTS, CALENDAR)))
    }

    @Test
    fun `an authority that has not run yet says nothing either way`() {
        val composed = report(
            status = AccountStatus.OK,
            CALENDAR to AuthorityReport(AccountStatus.OK, lastSuccessAt = 1_000L),
        )

        assertEquals(1_000L, composed.lastSuccessAt(setOf(CONTACTS, CALENDAR)))
        assertNull(composed.lastSuccessAt(setOf(CONTACTS)))
        assertNull(composed.lastSuccessAt(emptySet()))
    }

    @Test
    fun `a failed run keeps the last success and moves the last try`() {
        val succeeded = mergeRun(
            previous = null,
            authority = CONTACTS,
            atMillis = 1_000L,
            status = AccountStatus.OK,
            summary = null,
            collections = listOf(CollectionReport("dav-1", CollectionOutcome.OK)),
            kind = RunKind.SCHEDULED,
            intervalSeconds = 900L,
        )
        val failed = mergeRun(
            previous = succeeded,
            authority = CONTACTS,
            atMillis = 2_000L,
            status = AccountStatus.FAILED,
            summary = "The server asked for a username and password.",
            collections = listOf(CollectionReport("dav-1", CollectionOutcome.FAILED)),
            kind = RunKind.SCHEDULED,
            end = RunEnd.StoppedEarly(StopCause.CREDENTIALS, skipped = 0),
            intervalSeconds = 900L,
        )!!

        assertEquals(2_000L, failed.lastSyncAt)
        assertEquals(1_000L, failed.lastSuccessAt(setOf(CONTACTS)))
    }

    @Test
    fun `a run that synced no Collection is not a success`() {
        val nothing = mergeRun(
            previous = null,
            authority = CALENDAR,
            atMillis = 1_000L,
            status = AccountStatus.OK,
            summary = null,
            collections = emptyList(),
            kind = RunKind.MANUAL,
            end = RunEnd.NothingSelected,
            intervalSeconds = 900L,
        )!!

        assertNull(nothing.lastSuccessAt(setOf(CALENDAR)))
    }

    @Test
    fun `the record can be narrowed to the Collections still selected`() {
        val composed = AccountReport(
            status = AccountStatus.PARTIAL,
            lastSyncAt = 0L,
            collections = listOf(
                CollectionReport("dav-kept", CollectionOutcome.OK),
                CollectionReport("dav-deselected", CollectionOutcome.FAILED),
            ),
        )

        assertEquals(listOf("dav-kept"), composed.withCollections(setOf("dav-kept", "dav-new")).collections.map { it.collectionId })
    }

    private companion object {
        const val CONTACTS = "com.android.contacts"
        const val CALENDAR = "com.android.calendar"
    }
}
