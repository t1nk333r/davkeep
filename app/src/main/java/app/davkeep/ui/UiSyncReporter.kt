package app.davkeep.ui

import android.content.Context
import android.provider.CalendarContract
import app.davkeep.R
import app.davkeep.core.ErrorClass
import app.davkeep.sync.AccountSyncReport
import app.davkeep.sync.AccountSyncStatus
import app.davkeep.sync.CollectionOutcome as SyncCollectionOutcome
import app.davkeep.sync.RunEnd
import app.davkeep.sync.StopCause
import app.davkeep.sync.SyncReporter
import app.davkeep.sync.SyncScheduler
import app.davkeep.sync.SyncWiring

/**
 * Records what a run did: the per-Collection status the account screen reads, one entry per
 * Collection and one for the run in the log, and a notification when the failure is one that needs
 * the user.
 *
 * The engine hands over the whole run at once, so nothing here decides severity: the engine knows
 * which classes are terminal and how the run ended. This only translates, from [RunEnd] first,
 * which is why a cancelled run is one line of information rather than a failure, and a Collection
 * that reported the informational class 3 is logged as information.
 *
 * The card and the log say the same sentence about a run, because both come from [runSentence].
 */
internal class UiSyncReporter(context: Context) : SyncReporter {

    private val appContext = context.applicationContext

    override fun onSyncFinished(report: AccountSyncReport) {
        val log = SyncLog(appContext)
        if (report.end == RunEnd.Cancelled) {
            // A cancel says nothing about the server: the card keeps its verdict, nothing notifies
            // or dismisses, and the log gets one line so a gap in the runs is explained.
            log.appendAll(
                listOf(
                    log.entry(
                        account = report.account.name,
                        collectionId = null,
                        summary = text(R.string.log_run_cancelled),
                        errorClass = null,
                        httpStatus = null,
                        method = null,
                        level = SyncLog.Level.INFO,
                        authority = report.authority,
                        end = SyncLog.Ending.CANCELLED,
                    ),
                ),
                runId = report.runId,
            )
            return
        }

        SyncNotifications(appContext).dispatch(report)
        val collections = report.collections.map { outcome ->
            CollectionReport(
                collectionId = outcome.collectionId,
                outcome = collectionOutcome(outcome),
                errorClass = outcome.error?.errorClass,
                summary = outcome.error?.summary ?: collectionNotes(outcome).firstOrNull(),
            )
        }
        SyncStatusStore(appContext).record(
            account = report.account,
            authority = report.authority,
            atMillis = report.finishedAt,
            status = accountStatus(report.status),
            summary = runSentence(report, forLog = false),
            collections = collections,
            // §8's evidence needs to know whether the framework's schedule asked for this run.
            kind = report.kind,
            end = report.end,
        )

        // The whole run in one write, under one time and one run id, so the screen shows it as one
        // row and a run that says what the last one said folds into it.
        val entries = report.collections.map { outcome ->
            log.entry(
                account = report.account.name,
                collectionId = outcome.collectionId,
                summary = outcome.error?.summary
                    ?: collectionNotes(outcome).firstOrNull()
                    ?: text(R.string.log_collection_ok),
                errorClass = outcome.error?.errorClass,
                httpStatus = outcome.error?.httpStatus,
                method = outcome.error?.requestMethod,
                level = collectionLevel(outcome),
                authority = report.authority,
                displayName = outcome.displayName,
                // The classifier observed the handshake on every exchange it read, including the
                // ones that ended well, so this is recorded wherever it exists and never guessed.
                certificateOffered = outcome.error?.certificateOffered,
                written = outcome.written,
                deleted = outcome.deleted,
                uploaded = outcome.uploaded,
                // Unsent edits by why, without the refused ones: the summary says why those stayed.
                pending = outcome.pending,
                unchanged = outcome.unchanged,
                firstBodyLine = outcome.error?.firstBodyLine,
                davCondition = outcome.error?.davCondition,
                cause = logCause(outcome.error?.cause),
                location = outcome.error?.location,
                held = outcome.held,
                undone = outcome.undone,
                heldBack = outcome.heldBack,
                unreadable = outcome.unreadable,
            )
        } + runEntry(log, report)
        log.appendAll(entries, runId = report.runId)
    }

