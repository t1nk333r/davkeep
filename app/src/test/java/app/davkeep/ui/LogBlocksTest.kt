package app.davkeep.ui

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.R
import app.davkeep.core.ErrorClass
import app.davkeep.core.HeldReason

/**
 * Runs as blocks: how two identical runs become one, how lines become a run on screen, and what a
 * run says when it is opened or shared.
 *
 * The words come from a table of resource ids rather than from resources, so what is pinned here is
 * which sentence goes where and with which numbers, not its wording, which the text pass owns.
 */
class LogBlocksTest {

    // ------------------------------------------------------------ the fold (logs-3)

    @Test
    fun `two identical consecutive runs are one block that counts them`() {
        val first = run(at = T0, runId = "00000001")
        val second = run(at = T1, runId = "00000002")

        val folded = LogLines.fold(LogLines.fold(emptyList(), first), second)

        assertEquals(2, folded.size)
        val entries = folded.map { LogLines.decode(it)!! }
        assertTrue(entries.all { it.repeats == 2 })
        assertTrue(entries.all { it.firstAt == T0 })
        assertTrue(entries.all { it.at == T1 })
        assertTrue(entries.all { it.runId == "00000002" })
    }

    @Test
    fun `a third repeat keeps the time of the first`() {
        val folded = listOf(run(T0, "1"), run(T1, "2"), run(T2, "3"))
            .fold(emptyList<String>()) { lines, block -> LogLines.fold(lines, block) }

        val runs = groupRuns(folded.map { LogLines.decode(it)!! })
        assertEquals(1, runs.size)
        assertEquals(3, runs.single().repeats)
        assertEquals(T0, runs.single().firstAt)
        assertEquals(T2, runs.single().at)
    }

    @Test
    fun `runs whose login redirects differ only in the signed query still fold`() {
        val first = run(T0, "1", summary = "Redirected to https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid?kid=a&meta=eyJAAA")
        val second = run(T1, "2", summary = "Redirected to https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid?kid=b&meta=eyJBBB")

        val folded = LogLines.fold(LogLines.fold(emptyList(), first), second)

        assertEquals(2, folded.size)
        assertEquals(2, LogLines.decode(folded.first())!!.repeats)
    }

    @Test
    fun `a run that failed with another class does not fold`() {
        val first = run(T0, "1", errorClass = ErrorClass.PROXY_REJECTED_CREDENTIALS)
        val second = run(T1, "2", errorClass = ErrorClass.ORIGIN_WANTS_CREDENTIALS)

        val folded = LogLines.fold(LogLines.fold(emptyList(), first), second)

        assertEquals(4, folded.size)
        assertTrue(folded.map { LogLines.decode(it)!! }.all { it.repeats == null })
    }

    @Test
    fun `runs that differ only in whether a certificate was offered do not fold`() {
        val first = run(T0, "1", certificateOffered = false)
        val second = run(T1, "2", certificateOffered = true)

        val folded = LogLines.fold(LogLines.fold(emptyList(), first), second)

        assertEquals(4, folded.size)
        assertTrue(folded.map { LogLines.decode(it)!! }.all { it.repeats == null })
    }

    @Test
    fun `a stack frame's line number does not keep two runs apart, its class does`() {
        val first = run(T0, "1", cause = "NullPointerException at CalendarMapper:232")
        val moved = run(T1, "2", cause = "NullPointerException at CalendarMapper:240")
        val elsewhere = run(T2, "3", cause = "NullPointerException at ContactsMapper:240")

        val folded = LogLines.fold(LogLines.fold(emptyList(), first), moved)
        assertEquals(2, folded.size)
        assertEquals(4, LogLines.fold(folded, elsewhere).size)
    }

    @Test
    fun `another Account's run in between does not stop a fold, and the fold moves to the end`() {
        val mine = run(T0, "1")
        val theirs = run(T1, "2", account = "Work")
        val mineAgain = run(T2, "3")

        val folded = listOf(mine, theirs, mineAgain).fold(emptyList<String>()) { lines, block -> LogLines.fold(lines, block) }

        val runs = groupRuns(folded.map { LogLines.decode(it)!! })
        assertEquals(listOf("Work", "Contacts"), runs.map { it.account })
        assertEquals(2, runs.last().repeats)
    }

