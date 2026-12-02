package app.davkeep.sync

import android.accounts.Account
import android.content.AbstractThreadedSyncAdapter
import android.content.ContentProviderClient
import android.content.Context
import android.content.SyncResult
import android.os.Bundle
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking

/**
 * Runs one sync for one authority on the thread the framework gives it.
 *
 * Scheduling, backing off and cancelling are the framework's, not this class's: a run is started
 * when asked and stopped when told, and nothing here retries.
 *
 * [extras] is handed to the engine unchanged because it is the only place a run can learn that the
 * user started it: §8 lets a manual sync bypass the app's own constraints, and this call is where
 * the framework's request becomes that run.
 */
class DavSyncAdapter(
    context: Context,
    private val authority: String,
) : AbstractThreadedSyncAdapter(context.applicationContext, AUTO_INITIALIZE, ALLOW_PARALLEL_SYNCS) {

    private val appContext: Context = context.applicationContext

    /**
     * The run in progress, or null between runs.
     *
     * One per run, installed when the run starts and dropped when it ends. A single flag for the
     * adapter's lifetime stayed set after the first cancel, so every later run on the same adapter
     * stopped at its first check and reported itself cut short.
     */
    private val currentRun = AtomicReference<RunHandle?>()

    /**
     * A cancel is delivered to the run's coroutine, not to its thread.
     *
     * The framework's own handling interrupts the sync thread. That thread is parked in
     * `runBlocking`'s event loop while a request is out on the IO dispatcher, and an interrupt there
     * makes `runBlocking` throw at once and return, leaving the engine's continuation queued on a loop
     * that nothing drives again: the run never reported that it was cancelled and never closed its
     * HTTP session. Cancelling the job instead unwinds the engine inside the loop, so its own
     * handler reports the cancel and its `finally` closes the session before `runBlocking` returns.
     *
     * The flag is set as well, for the checks between Collections, batches and uploads. With no run
     * installed there is no job to cancel, and the framework's interrupt is the only signal left.
     *
     * A job cancel alone does not stop blocking I/O. The daily walk is the one step that blocks in
     * OkHttp rather than suspending, so the engine runs it through [walkCancellably], on an IO thread
     * the job's cancel interrupts. The walk stops at its next socket read or write, as it did when
     * the interrupt landed on this thread, and the run still reports the cancel and closes its
     * session, because the thread inside `runBlocking` is never the one interrupted.
     */
    override fun onSyncCanceled() {
        val run = currentRun.get()
        if (run == null) super.onSyncCanceled() else run.cancel()
    }

    override fun onSyncCanceled(thread: Thread) {
        val run = currentRun.get()
        if (run == null) super.onSyncCanceled(thread) else run.cancel()
    }

    override fun onPerformSync(
        account: Account,
        extras: Bundle,
        authority: String,
        provider: ContentProviderClient?,
        syncResult: SyncResult,
    ) {
        val run = RunHandle()
        currentRun.set(run)
        // An interrupt can still arrive, from a cancel that came before the run was installed. The
        // run reads it too, on the thread it was given, whichever thread the question is asked from.
        val thread = Thread.currentThread()
        try {
            // Built per run: the collaborators are per-Account and per-authority, and an HTTP client
            // must not outlive the run whose certificate state it reports.
            val engine = SyncWiring.requireProvider().create(appContext, authority)
            runBlocking {
                run.attach(coroutineContext[Job])
                engine.sync(account, extras, syncResult) { run.cancelled.get() || thread.isInterrupted }
            }
        } catch (e: CancellationException) {
            // The run was cancelled and has reported so. Nothing escapes to the framework, which
            // would otherwise log the cancellation it asked for as a crash of the sync thread.
        } catch (e: InterruptedException) {
            // Interrupted while blocked. The flag is set again for whoever owns this thread next.
            Thread.currentThread().interrupt()
        } finally {
            currentRun.compareAndSet(run, null)
        }
    }

    /** One run's cancel state: the flag the engine polls and the job a cancel is delivered to. */
    private class RunHandle {
        val cancelled = AtomicBoolean(false)

        @Volatile
        private var job: Job? = null

        /**
         * Called from inside `runBlocking`. A cancel that arrived before the job was known has only
         * set the flag, so the flag is read again after the job is published.
         */
        fun attach(job: Job?) {
            this.job = job
            if (cancelled.get()) job?.cancel(CancellationException("the framework cancelled this sync"))
        }

        fun cancel() {
            cancelled.set(true)
            job?.cancel(CancellationException("the framework cancelled this sync"))
        }
    }

    private companion object {
        /** `isAlwaysSyncable="true"` in the sync-adapter XML initialises isSyncable; nothing to do here. */
        const val AUTO_INITIALIZE = false

        /** Must match `allowParallelSyncs="false"`: Collections are sequential within one run. */
        const val ALLOW_PARALLEL_SYNCS = false
    }
}
