package app.davkeep.sync

import android.accounts.Account
import android.content.Context
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import app.davkeep.core.AccountStore
import app.davkeep.core.DavAccount
import app.davkeep.core.DavCollection
import app.davkeep.core.DavHttpClientFactory
import app.davkeep.core.SyncErrorClassifier
import app.davkeep.ui.CollectionDiscovery
import app.davkeep.ui.SyncLog
import app.davkeep.ui.logCause

/**
 * §8's re-enumeration, as the sync path reaches it: one walk of the Account's server, and the three
 * things a completed one ends with — the log entry, the merge into what is stored, and the schedule.
 *
 * A seam rather than a method on [SyncEngine] because the walk's log entry, the store write and the
 * schedule all live where the `Context` is, and the engine deliberately has no `Context`: it is
 * constructible with fakes, and [SyncWiring] is what keeps it so.
 *
 * The walk itself is [CollectionDiscovery], reached here the way the settings screen's Check
 * collections reaches it. This is deliberately the same walk over the same merge: there is one
 * answer to what the Account's Collections are, whether it is learned by a button or by the clock.
 */
fun interface CollectionEnumerator {

    /**
     * Walks [davAccount]'s server and, when the walk ran to the end, stores what it found.
     *
     * Its failures are results rather than exceptions: a walk that cannot be made — the client
     * factory, the probe, or a store that refuses the result — is an entry in the log and a null,
     * because the run this was reached from is for the Collections already stored rather than for
     * this walk, and skipping them would trade a traffic problem for a sync that did nothing.
     *
     * A walk that was cancelled is a null too, with nothing logged and the thread's interrupt flag
     * set again. The engine calls this through [walkCancellably], which clears that flag from its IO
     * thread and turns the cancel into a [CancellationException] for the run.
     *
     * @param runId the run this walk belongs to, so its log entry groups with the run's.
     * @return the Account's Collections as the walk left them — a newly discovered one unselected, a
     *   Collection the server no longer lists marked unavailable — or null when there is nothing to
     *   adopt, because the walk did not run to the end or its result was not stored. Null is also
     *   what stops the caller's day from being stamped, so the backoff decides when it tries again.
     */
    fun enumerate(account: Account, davAccount: DavAccount, runId: String): List<DavCollection>?
}

/**
 * Runs [walk], a blocking walk such as [CollectionEnumerator.enumerate], so that cancelling the
 * calling coroutine stops it.
 *
 * The framework's cancel reaches a run as a cancel of its job, not as an interrupt of its thread
 * (see [DavSyncAdapter.onSyncCanceled] for why), and a job cancel alone never reaches a walk that
 * blocks in OkHttp: the walk ran on to the end of its timeouts while the framework had already given
 * up on the run. Here the walk runs on an IO thread that the cancel interrupts, so its next socket
 * read or write fails with an `InterruptedIOException`, the walk returns, and this throws
 * [CancellationException]. The run's own handler then reports the cancel and closes what it opened,
 * exactly as for a cancel met anywhere else, and the run's thread is never interrupted.
 *
 * A walk that finished and stored its result just before the cancel landed still counts:
 * [onFinished] is called with that result before the cancel is rethrown, so the caller can stamp the
 * day and not repeat a walk whose result is already stored.
 */
internal suspend fun <T : Any> walkCancellably(onFinished: (T) -> Unit, walk: () -> T?): T? {
    var finished: T? = null
    try {
        runInterruptible(Dispatchers.IO) { finished = walk() }
    } catch (e: CancellationException) {
        finished?.let(onFinished)
        throw e
    }
    return finished?.also(onFinished)
}

/**
 * §8's walk, reached once a day instead of from a button.
 *
 * The settings screen's sequence, in the settings screen's order: discover, log the walk, and — only
 * for a walk that ran to the end — merge into what is stored and re-apply the schedule. The order is
 * what makes the sequence safe to repeat daily: the log is written before anything is trusted, and
 * the store is not touched by a walk that learned nothing.
 *
 * New Collections arrive unselected, which is [CollectionDiscovery.merge]'s promise and §8's: a
 * calendar that appeared on the server must not start writing into the phone because a timer went
 * off. What the merge does change is the vanished direction — a stored Collection the server no
 * longer lists is marked unavailable rather than deleted, and unavailable Collections are not
 * synced. A walk in which a step failed retires nothing: what it did not see, it cannot say is gone.
 */
internal class DailyEnumeration(
    context: Context,
    private val factory: DavHttpClientFactory,
    private val classifier: SyncErrorClassifier,
    private val store: AccountStore,
) : CollectionEnumerator {

    private val appContext = context.applicationContext

    override fun enumerate(account: Account, davAccount: DavAccount, runId: String): List<DavCollection>? = try {
        walk(account, davAccount, runId)
    } catch (e: Exception) {
        if (isCancellation(e)) {
            // The run is being cancelled, and a walk cut short says nothing about the server. The
            // interrupt is set again because the exception consumed it, and the run reads it next.
            Thread.currentThread().interrupt()
            null
        } else {
            // §8: every attempt is surfaced with its outcome, and a walk that could not make its
            // first request is one of them — otherwise an Account whose server always fails here
            // would simply never enumerate and nothing would say why. The sentence stays plain; the
            // exception's class and the app frame go in the entry's cause, through the log's own
            // redaction, because its message is free text this class did not phrase.
            //
            // "Later" rather than "the next sync": the engine records this as a failed walk, and
            // [EnumerationDue]'s backoff holds the next one back an hour and more, so the next few
            // syncs do not walk at all.
            SyncLog(appContext).appendDiscovery(
                account = davAccount.label,
                level = SyncLog.Level.WARN,
                outcome = "Discovery stopped because of an error. DAVKeep will try again later.",
                steps = emptyList(),
                runId = runId,
                cause = logCause(e),
            )
            null
        }
    }

    private fun walk(account: Account, davAccount: DavAccount, runId: String): List<DavCollection>? {
        val outcome = CollectionDiscovery.discover(
            factory = factory,
            classifier = classifier,
            davAccount = davAccount,
        )
        // Before anything is trusted: one entry per walk, its outcome sentence and every step.
        SyncLog(appContext).appendDiscovery(
            account = davAccount.label,
            level = outcome.logLevel,
            outcome = outcome.summary,
            steps = outcome.notes,
            runId = runId,
        )
        if (!outcome.completed) return null

        // Merged into the list as it is stored at the moment of the write, not the one this run
        // loaded: a checkbox tapped on the settings screen while the walk ran must survive it. The
        // store writes the Collections and nothing else — the header names and the password this
        // walk never read are not touched.
        val update = store.updateCollections(account) { current ->
            CollectionDiscovery.merge(current, outcome.collections, retire = outcome.retiresMissing)
        } ?: return null

        // Only when the walk moved an authority in or out of the syncable set. Rescheduling the
        // authority this run belongs to would cancel this run, and on a day the server's list has
        // not moved there is nothing to apply. A Collection discovered here arrives unselected,
        // which on its own never changes the answer, so a new one costs no reschedule either.
        if (syncableAuthorities(update.before) != syncableAuthorities(update.after)) {
            SyncScheduler.applySelection(appContext, account, update.after)
        }
        return update.after
    }

    /**
     * Whether [e] is the run being cancelled rather than the walk failing. A socket timeout is an
     * `InterruptedIOException` too, and it is a failure: the server did not answer.
     */
    private fun isCancellation(e: Exception): Boolean =
        e is CancellationException || e is InterruptedException ||
            (e is InterruptedIOException && e !is SocketTimeoutException)
}