    @Test
    fun `a run that differs from the last of its own kind is written as itself`() {
        val failing = run(T0, "1")
        val clean = run(T1, "2", level = SyncLog.Level.INFO, errorClass = null, summary = "Synced.")
        val failingAgain = run(T2, "3")

        val folded = listOf(failing, clean, failingAgain).fold(emptyList<String>()) { lines, block -> LogLines.fold(lines, block) }

        // Only the newest block of the same Account and authority is compared, and that was the clean one.
        assertEquals(6, folded.size)
    }

    // ------------------------------------------------------------ grouping (logs-8)

    @Test
    fun `a walk joins the run that carries its id, even with another run written in between`() {
        val walk = entry(T0, kind = SyncLog.Kind.DISCOVERY, authority = null, runId = "R", summary = "Discovery found no Collections.")
        val calendar = entry(T1, authority = CALENDAR, runId = "Q", summary = "Synced.", level = SyncLog.Level.INFO)
        val contacts = entry(T2, authority = CONTACTS, runId = "R", summary = "Synced.", level = SyncLog.Level.INFO)

        val runs = groupRuns(listOf(walk, calendar, contacts))

        assertEquals(2, runs.size)
        assertEquals(CALENDAR, runs[0].authority)
        assertEquals(SyncLog.Kind.SYNC, runs[1].kind)
        assertEquals(1, runs[1].discoveries.size)
        assertEquals(CONTACTS, runs[1].authority)
    }

    @Test
    fun `lines without a run id are one run when one write gave them the same second`() {
        val collection = entry(Instant.parse("2026-12-02T05:02:16.100Z"), collectionId = "dav-1", runId = null)
        val runLine = entry(Instant.parse("2026-12-02T05:02:16.900Z"), runId = null)
        val later = entry(Instant.parse("2026-12-02T05:17:16Z"), runId = null)

        assertEquals(listOf(2, 1), groupRuns(listOf(collection, runLine, later)).map { it.entries.size })
    }

    @Test
    fun `a run that stopped early leads with the Collection's words and adds only what is new`() {
        val failed = entry(T0, collectionId = "dav-1", summary = "The proxy sent the request to its sign-in page.")
        val runLine = entry(
            T0,
            summary = "The proxy sent the request to its sign-in page. DAVKeep did not sync the other 2 Collections.",
            end = SyncLog.Ending.STOPPED_EARLY,
        )

        val run = LogRun(listOf(failed, runLine))

        assertEquals("The proxy sent the request to its sign-in page.", run.headline)
        assertEquals("DAVKeep did not sync the other 2 Collections.", run.runRemark)
        assertTrue(run.failed)
    }

    @Test
    fun `a run that stopped with nothing skipped adds nothing to its headline`() {
        val failed = entry(T0, collectionId = "dav-1", summary = "The server asked for a username and password.")
        val runLine = entry(T0, summary = "The server asked for a username and password.", end = SyncLog.Ending.STOPPED_EARLY)

        assertEquals("", LogRun(listOf(failed, runLine)).runRemark)
    }

    @Test
    fun `a cancelled run is stopped, not failed`() {
        val cancelled = LogRun(listOf(entry(T0, level = SyncLog.Level.INFO, end = SyncLog.Ending.CANCELLED)))

        assertEquals(R.string.log_outcome_stopped, outcomeWord(cancelled))
        assertFalse(cancelled.failed)
    }

    // ------------------------------------------------------------ counts (logs-7)

    @Test
    fun `counts are said only when they are not zero, and absent counts are zero`() {
        assertTrue(countLines(entry(T0, written = 0, deleted = 0)).isEmpty())
        assertTrue(countLines(entry(T0)).isEmpty())

        assertCounted(listOf(R.plurals.log_wrote to intArrayOf(3)), countLines(entry(T0, written = 3, deleted = 0)))
        assertCounted(listOf(R.plurals.log_deleted to intArrayOf(1)), countLines(entry(T0, deleted = 1)))
        assertCounted(
            listOf(R.plurals.log_wrote_and_deleted to intArrayOf(3, 1), R.plurals.log_sent to intArrayOf(2)),
            countLines(entry(T0, written = 3, deleted = 1, uploaded = 2)),
        )
    }

