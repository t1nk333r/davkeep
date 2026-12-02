package app.davkeep.ui

import java.io.File
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import app.davkeep.core.ErrorClass
import app.davkeep.core.HeldReason

/**
 * The log's own file format: what an entry means after a round trip, and what happens to a line
 * this build did not write.
 *
 * A log is read on a device that may have been upgraded from an older build and may hold a line
 * written by a different one, so the two directions that can silently lose the evidence someone
 * opened the log for — a field not surviving a write, and a foreign line taking the file down with
 * it — are the parts exercised here.
 */
class SyncLogTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `keeps every field of an entry it wrote`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))

        log.append(
            account = "Personal",
            collectionId = "dav-2f1c4a",
            summary = "The server needs a username and password",
            errorClass = ErrorClass.ORIGIN_WANTS_CREDENTIALS,
            httpStatus = 401,
            method = "PROPFIND",
            level = SyncLog.Level.ERROR,
            authority = "com.android.calendar",
            displayName = "Work",
            certificateOffered = false,
            written = 3,
            deleted = 1,
            unchanged = false,
            firstBodyLine = "<error xmlns=\"DAV:\">\tneed-privileges",
            davCondition = "need-privileges",
            cause = "NullPointerException: Attempt to invoke virtual method on a null object reference at CalendarMapper:232",
        )

        val entry = log.read().single()
        assertEquals(SyncLog.Kind.SYNC, entry.kind)
        assertEquals(SyncLog.Level.ERROR, entry.level)
        assertEquals("Personal", entry.account)
        assertEquals("dav-2f1c4a", entry.collectionId)
        assertEquals("Work", entry.displayName)
        assertEquals("com.android.calendar", entry.authority)
        assertEquals("The server needs a username and password", entry.summary)
        assertEquals(ErrorClass.ORIGIN_WANTS_CREDENTIALS, entry.errorClass)
        assertEquals(401, entry.httpStatus)
        assertEquals("PROPFIND", entry.method)
        assertEquals(false, entry.certificateOffered)
        assertEquals(3, entry.written)
        assertEquals(1, entry.deleted)
        assertEquals(false, entry.unchanged)
        // A tab inside a value must not become the next field.
        assertEquals("<error xmlns=\"DAV:\">\tneed-privileges", entry.firstBodyLine)
        assertEquals("need-privileges", entry.davCondition)
        // The cause keeps its class and frame. A message is kept only for the classes whose message
        // cannot carry a secret, and a NullPointerException is not one of them.
        assertEquals("NullPointerException at CalendarMapper:232", entry.cause)
    }

    /**
     * What "was a certificate offered" is worth: it is recorded where the classifier observed it,
     * and left unset where nothing said — a Collection that synced has no such fact.
     */
    @Test
    fun `records whether a certificate was offered only when it was observed`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        log.append(
            account = "Personal",
            collectionId = "dav-1",
            summary = "The server is having trouble",
            errorClass = ErrorClass.SERVER_ERROR,
            httpStatus = 503,
            method = "PROPFIND",
            level = SyncLog.Level.ERROR,
            certificateOffered = true,
        )
        log.append(
            account = "Personal",
            collectionId = "dav-2",
            summary = "ok",
            errorClass = null,
            httpStatus = null,
            method = null,
            level = SyncLog.Level.INFO,
            certificateOffered = null,
            written = 2,
            deleted = 0,
        )

        val entries = log.read()
        assertEquals(true, entries[0].certificateOffered)
        assertNull(entries[1].certificateOffered)
        assertEquals(2, entries[1].written)
    }

    @Test
    fun `holds a discovery walk as one entry with its steps`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        log.appendDiscovery(
            account = "Personal",
            level = SyncLog.Level.WARN,
            outcome = "Discovery found no Collections.",
            steps = listOf(
                "/.well-known/caldav. PROPFIND https://example.invalid/.well-known/caldav (Depth 0). " +
                    "The server answered with status 404.",
                "Base URL as a Collection. PROPFIND https://example.invalid/ (Depth 0). " +
                    "It lists no address book or calendar.",
            ),
            runId = "0badc0de",
        )

        val entry = log.read().single()
        assertEquals(SyncLog.Kind.DISCOVERY, entry.kind)
        assertEquals(SyncLog.Level.WARN, entry.level)
        assertEquals("Personal", entry.account)
        assertEquals("Discovery found no Collections.", entry.summary)
        assertEquals("0badc0de", entry.runId)
        assertEquals(2, entry.steps.size)
        assertTrue(entry.steps[1].startsWith("Base URL as a Collection"))
    }

    /** An older build wrote a walk one note per line; each still reads, as a walk with no steps. */
    @Test
    fun `reads an older build's one-note-per-line walk`() {
        val file = folder.newFile("sync-log.txt")
        file.writeText(
            "v2\tat=2026-01-02T03:04:05Z\tlevel=WARN\tkind=DISCOVERY\taccount=Personal\t" +
                "summary=/.well-known/carddav: PROPFIND https://dav.invalid/.well-known/carddav (Depth 0) \u2192 404\n" +
                "v2\tat=2026-01-02T03:04:05Z\tlevel=WARN\tkind=DISCOVERY\taccount=Personal\t" +
                "summary=base URL as Collection: PROPFIND https://dav.invalid/ (Depth 0) \u2192 404\n",
        )

        val entries = SyncLog(file).read()
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.kind == SyncLog.Kind.DISCOVERY && it.steps.isEmpty() })
        // One walk, so one run on screen.
        assertEquals(1, groupRuns(entries).size)
    }

    /**
     * The shape this build's predecessor wrote: seven fields, two spaces apart. Reading it as
     * nothing would lose the only record of runs that happened before the upgrade.
     */
    @Test
    fun `reads a line in the format this one replaced`() {
        val file = folder.newFile("sync-log.txt")
        file.writeText(
            "2026-01-02T03:04:05Z  Personal  dav-9f31  ORIGIN_WANTS_CREDENTIALS  401  PROPFIND  " +
                "The server needs a username and password\n",
        )

        val entry = SyncLog(file).read().single()
        assertEquals(SyncLog.Kind.SYNC, entry.kind)
        assertEquals(SyncLog.Level.ERROR, entry.level)
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), entry.at)
        assertEquals("Personal", entry.account)
        assertEquals("dav-9f31", entry.collectionId)
        assertEquals(ErrorClass.ORIGIN_WANTS_CREDENTIALS, entry.errorClass)
        assertEquals(401, entry.httpStatus)
        assertEquals("PROPFIND", entry.method)
        assertEquals("The server needs a username and password", entry.summary)
        // Fields that format never had stay unset rather than being invented.
        assertNull(entry.displayName)
        assertNull(entry.certificateOffered)
        assertNull(entry.written)
        assertNull(entry.unchanged)
    }

    /**
     * Class 3 was never a failure, and the old viewer showed it as one: an informational line read
     * back from an older build must not turn into an error.
     */
    @Test
    fun `reads a replaced-format informational line as information`() {
        val file = folder.newFile("sync-log.txt")
        file.writeText(
            "2026-01-02T03:04:05Z  Personal  dav-9f31  ORIGIN_REFUSED_INFO  403  REPORT  " +
                "this collection doesn't support fast sync — using a slower method\n",
        )

        assertEquals(SyncLog.Level.INFO, SyncLog(file).read().single().level)
    }

    @Test
    fun `keeps a line it cannot read without losing the rest`() {
        val file = folder.newFile("sync-log.txt")
        val readable = "v2\tlevel=INFO\tkind=SYNC\taccount=Personal\tsummary=ok"
        file.writeText("not a log line at all\n$readable\n\n")

        val entries = SyncLog(file).read()
        assertEquals(2, entries.size)
        assertEquals(SyncLog.Kind.UNPARSED, entries[0].kind)
        assertEquals("not a log line at all", entries[0].summary)
        assertNull(entries[0].account)
        assertEquals(SyncLog.Kind.SYNC, entries[1].kind)
        assertEquals("Personal", entries[1].account)
    }

    /** Removing an Account removes its entries — and only its entries. */
    @Test
    fun `forgets one account and keeps everything else`() {
        val file = folder.newFile("sync-log.txt")
        val log = SyncLog(file)
        log.append(
            account = "Personal", collectionId = "dav-1", summary = "ok", errorClass = null,
            httpStatus = null, method = null, level = SyncLog.Level.INFO,
        )
        log.append(
            account = "Work", collectionId = "dav-2", summary = "ok", errorClass = null,
            httpStatus = null, method = null, level = SyncLog.Level.INFO,
        )
        // A line this build cannot read names no Account, so it is not this Account's to remove.
        file.writeText(file.readText() + "an older build's line\n")

        log.forget("Personal")

        val entries = SyncLog(file).read()
        assertEquals(2, entries.size)
        assertEquals("Work", entries[0].account)
        assertEquals(SyncLog.Kind.UNPARSED, entries[1].kind)
    }

    /** The cap is what keeps a response body from filling the ring buffer. */
    @Test
    fun `caps the response body line it keeps`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        log.append(
            account = "Personal", collectionId = null, summary = "ok", errorClass = null,
            httpStatus = null, method = null, level = SyncLog.Level.INFO,
            firstBodyLine = "x".repeat(400),
        )

        val body = log.read().single().firstBodyLine
        assertEquals(201, body?.length)
        assertTrue(body!!.endsWith("\u2026"))
    }

    @Test
    fun `round-trips the keys a run of this build writes`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        val entry = log.entry(
            account = "Personal",
            collectionId = "dav-1",
            summary = "Synced.",
            errorClass = null,
            httpStatus = null,
            method = null,
            level = SyncLog.Level.WARN,
            authority = "com.android.calendar",
            uploaded = 2,
            pending = 3,
            end = SyncLog.Ending.STOPPED_EARLY,
            skipped = 2,
            held = mapOf(HeldReason.OVERSIZE to 1, HeldReason.NO_START to 2),
            undone = 1,
            heldBack = 4,
            unreadable = 5,
            location = "https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid",
        )
        log.appendAll(listOf(entry), runId = "a1b2c3d4")

        val read = log.read().single()
        assertEquals("a1b2c3d4", read.runId)
        assertEquals(2, read.uploaded)
        assertEquals(3, read.pending)
        assertEquals(SyncLog.Ending.STOPPED_EARLY, read.end)
        assertEquals(2, read.skipped)
        assertEquals(mapOf(HeldReason.OVERSIZE to 1, HeldReason.NO_START to 2), read.held)
        assertEquals(1, read.undone)
        assertEquals(4, read.heldBack)
        assertEquals(5, read.unreadable)
        assertEquals("https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid", read.location)
        assertNull(read.repeats)
    }

    /** A later build's names are no reason to lose the line: they read as unset. */
    @Test
    fun `ignores keys and names it does not know`() {
        val file = folder.newFile("sync-log.txt")
        file.writeText(
            "v2\tlevel=ERROR\tkind=SYNC\taccount=Personal\tclass=SOMETHING_NEW\tend=Exploded\t" +
                "held=OVERSIZE:2,FROM_THE_FUTURE:1,NO_START:x\tshiny=yes\tsummary=The server refused the request.\n",
        )

        val entry = SyncLog(file).read().single()
        assertEquals(SyncLog.Kind.SYNC, entry.kind)
        assertNull(entry.errorClass)
        assertNull(entry.end)
        assertEquals(mapOf(HeldReason.OVERSIZE to 2), entry.held)
        assertEquals("The server refused the request.", entry.summary)
    }

    /** logs-2: the query of a proxy's login redirect carries a signed token, and never comes back. */
    @Test
    fun `removes the query, fragment and userinfo of every address it stores`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        log.appendDiscovery(
            account = "Personal",
            level = SyncLog.Level.WARN,
            outcome = "Redirected to https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid?kid=abc&meta=eyJhbGciOi.x.y#top",
            steps = listOf("PROPFIND https://user:hunter2@dav.invalid/dav/?token=s3cret (Depth 0)."),
        )

        val entry = log.read().single()
        assertEquals(
            "Redirected to https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid",
            entry.summary,
        )
        assertEquals("PROPFIND https://dav.invalid/dav/ (Depth 0).", entry.steps.single())
        assertFalse(entry.summary.contains('?'))
    }

    /** A line an older build wrote with the query in it is cleaned on the way out. */
    @Test
    fun `cleans an address in a line written before the scrub existed`() {
        val file = folder.newFile("sync-log.txt")
        file.writeText(
            "v2\tlevel=WARN\tkind=DISCOVERY\taccount=Personal\tsummary=base URL as Collection: PROPFIND " +
                "https://dav.invalid/ (Depth 0) \u2192 302 to https://team.cloudflareaccess.com/cdn-cgi/access/login/" +
                "dav.invalid?kid=d0d6&meta=eyJ0eXAiOiJKV1QifQ.e30.sig&redirect_url=%2F, Access denied\n" +
                "2026-01-02T03:04:05Z  Personal  dav-9f31  PROXY_REJECTED_CREDENTIALS  302  REPORT  " +
                "see https://x.invalid/login?meta=eyJ\n",
        )

        val entries = SyncLog(file).read()
        assertTrue(entries.none { it.summary.contains('?') || it.summary.contains("meta=") })
        assertTrue(entries[0].summary.endsWith("https://team.cloudflareaccess.com/cdn-cgi/access/login/dav.invalid Access denied"))
        assertEquals("see https://x.invalid/login", entries[1].summary)
    }

    @Test
    fun `leaves no temporary file behind after a write`() {
        val file = folder.newFile("sync-log.txt")
        val log = SyncLog(file)
        log.append(
            account = "Personal", collectionId = null, summary = "Synced.", errorClass = null,
            httpStatus = null, method = null, level = SyncLog.Level.INFO,
        )
        log.forget("Somebody else")

        assertFalse(java.io.File(file.parentFile, "sync-log.txt.tmp").exists())
        assertEquals(1, log.read().size)
    }

    // ------------------------------------------------------------ logCause (logs-1)

    @Test
    fun `a cause keeps the class names and drops a message that quotes a header value`() {
        val refused = IllegalArgumentException("Unexpected char 0xa0 at 3 in X-Token value: s3cret")
        val cancelled = java.io.IOException("canceled due to java.lang.IllegalArgumentException: ... s3cret", refused)

        val cause = logCause(cancelled)!!

        assertFalse(cause, cause.contains("s3cret"))
        assertTrue(cause, cause.startsWith("IOException, caused by IllegalArgumentException"))
        assertFalse(logCause(refused)!!.contains("s3cret"))
    }

    @Test
    fun `a cause an older build wrote with a header value in it is rebuilt without the message`() {
        val older = "IOException: canceled due to IllegalArgumentException: s3cret <- " +
            "IllegalArgumentException: Unexpected char 0xa0 at 3 in X-Token value: s3cret <- " +
            "UnknownHostException: dav.invalid at DavHttpClient:51"

        val cause = redactCause(older)

        assertFalse(cause, cause.contains("s3cret"))
        assertEquals(
            "IOException, caused by IllegalArgumentException, caused by UnknownHostException: dav.invalid at DavHttpClient:51",
            cause,
        )
    }

    @Test
    fun `a cause keeps the host of a lookup that failed`() {
        val cause = logCause(java.net.UnknownHostException("dav.invalid"))!!

        assertTrue(cause, cause.startsWith("UnknownHostException: dav.invalid"))
    }

    /** Writes from a second thread, which is what a sync running behind the settings screen is. */
    @Test
    fun `keeps entries written concurrently`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        val threads = 4
        val each = 25
        val pool = Executors.newFixedThreadPool(threads)
        try {
            (0 until threads).forEach { thread ->
                pool.execute {
                    repeat(each) { index ->
                        log.append(
                            account = "Personal", collectionId = "dav-$thread-$index", summary = "ok",
                            errorClass = null, httpStatus = null, method = null,
                            level = SyncLog.Level.INFO,
                        )
                    }
                }
            }
            pool.shutdown()
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals(threads * each, log.read().size)
    }

    // ------------------------------------------------------------ a run folds whole (logs-screens-3)

    /**
     * The walk an hour later says what the last one said, and the run after it fails another way.
     * The older run keeps the walk that explained its failure.
     */
    @Test
    fun `a walk that repeats under a run that does not stays with its own run`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        writeRun(log, "00000001", ErrorClass.PROXY_REJECTED_CREDENTIALS)
        writeRun(log, "00000002", ErrorClass.ORIGIN_WANTS_CREDENTIALS)

        val runs = groupRuns(log.read())
        assertEquals(2, runs.size)
        assertEquals(listOf(1, 1), runs.map { it.discoveries.size })
        assertTrue(runs.all { it.kind == SyncLog.Kind.SYNC })
        assertTrue(runs.all { it.repeats == 1 })
    }

    /** The run says the same and the walk does not: two runs, each with its own walk, and no walk on its own. */
    @Test
    fun `a run that repeats under a walk that does not is not folded`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        writeRun(log, "00000001", ErrorClass.PROXY_REJECTED_CREDENTIALS, walkSteps = listOf("Step one."))
        writeRun(log, "00000002", ErrorClass.PROXY_REJECTED_CREDENTIALS, walkSteps = listOf("Step one.", "Step two."))

        val runs = groupRuns(log.read())
        assertEquals(2, runs.size)
        assertTrue(runs.all { it.kind == SyncLog.Kind.SYNC })
        assertEquals(listOf(listOf("Step one."), listOf("Step one.", "Step two.")), runs.map { run -> run.discoveries.single().steps })
    }

    @Test
    fun `a run and its walk that both repeat fold as one`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        writeRun(log, "00000001", ErrorClass.PROXY_REJECTED_CREDENTIALS)
        writeRun(log, "00000002", ErrorClass.PROXY_REJECTED_CREDENTIALS)

        val entries = log.read()
        assertEquals(3, entries.size)
        val run = groupRuns(entries).single()
        assertEquals(2, run.repeats)
        assertEquals(1, run.discoveries.size)
        assertTrue(entries.all { it.runId == "00000002" && it.repeats == 2 })
    }

    @Test
    fun `a run without a walk does not fold into the run that had one, and later runs fold among themselves`() {
        val log = SyncLog(folder.newFile("sync-log.txt"))
        writeRun(log, "00000001", ErrorClass.PROXY_REJECTED_CREDENTIALS)
        writeRun(log, "00000002", ErrorClass.PROXY_REJECTED_CREDENTIALS, walkSteps = null)
        writeRun(log, "00000003", ErrorClass.PROXY_REJECTED_CREDENTIALS, walkSteps = null)

        val runs = groupRuns(log.read())
        assertEquals(2, runs.size)
        assertEquals(listOf(1, 0), runs.map { it.discoveries.size })
        assertEquals(listOf(1, 2), runs.map { it.repeats })
    }

    /** One contacts run as the engine writes it: the walk first when there is one, then the run's lines. */
    private fun writeRun(log: SyncLog, runId: String, errorClass: ErrorClass, walkSteps: List<String>? = listOf("Step one.")) {
        if (walkSteps != null) {
            log.appendDiscovery(
                account = "Personal",
                level = SyncLog.Level.WARN,
                outcome = "The proxy sent the request to its sign-in page.",
                steps = walkSteps,
                runId = runId,
            )
        }
        val summary = "The proxy sent the request to its sign-in page."
        log.appendAll(
            listOf(
                log.entry(
                    account = "Personal", collectionId = "dav-1", summary = summary, errorClass = errorClass,
                    httpStatus = 302, method = "REPORT", level = SyncLog.Level.ERROR, authority = CONTACTS,
                ),
                log.entry(
                    account = "Personal", collectionId = null, summary = summary, errorClass = null,
                    httpStatus = null, method = null, level = SyncLog.Level.ERROR, authority = CONTACTS,
                    end = SyncLog.Ending.STOPPED_EARLY,
                ),
            ),
            runId = runId,
        )
    }

    private companion object {
        const val CONTACTS = "com.android.contacts"
    }
}