    /**
     * Exactly one run-level entry, so "did this run sync anything" is one line to read.
     *
     * A run that stopped on a Collection's failure carries that Collection's error already, so the
     * run line repeats none of its evidence: only an error outside every Collection is the run's own.
     */
    private fun runEntry(log: SyncLog, report: AccountSyncReport): SyncLog.Entry {
        val runError = report.error?.takeIf { error -> report.collections.none { it.error == error } }
        return log.entry(
            account = report.account.name,
            collectionId = null,
            summary = runSentence(report, forLog = true) ?: text(R.string.log_collection_ok),
            errorClass = runError?.errorClass,
            httpStatus = runError?.httpStatus,
            method = runError?.requestMethod,
            level = runLevel(report),
            authority = report.authority,
            certificateOffered = runError?.certificateOffered,
            written = report.collections.sumOf { it.written },
            deleted = report.collections.sumOf { it.deleted },
            uploaded = report.collections.sumOf { it.uploaded },
            // Without the refused ones, here too. The engine puts the server's version back over a
            // refused edit to an item the server has, so those are not waiting for anything, and
            // the refused count does not say how many were new items it kept. The Collection's
            // refused sentence says what happens to both.
            pending = report.collections.sumOf { it.pending },
            firstBodyLine = runError?.firstBodyLine,
            davCondition = runError?.davCondition,
            cause = logCause(runError?.cause),
            location = runError?.location,
            end = ending(report.end),
            skipped = (report.end as? RunEnd.StoppedEarly)?.skipped,
        )
    }

    /**
     * §5 class 3 is information: it must not mark a Collection failed nor contribute to Partial.
     * Everything else follows the engine's own [SyncCollectionOutcome.failed], which counts an
     * incomplete listing and an edit still on the phone as not finished.
     */
    private fun collectionOutcome(outcome: SyncCollectionOutcome) = when {
        outcome.failed -> CollectionOutcome.FAILED
        outcome.error?.errorClass == ErrorClass.ORIGIN_REFUSED_INFO -> CollectionOutcome.SKIPPED
        else -> CollectionOutcome.OK
    }

    /**
     * A failure is an error. A run that gave up an edit of the user's in favour of the server's, or
     * kept one on the phone for a reason the next sync will not clear, is something to notice:
     * nothing is left to retry, but it is not a quiet success either.
     */
    private fun collectionLevel(outcome: SyncCollectionOutcome): SyncLog.Level = when {
        outcome.failed -> SyncLog.Level.ERROR
        outcome.conflicts.isNotEmpty() ||
            outcome.held.any { (reason, count) -> !reason.clearsOnRetry && count > 0 } ||
            outcome.undone > 0 || outcome.heldBack > 0 || outcome.unreadable > 0 -> SyncLog.Level.WARN
        else -> SyncLog.Level.INFO
    }

    /**
     * What a run has to say about a Collection when no request failed, most important first.
     *
     * The write-side ones come first because they are about the user's own edits: an edit that will
     * be sent next time, the ones held for a reason that will not clear by itself, edits undone,
     * edits the server's copy replaced and edits refused because the Collection is read-only. Then
     * the read side: server copies not applied over an unsent edit, bodies that could not be read, a
     * listing cut short, members listed and not sent, a sync token the server had forgotten, and a
     * Collection the cheap check found unchanged.
     *
     * The first is the Collection's summary; the screen renders the held and counted ones from the
     * entry's own fields, so a summary that is one of them is not said twice.
     */
    private fun collectionNotes(outcome: SyncCollectionOutcome): List<String> = buildList {
        val stuck = outcome.held.filter { (reason, count) -> !reason.clearsOnRetry && count > 0 }
        val retrying = outcome.pending - stuck.values.sum()
        if (retrying > 0) add(quantity(R.plurals.log_collection_pending, retrying))
        noteLines(
            SyncLog.Entry(
                at = null,
                level = SyncLog.Level.INFO,
                kind = SyncLog.Kind.SYNC,
                account = null,
                summary = "",
                held = outcome.held,
                undone = outcome.undone,
                heldBack = outcome.heldBack,
            ),
        ).forEach { add(sentence(words, it)) }
        if (outcome.conflicts.isNotEmpty()) add(quantity(R.plurals.log_collection_conflict, outcome.conflicts.size))
        if (outcome.refused > 0) add(quantity(R.plurals.log_collection_refused, outcome.refused))
        if (outcome.unreadable > 0) add(quantity(R.plurals.log_unreadable, outcome.unreadable))
        if (outcome.truncated) add(text(R.string.log_collection_truncated))
        if (outcome.missing > 0) add(quantity(R.plurals.log_collection_missing, outcome.missing))
        if (outcome.relisted) add(text(R.string.log_collection_relisted))
        // Last, because it is the quiet good news: the cheap check found nothing to fetch.
        if (outcome.unchanged) add(text(R.string.log_unchanged))
    }