    @Test
    fun `unsent edits are a bare count only on the run line`() {
        assertCounted(listOf(R.plurals.log_waiting to intArrayOf(4)), countLines(entry(T0, pending = 4)))
        assertTrue(countLines(entry(T0, collectionId = "dav-1", pending = 4)).isEmpty())
    }

    @Test
    fun `edits held for a reason that will not clear are said by reason`() {
        val notes = noteLines(
            entry(
                T0,
                collectionId = "dav-1",
                pending = 5,
                held = mapOf(HeldReason.NO_STORED_COPY to 1, HeldReason.OVERSIZE to 2),
                undone = 1,
                heldBack = 3,
                unreadable = 2,
            ),
        )

        assertCounted(
            listOf(
                R.plurals.log_collection_pending to intArrayOf(3),
                R.plurals.log_held_oversize to intArrayOf(2),
                R.plurals.log_undone_meeting to intArrayOf(1),
                R.plurals.log_held_back to intArrayOf(3),
                R.plurals.log_unreadable to intArrayOf(2),
            ),
            notes,
        )
    }

    @Test
    fun `an opened row does not repeat a count its summary already says`() {
        val sent = Words.quantity(R.plurals.log_sent, 2, 2)
        val run = LogRun(listOf(entry(T0, level = SyncLog.Level.INFO, summary = sent, uploaded = 2)))

        assertTrue(runDetails(Words, run).prose.isEmpty())
    }

    // ------------------------------------------------------------ the row

    @Test
    fun `a folded run says since when, with the day when it was another day`() {
        val zone = ZoneOffset.ofHours(3)
        val sameDay = LogRun(listOf(entry(Instant.parse("2026-12-02T05:02:00Z"), repeats = 14, firstAt = Instant.parse("2026-12-02T00:08:00Z"))))
        val overnight = LogRun(listOf(entry(Instant.parse("2026-12-02T05:02:00Z"), repeats = 3, firstAt = Instant.parse("2026-11-30T00:08:00Z"))))

        assertEquals("[${R.plurals.log_repeated}#14|14|03:08]", repeatedLine(Words, sameDay, zone, Locale.US))
        assertEquals("[${R.plurals.log_repeated}#3|3|Mon 03:08]", repeatedLine(Words, overnight, zone, Locale.US))
        assertNull(repeatedLine(Words, LogRun(listOf(entry(T0))), zone, Locale.US))
    }

    @Test
    fun `a folded run that began a week or more ago says the date, not a weekday`() {
        val zone = ZoneOffset.ofHours(3)
        val sixDays = LogRun(listOf(entry(Instant.parse("2026-12-02T05:02:00Z"), repeats = 500, firstAt = Instant.parse("2026-11-26T00:08:00Z"))))
        val eightDays = LogRun(listOf(entry(Instant.parse("2026-12-02T05:02:00Z"), repeats = 960, firstAt = Instant.parse("2026-11-24T00:08:00Z"))))
        val lastYear = LogRun(listOf(entry(Instant.parse("2027-01-03T05:02:00Z"), repeats = 2000, firstAt = Instant.parse("2026-12-24T00:08:00Z"))))

        assertEquals("[${R.plurals.log_repeated}#500|500|Thu 03:08]", repeatedLine(Words, sixDays, zone, Locale.US))
        assertEquals("[${R.plurals.log_repeated}#960|960|24 Nov 03:08]", repeatedLine(Words, eightDays, zone, Locale.US))
        assertEquals("[${R.plurals.log_repeated}#2000|2000|24 Dec 2026 03:08]", repeatedLine(Words, lastYear, zone, Locale.US))
    }

    // ------------------------------------------------------------ the headline (logs-screens-1)

    @Test
    fun `a run that only has something to notice leads with the Collection's note`() {
        val note = "[${R.plurals.log_undone_meeting}#1|1]"
        val undone = entry(T0, level = SyncLog.Level.WARN, collectionId = "dav-1", summary = note, undone = 1)
        val runLine = entry(T0, level = SyncLog.Level.WARN, summary = Words.text(R.string.log_collection_ok), end = SyncLog.Ending.FINISHED)

        val run = LogRun(listOf(undone, runLine))

        assertEquals(R.string.log_outcome_warn, outcomeWord(run))
        assertEquals(note, run.headline)
        assertEquals(note, shownHeadline(Words, run))
        // A bare "Synced." adds nothing under the Collection's own sentence.
        assertNull(shownRemark(Words, run))
        assertFalse(runDetails(Words, run).prose.contains(Words.text(R.string.log_collection_ok)))
    }

