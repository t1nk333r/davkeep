package app.davkeep.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §8's re-enumeration cadence: one walk per Account per day, and a backoff for a walk that fails.
 *
 * The decision is a pure function of instants and a count, and it is exercised here for the reason
 * [SyncPreflight.decide] is: what can be wrong is the rule rather than the clock. A rule read
 * backwards — or a stamp trusted when it cannot be explained — would either walk the server on every
 * run or stop walking altogether, and neither is visible in a passing build.
 */
class EnumerationDueTest {

    /** Any instant will do: every test states its distance from it rather than a wall clock. */
    private val now = 1_766_000_000_000L

    private val hour = 60L * 60 * 1000
    private val day = 24 * hour

    /** The decision for a success at [lastSuccess] and nothing tried since. */
    private fun dueAfterSuccess(lastSuccess: Long?): Boolean =
        EnumerationDue.decide(lastSuccess = lastSuccess, lastAttempt = lastSuccess, failures = 0, now = now)

    /** The decision for a walk that has never succeeded, last tried [ago] before now. */
    private fun dueAfterFailures(failures: Int, ago: Long): Boolean =
        EnumerationDue.decide(lastSuccess = null, lastAttempt = now - ago, failures = failures, now = now)

    @Test
    fun `an Account that has never been walked is due`() {
        // The state of a new Account, and of one upgraded from a build that kept no stamp at all.
        // §8 promises a daily enumeration, and unknown is not up to date.
        assertTrue(EnumerationDue.decide(lastSuccess = null, lastAttempt = null, failures = 0, now = now))
    }

    @Test
    fun `a walk from a moment ago is not due`() {
        // The case the stamp exists for: the periodic run that follows a walk by minutes must not
        // walk the server again.
        assertFalse(dueAfterSuccess(now - 60_000))
    }

    @Test
    fun `a walk a second short of a day is not due`() {
        assertFalse(dueAfterSuccess(now - day + 1_000))
    }

    @Test
    fun `a walk exactly a day old is due`() {
        // The boundary is inclusive, so a walk is never held back beyond the day §8 promises.
        assertTrue(dueAfterSuccess(now - day))
    }

    @Test
    fun `a walk from days ago is due`() {
        assertTrue(dueAfterSuccess(now - 7 * day))
    }

    @Test
    fun `a stamp in the future is due, not a reason to stop walking`() {
        // A clock corrected backwards, or userdata restored from a device whose clock ran ahead.
        assertTrue(dueAfterSuccess(now + day))
    }

    @Test
    fun `a stamp of zero is due`() {
        assertTrue(dueAfterSuccess(0L))
    }

    /**
     * A failing walk runs before the run's own sync, so retrying it on every run cost every run its
     * timeouts. The steps are one hour, then two, four, eight and sixteen.
     */
    @Test
    fun `a failed walk waits one hour, then twice as long after each failure`() {
        val steps = listOf(1 to hour, 2 to 2 * hour, 3 to 4 * hour, 4 to 8 * hour, 5 to 16 * hour)
        for ((failures, wait) in steps) {
            assertFalse("$failures failures, a second early", dueAfterFailures(failures, wait - 1_000))
            assertTrue("$failures failures, on time", dueAfterFailures(failures, wait))
        }
    }

    @Test
    fun `the backoff stops at a day`() {
        assertEquals(day, EnumerationDue.retryAfter(6))
        assertEquals(day, EnumerationDue.retryAfter(50))
        assertFalse(dueAfterFailures(failures = 9, ago = day - 1_000))
        assertTrue(dueAfterFailures(failures = 9, ago = day))
    }

    @Test
    fun `a success resets the backoff`() {
        // A success writes its stamp and clears the count, so the next failure starts again at the
        // first step, a day later. The count passed here is what a reset leaves.
        val success = now - day
        assertTrue(EnumerationDue.decide(lastSuccess = success, lastAttempt = success, failures = 0, now = now))
        assertFalse(
            "an hour after a fresh failure, the first step still holds it",
            EnumerationDue.decide(lastSuccess = success, lastAttempt = now - hour + 1_000, failures = 1, now = now),
        )
    }

    @Test
    fun `a future attempt stamp is due`() {
        assertTrue(EnumerationDue.decide(lastSuccess = null, lastAttempt = now + hour, failures = 5, now = now))
    }

    @Test
    fun `a recent success is not due however the attempts went`() {
        assertFalse(EnumerationDue.decide(lastSuccess = now - hour, lastAttempt = now - 2 * day, failures = 3, now = now))
    }
}
