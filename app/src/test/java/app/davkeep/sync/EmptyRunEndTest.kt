package app.davkeep.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * What a run with no Collection to visit says, once the walk is behind it.
 *
 * "No calendars are turned on" is the answer for the user asking a run that has nothing selected. An
 * upload-only run gets past the pre-flight only with something selected, so its empty list means
 * every selected Collection is read-only, and that sentence would be false.
 */
class EmptyRunEndTest {

    @Test
    fun `the user asking a run with nothing selected is told so`() {
        assertEquals(RunEnd.NothingSelected, emptyRunEnd(manual = true, uploadOnly = false))
    }

    @Test
    fun `a manual upload run with only read-only Collections says nothing`() {
        assertNull(emptyRunEnd(manual = true, uploadOnly = true))
    }

    @Test
    fun `a run nobody asked for says nothing`() {
        assertNull(emptyRunEnd(manual = false, uploadOnly = false))
        assertNull(emptyRunEnd(manual = false, uploadOnly = true))
    }
}