    @Test
    fun `a run that has something to notice keeps what its run line says it did`() {
        val note = "[${R.plurals.log_held_back}#1|1]"
        val heldBack = entry(T0, level = SyncLog.Level.WARN, collectionId = "dav-1", summary = note, heldBack = 1)
        val runLine = entry(T0, level = SyncLog.Level.WARN, summary = "Wrote 3 items on this phone.", written = 3, end = SyncLog.Ending.FINISHED)

        val run = LogRun(listOf(heldBack, runLine))

        assertEquals(note, run.headline)
        assertEquals("Wrote 3 items on this phone.", shownRemark(Words, run))
    }

    @Test
    fun `a failed Collection still leads over one with something to notice`() {
        val warn = entry(T0, level = SyncLog.Level.WARN, collectionId = "dav-1", summary = "note")
        val failed = entry(T0, level = SyncLog.Level.ERROR, collectionId = "dav-2", summary = "The server asked for a username and password.")
        val runLine = entry(T0, level = SyncLog.Level.ERROR, summary = "1 of 2 Collections failed.", end = SyncLog.Ending.FINISHED)

        assertEquals("The server asked for a username and password.", LogRun(listOf(warn, failed, runLine)).headline)
    }

    @Test
    fun `a Collection that synced as it should does not take the headline from the run line`() {
        val fine = entry(T0, level = SyncLog.Level.INFO, collectionId = "dav-1", summary = "Synced.")
        val runLine = entry(T0, level = SyncLog.Level.INFO, summary = "Wrote 3 items on this phone.", end = SyncLog.Ending.FINISHED)

        assertEquals("Wrote 3 items on this phone.", LogRun(listOf(fine, runLine)).headline)
    }

    @Test
    fun `days are headed today, yesterday, and by date`() {
        val zone = ZoneId.of("UTC")
        val runs = listOf(
            LogRun(listOf(entry(Instant.parse("2026-12-02T08:00:00Z"), runId = "a"))),
            LogRun(listOf(entry(Instant.parse("2026-12-02T07:00:00Z"), runId = "b"))),
            LogRun(listOf(entry(Instant.parse("2026-12-01T07:00:00Z"), runId = "c"))),
            LogRun(listOf(entry(Instant.parse("2026-11-20T07:00:00Z"), runId = "d"))),
        )

        val items = logItems(Words, runs, { false }, false, Instant.parse("2026-12-02T09:00:00Z"), zone, Locale.US)

        val days = items.filterIsInstance<LogItem.Day>().map { it.label }
        assertEquals(3, days.size)
        assertEquals("[${R.string.log_day_today}]", days[0])
        assertEquals("[${R.string.log_day_yesterday}]", days[1])
        assertTrue(days[2], days[2].contains("November 20"))
        assertEquals(7, items.size)
    }

    // ------------------------------------------------------------ Share (logs-10)

