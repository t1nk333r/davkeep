package app.davkeep.provider.calendar

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Grouping the rows a batch touches by the resource each claims.
 *
 * One query per batch replaced one per resource, so this is where a resource is handed the rows it
 * used to look up for itself. Getting it wrong is quiet in both directions: a row not handed over is
 * written again as though it were new, and a row handed to the wrong resource is one that writer may
 * then delete as a duplicate.
 */
class CalendarRowsTest {

    @Test
    fun `a master and its overrides are handed to the resource they name`() {
        val master = row(1, syncId = "/dav/a.ics")
        val override = row(2, originalSyncId = "/dav/a.ics")

        val claimed = rowsByClaim(listOf(master, override), listOf("/dav/a.ics"))

        assertEquals(listOf(master, override), claimed["/dav/a.ics"])
    }

    @Test
    fun `a resource this batch does not name is left out`() {
        val other = row(3, syncId = "/dav/b.ics")

        assertEquals(emptyMap<String, List<CalendarMapper.ExistingRow>>(), rowsByClaim(listOf(other), listOf("/dav/a.ics")))
    }

    /** A row can claim two names, and the per-resource query would have returned it for both. */
    @Test
    fun `a row claiming two names appears under each`() {
        val both = row(4, syncId = "/dav/a.ics", originalSyncId = "/dav/b.ics")

        val claimed = rowsByClaim(listOf(both), listOf("/dav/a.ics", "/dav/b.ics"))

        assertEquals(listOf(both), claimed["/dav/a.ics"])
        assertEquals(listOf(both), claimed["/dav/b.ics"])
    }

    @Test
    fun `a row claiming nothing is dropped`() {
        val orphan = row(5)

        assertEquals(emptyMap<String, List<CalendarMapper.ExistingRow>>(), rowsByClaim(listOf(orphan), listOf("/dav/a.ics")))
    }

    /** The writer takes the first row claiming a name, so the order is what decides which one it reuses. */
    @Test
    fun `rows come back in id order however they were read`() {
        val later = row(9, syncId = "/dav/a.ics")
        val earlier = row(2, syncId = "/dav/a.ics")

        val claimed = rowsByClaim(listOf(later, earlier), listOf("/dav/a.ics"))

        assertEquals(listOf(earlier, later), claimed["/dav/a.ics"])
    }

    /** A parcel carries UTF-16, so the estimate a group is closed on counts every text character twice. */
    @Test
    fun `a resource's parcel cost counts its text twice, and a withheld copy not at all`() {
        val small = event(description = "x".repeat(1_000))
        val smallCost = parcelCost(small, parseResource(small))
        assertEquals(2L * (small.length + "Lunch".length + 1_000) + 1024L, smallCost)

        // Over the cap the copy is not written, so only the columns travel.
        val large = event(description = "y".repeat(SOURCE_CAP_CHARS))
        assertEquals(2L * ("Lunch".length + SOURCE_CAP_CHARS) + 1024L, parcelCost(large, parseResource(large)))
    }

    private fun event(description: String): String = listOf(
        "BEGIN:VCALENDAR",
        "VERSION:2.0",
        "PRODID:-//Example//EN",
        "BEGIN:VEVENT",
        "UID:cost@example.org",
        "DTSTAMP:20250101T120000Z",
        "DTSTART:20250602T080000Z",
        "SUMMARY:Lunch",
        "DESCRIPTION:$description",
        "END:VEVENT",
        "END:VCALENDAR",
    ).joinToString("\r\n", postfix = "\r\n")

    private fun row(id: Long, syncId: String? = null, originalSyncId: String? = null) =
        CalendarMapper.ExistingRow(
            id = id,
            syncId = syncId,
            originalSyncId = originalSyncId,
            originalInstanceTime = null,
            originalAllDay = false,
        )
}