    private val words: LogWords by lazy { ResourceLogWords(appContext) }

    private fun text(id: Int, vararg args: Any): String = words.text(id, *args)

    /** A count with its own wording, so no caller has to pass the number twice. */
    private fun quantity(plural: Int, count: Int): String = words.quantity(plural, count, count)

    private fun accountStatus(status: AccountSyncStatus) = when (status) {
        AccountSyncStatus.OK -> AccountStatus.OK
        AccountSyncStatus.PARTIAL -> AccountStatus.PARTIAL
        AccountSyncStatus.FAILED -> AccountStatus.FAILED
    }

    private fun ending(end: RunEnd): SyncLog.Ending = when (end) {
        RunEnd.Finished -> SyncLog.Ending.FINISHED
        RunEnd.Cancelled -> SyncLog.Ending.CANCELLED
        RunEnd.AccountGone -> SyncLog.Ending.ACCOUNT_GONE
        RunEnd.NothingSelected -> SyncLog.Ending.NOTHING_SELECTED
        is RunEnd.StoppedEarly -> SyncLog.Ending.STOPPED_EARLY
    }

    /**
     * The run's own sentence, for the card ([forLog] false) and for the log's run line.
     *
     * How the run ended decides first: a run that stopped early says what stopped it, in the stopping
     * Collection's own words, and adds only how many Collections it never reached. A run that went to
     * the end says how many Collections failed. Only the log has something to say about a clean run
     * (what it sent, or that it synced); the card shows its own "synced" for those, so this is null.
     */
    private fun runSentence(report: AccountSyncReport, forLog: Boolean): String? {
        val failed = report.collections.count { it.failed }
        val total = report.collections.size
        val sent = report.collections.sumOf { it.uploaded }
        val refused = report.collections.sumOf { it.refused }
        return when (val end = report.end) {
            RunEnd.Cancelled -> text(R.string.log_run_cancelled)
            RunEnd.NothingSelected -> text(
                if (report.authority == CalendarContract.AUTHORITY) {
                    R.string.log_nothing_selected_calendar
                } else {
                    R.string.log_nothing_selected_contacts
                },
            )
            RunEnd.AccountGone -> text(R.string.log_run_account_gone)
            is RunEnd.StoppedEarly -> stoppedEarly(report, end, failed, total)
            RunEnd.Finished -> when {
                report.error != null -> report.error.summary
                total > 0 && failed == total -> allFailed(report)
                failed > 0 -> words.quantity(R.plurals.log_run_some_failed, total, failed, total)
                forLog && sent > 0 -> quantity(R.plurals.log_sent, sent)
                // Nothing failed and nothing is left to retry, but edits did not leave the phone:
                // the engine undid the edits to items the server has and kept the new items.
                // A bare "synced" over a contact the user has just made is the silence this app
                // exists to avoid.
                refused > 0 -> quantity(R.plurals.status_detail_refused, refused)
                // A clean run's line is the row's headline, under the outcome word "Synced", so it
                // says what the run did rather than "Synced." again.
                forLog -> cleanRunSentence(report)
                else -> null
            }
        }
    }

