package app.davkeep.sync

import org.junit.Assert.assertEquals
import org.junit.Test
import app.davkeep.core.ErrorClass
import app.davkeep.core.SyncError

/**
 * How a run that reached its Collections ended, and how many it left unvisited.
 *
 * The count is what the log turns into "DAVKeep did not sync the other 2 Collections.", so it must
 * not count the Collection that stopped the run: that one's own error is the explanation, and a run
 * with one Collection that failed skipped nothing.
 */
class RunEndTest {

    private fun outcome(id: String, errorClass: ErrorClass? = null) = CollectionOutcome(
        collectionId = id,
        error = errorClass?.let {
            SyncError(
                errorClass = it,
                summary = "summary",
                httpStatus = 302,
                firstBodyLine = null,
                certificateOffered = false,
                requestMethod = "REPORT",
            )
        },
    )

    @Test
    fun `an aborting error on the only Collection skips nothing`() {
        assertEquals(
            RunEnd.StoppedEarly(StopCause.CREDENTIALS, skipped = 0),
            runEndAfter(eligible = 1, outcomes = listOf(outcome("books", ErrorClass.PROXY_REJECTED_CREDENTIALS))),
        )
    }

    @Test
    fun `an aborting error on the first of three skips the other two`() {
        assertEquals(
            RunEnd.StoppedEarly(StopCause.CREDENTIALS, skipped = 2),
            runEndAfter(eligible = 3, outcomes = listOf(outcome("books", ErrorClass.ORIGIN_WANTS_CREDENTIALS))),
        )
    }

    @Test
    fun `a failure that does not abort lets the run finish`() {
        assertEquals(
            RunEnd.Finished,
            runEndAfter(
                eligible = 2,
                outcomes = listOf(outcome("books", ErrorClass.TRANSPORT_FAILURE), outcome("work")),
            ),
        )
    }

    @Test
    fun `a run where every Collection was reached finished`() {
        assertEquals(RunEnd.Finished, runEndAfter(eligible = 2, outcomes = listOf(outcome("a"), outcome("b"))))
    }

    @Test
    fun `the skipped count never goes below zero`() {
        assertEquals(0, skippedAfter(eligible = 1, reached = 2))
        assertEquals(1, skippedAfter(eligible = 3, reached = 2))
    }
}