    @Test
    fun `a shared log says which build, what was narrowed, and every run in screen order`() {
        val zone = ZoneOffset.ofHours(3)
        val failed = entry(
            Instant.parse("2026-12-02T05:02:16Z"),
            collectionId = "dav-1",
            displayName = "Contacts",
            summary = "The proxy sent the request to its sign-in page.",
            errorClass = ErrorClass.PROXY_REJECTED_CREDENTIALS,
            httpStatus = 302,
            method = "REPORT",
            certificateOffered = false,
            location = "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid",
            repeats = 14,
            firstAt = Instant.parse("2026-12-02T00:08:00Z"),
        )
        val runLine = entry(
            Instant.parse("2026-12-02T05:02:16Z"),
            summary = "The proxy sent the request to its sign-in page.",
            end = SyncLog.Ending.STOPPED_EARLY,
            repeats = 14,
            firstAt = Instant.parse("2026-12-02T00:08:00Z"),
        )
        val walk = entry(
            Instant.parse("2026-12-02T05:02:14Z"),
            kind = SyncLog.Kind.DISCOVERY,
            authority = null,
            summary = "The proxy sent the request to its sign-in page.",
            steps = listOf("/.well-known/carddav. PROPFIND https://dav.invalid/.well-known/carddav (Depth 0)."),
        )
        val run = groupRuns(listOf(walk, failed, runLine)).single()

        val text = logShareText(
            words = Words,
            versionName = "0.8.0",
            versionCode = 56,
            sharedAt = ZonedDateTime.of(2026, 12, 2, 8, 10, 0, 0, zone),
            runs = listOf(run),
            total = 37,
            filterParts = listOf("p", "a", "s"),
            newestFirst = true,
        )
        val lines = text.lines()

        assertEquals("[${R.string.log_share_header}|0.8.0|56|2026-12-02 08:10 +03:00]", lines[0])
        assertEquals("[${R.plurals.log_share_filtered}#37|1|37|p, a and s]", lines[1])
        assertEquals("", lines[2])
        assertEquals(
            "2026-12-02 08:02:16 +03:00  [${R.string.log_authority_contacts}]  [${R.string.log_outcome_error}]  " +
                "([${R.string.log_account_line}|Contacts])",
            lines[3],
        )
        assertEquals("  The proxy sent the request to its sign-in page.", lines[4])
        assertEquals("  [${R.plurals.log_repeated}#14|14|2026-12-02 03:08 +03:00]", lines[5])
        assertEquals("  [${R.string.log_share_collection_addressbook}|Contacts|The proxy sent the request to its sign-in page.]", lines[6])
        assertTrue(lines.contains("    [${R.string.details_request_status}|REPORT|302]"))
        assertTrue(lines.contains("    [${R.string.details_location}|https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid]"))
        assertTrue(lines.contains("    [${R.string.details_class}|PROXY_REJECTED_CREDENTIALS]"))
        assertTrue(lines.contains("  [${R.string.log_share_discovery}|The proxy sent the request to its sign-in page.]"))
        assertTrue(lines.contains("    /.well-known/carddav. PROPFIND https://dav.invalid/.well-known/carddav (Depth 0)."))
        // The run line carries no evidence of its own, so the Collection's is not printed twice.
        assertEquals(1, lines.count { it.contains("PROXY_REJECTED_CREDENTIALS") })
    }

    @Test
    fun `an unfiltered share counts every run`() {
        val text = logShareText(
            Words, "0.8.0", 56, ZonedDateTime.of(2026, 12, 2, 8, 10, 0, 0, ZoneOffset.UTC),
            runs = listOf(LogRun(listOf(entry(T0)))), total = 1, filterParts = emptyList(), newestFirst = true,
        )

        assertEquals("[${R.plurals.log_share_all}#1|1]", text.lines()[1])
    }

    @Test
    fun `runs that synced nothing are not called synced`() {
        val nothing = LogRun(listOf(entry(T0, level = SyncLog.Level.INFO, summary = "No calendars are turned on, so there was nothing to sync.", end = SyncLog.Ending.NOTHING_SELECTED)))
        val walk = LogRun(listOf(entry(T0, level = SyncLog.Level.INFO, kind = SyncLog.Kind.DISCOVERY, authority = null, summary = "Discovery finished.")))
        val clean = LogRun(listOf(entry(T0, level = SyncLog.Level.INFO, summary = "Wrote 3 items on this phone.", end = SyncLog.Ending.FINISHED)))

        assertEquals(R.string.log_outcome_nothing, outcomeWord(nothing))
        assertEquals(R.string.log_outcome_checked, outcomeWord(walk))
        assertEquals(R.string.log_outcome_ok, outcomeWord(clean))
    }

    @Test
    fun `a clean run's headline is hidden when it only repeats the outcome word`() {
        val run = LogRun(listOf(entry(T0, level = SyncLog.Level.INFO, summary = "[${R.string.log_outcome_ok}].", end = SyncLog.Ending.FINISHED)))

        assertNull(shownHeadline(Words, run))
    }