    /**
     * What a clean run did, in its most useful sentence: what it wrote or deleted on this phone, or
     * that nothing had changed on the server. "Synced." only when there is nothing more to say.
     */
    private fun cleanRunSentence(report: AccountSyncReport): String {
        val written = report.collections.sumOf { it.written }
        val deleted = report.collections.sumOf { it.deleted }
        return when {
            written > 0 && deleted > 0 -> words.quantity(R.plurals.log_wrote_and_deleted, written, written, deleted)
            written > 0 -> quantity(R.plurals.log_wrote, written)
            deleted > 0 -> quantity(R.plurals.log_deleted, deleted)
            report.collections.isNotEmpty() && report.collections.all { it.unchanged } ->
                text(R.string.log_run_unchanged)
            else -> text(R.string.log_collection_ok)
        }
    }

    /**
     * The stopping Collection's own words (or the run's, when it stopped before any Collection),
     * then the Collections it never reached when there were any, then the one cause no Collection
     * names: the phone's own storage refusing the write.
     */
    private fun stoppedEarly(report: AccountSyncReport, end: RunEnd.StoppedEarly, failed: Int, total: Int): String {
        val cause = report.collections.firstOrNull { it.failed && it.error != null }?.error?.summary
            ?: report.error?.summary
        val parts = listOfNotNull(
            cause,
            // "The other" only when the run reached a Collection before it stopped: a run that
            // stopped before the first one did not sync any of them.
            end.skipped.takeIf { it > 0 }?.let {
                words.quantity(if (total > 0) R.plurals.log_run_skipped else R.plurals.log_run_skipped_all, it, it)
            },
            text(R.string.log_run_storage).takeIf { end.cause == StopCause.LOCAL_STORAGE },
        )
        return when {
            parts.isNotEmpty() -> parts.joinToString(" ")
            total > 0 && failed == total -> allFailed(report)
            else -> words.quantity(R.plurals.log_run_some_failed, total, failed, total)
        }
    }

    /** "The Collection "Contacts" failed." for one, "All 3 Collections failed." for more. */
    private fun allFailed(report: AccountSyncReport): String {
        val total = report.collections.size
        val name = report.collections.first().let { it.displayName ?: it.collectionId }
        return words.quantity(R.plurals.log_run_all_failed, total, total, name)
    }

    /**
     * A run that failed or stopped is an error; a run that only partly worked, or gave up an edit to
     * the server's version, is something to notice; a cancel and a run with nothing selected are
     * information. Class 3 never lands here as a failure, because the engine keeps it out of Partial.
     */
    private fun runLevel(report: AccountSyncReport): SyncLog.Level {
        val failed = report.collections.count { it.failed }
        val total = report.collections.size
        return when (report.end) {
            RunEnd.Cancelled, RunEnd.NothingSelected -> SyncLog.Level.INFO
            RunEnd.AccountGone, is RunEnd.StoppedEarly -> SyncLog.Level.ERROR
            RunEnd.Finished -> when {
                report.error != null || report.status == AccountSyncStatus.FAILED -> SyncLog.Level.ERROR
                total > 0 && failed == total -> SyncLog.Level.ERROR
                report.status == AccountSyncStatus.PARTIAL || failed > 0 -> SyncLog.Level.WARN
                report.collections.any { collectionLevel(it) == SyncLog.Level.WARN } -> SyncLog.Level.WARN
                else -> SyncLog.Level.INFO
            }
        }
    }
}

/**
 * The wiring entry point for the process: installs the reporter the sync engine hands each run to.
 *
 * Idempotent, so the Application class and the screens may both call it; a run that happens in a
 * process where no screen was ever opened is the reason the Application exists.
 */
object UiSyncWiring {

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            SyncWiring.install(context.applicationContext, UiSyncReporter(context.applicationContext))
            SyncScheduler.authorityRetired = { appContext, account, authority ->
                runCatching { SyncStatusStore(appContext).forgetAuthority(account, authority) }
                runCatching { SyncNotifications(appContext).forget(account.name, authority) }
            }
            installed = true
        }
    }
}