    @Test
    fun `a walk's line under a sync run does not repeat the word Discovery`() {
        val label = Words.text(R.string.log_kind_discovery)

        assertEquals("$label finished.", discoveryLine(Words, "$label finished."))
        assertEquals("[${R.string.log_share_discovery}|The proxy refused.]", discoveryLine(Words, "The proxy refused."))
    }

    @Test
    fun `a run whose every Collection failed adds no count to their own sentences`() {
        val failed = entry(T0, collectionId = "dav-1", summary = "The server asked for a username and password.")
        val runLine = entry(T0, summary = "The Collection \"Contacts\" failed.", end = SyncLog.Ending.FINISHED)

        assertEquals("", LogRun(listOf(failed, runLine)).runRemark)
    }

    // ------------------------------------------------------------ fixtures

    private object Words : LogWords {
        override fun text(id: Int, vararg args: Any): String = "[$id${args.joinToString("") { "|$it" }}]"

        override fun quantity(id: Int, count: Int, vararg args: Any): String =
            "[$id#$count${args.joinToString("") { "|$it" }}]"
    }

    private fun assertCounted(expected: List<Pair<Int, IntArray>>, actual: List<Pair<Int, IntArray>>) {
        assertEquals(expected.map { it.first }, actual.map { it.first })
        expected.zip(actual).forEach { (want, got) -> assertArrayEquals(want.second, got.second) }
    }

    /** A failed contacts run of one Collection: its line and the run line, as one write encodes them. */
    private fun run(
        at: Instant,
        runId: String,
        account: String = "Contacts",
        level: SyncLog.Level = SyncLog.Level.ERROR,
        errorClass: ErrorClass? = ErrorClass.PROXY_REJECTED_CREDENTIALS,
        summary: String = "The proxy sent the request to its sign-in page.",
        cause: String? = null,
        certificateOffered: Boolean? = null,
    ): List<String> = listOf(
        entry(at, account = account, level = level, collectionId = "dav-1", summary = summary, errorClass = errorClass, httpStatus = 302, method = "REPORT", runId = runId, cause = cause, certificateOffered = certificateOffered),
        entry(at, account = account, level = level, summary = summary, runId = runId, end = SyncLog.Ending.FINISHED),
    ).map { LogLines.encode(it) }

    private fun entry(
        at: Instant,
        account: String = "Contacts",
        level: SyncLog.Level = SyncLog.Level.ERROR,
        kind: SyncLog.Kind = SyncLog.Kind.SYNC,
        authority: String? = CONTACTS,
        collectionId: String? = null,
        displayName: String? = null,
        summary: String = "Synced.",
        errorClass: ErrorClass? = null,
        httpStatus: Int? = null,
        method: String? = null,
        certificateOffered: Boolean? = null,
        runId: String? = "run",
        cause: String? = null,
        written: Int? = null,
        deleted: Int? = null,
        uploaded: Int? = null,
        pending: Int? = null,
        held: Map<HeldReason, Int> = emptyMap(),
        undone: Int? = null,
        heldBack: Int? = null,
        unreadable: Int? = null,
        end: SyncLog.Ending? = null,
        repeats: Int? = null,
        firstAt: Instant? = null,
        location: String? = null,
        steps: List<String> = emptyList(),
    ) = SyncLog.Entry(
        at = at,
        level = level,
        kind = kind,
        account = account,
        summary = summary,
        collectionId = collectionId,
        displayName = displayName,
        authority = authority,
        errorClass = errorClass,
        httpStatus = httpStatus,
        method = method,
        certificateOffered = certificateOffered,
        written = written,
        deleted = deleted,
        uploaded = uploaded,
        pending = pending,
        cause = cause,
        runId = runId,
        steps = steps,
        repeats = repeats,
        firstAt = firstAt,
        end = end,
        held = held,
        undone = undone,
        heldBack = heldBack,
        unreadable = unreadable,
        location = location,
    )

    private companion object {
        const val CONTACTS = "com.android.contacts"
        const val CALENDAR = "com.android.calendar"

        val T0: Instant = Instant.parse("2026-12-02T05:00:00Z")
        val T1: Instant = Instant.parse("2026-12-02T05:15:00Z")
        val T2: Instant = Instant.parse("2026-12-02T05:30:00Z")
    }
}
