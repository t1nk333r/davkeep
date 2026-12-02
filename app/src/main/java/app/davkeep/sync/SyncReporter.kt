package app.davkeep.sync

import android.accounts.Account
import app.davkeep.core.DavCollection
import app.davkeep.core.ErrorClass
import app.davkeep.core.HeldReason
import app.davkeep.core.SyncError

/** The Account-level rollup of §5: one broken Collection must never mask the others. */
enum class AccountSyncStatus { OK, PARTIAL, FAILED }

/**
 * What one Collection's part of a run produced.
 *
 * [error] carries what the app observed, including the informational class 3 — which is why
 * [failed] exists separately: class 3 must not mark a Collection failed nor contribute to Partial.
 *
 * [incomplete] is the other half of that separation, in the opposite direction: a run can learn
 * less than the Collection had to tell it without any request failing — a body the server listed
 * and then would not hand over, a listing it admitted cutting short. Those runs must not read as
 * OK, because the state they would otherwise store makes the next run skip the Collection
 * entirely; and they must not notify, because nothing about them is terminal and the next run may
 * well succeed. Carrying it as its own flag, rather than an invented error, is what gets both.
 */
data class CollectionOutcome(
    val collectionId: String,
    val displayName: String? = null,
    val error: SyncError? = null,
    /** Rows the mapper wrote for this Collection. */
    val written: Int = 0,
    /**
     * Rows removed because the server's listing no longer contained them, or because the server
     * said by name it no longer had them.
     */
    val deleted: Int = 0,
    /** Changes step U is done with: the server answered for them, or there was nothing to send. */
    val uploaded: Int = 0,
    /** Changes still on the phone: rows this run could not send, or rows that moved under an answer. */
    val pending: Int = 0,
    /** Changes given up because the Collection is not writable. */
    val refused: Int = 0,
    /** The keys of the changes the server's copy replaced under an edit. */
    val conflicts: List<String> = emptyList(),
    /** True when the cheap check showed the Collection had not changed at all. */
    val unchanged: Boolean = false,
    /** Members this run asked for by href and the server never handed over. */
    val missing: Int = 0,
    /** True when the server said it was holding members back rather than listing them all. */
    val truncated: Boolean = false,
    /** True when a sync token the server no longer knew made this run list in full instead. */
    val relisted: Boolean = false,
    /**
     * Why the changes step U kept on the phone were kept, by reason. Every one of them is also in
     * [pending]: this says why, and [pending] says how many are still waiting.
     */
    val held: Map<HeldReason, Int> = emptyMap(),
    /** Changes undone rather than sent, with the server's version put back (a meeting, for one). */
    val undone: Int = 0,
    /** Resources whose server copy was not applied because their rows hold an unsent edit. */
    val heldBack: Int = 0,
    /** Bodies the server sent that the mapper could not read. */
    val unreadable: Int = 0,
) {
    internal constructor(
        collection: DavCollection,
        error: SyncError? = null,
        written: Int = 0,
        deleted: Int = 0,
        uploaded: Int = 0,
        pending: Int = 0,
        refused: Int = 0,
        conflicts: List<String> = emptyList(),
        unchanged: Boolean = false,
        missing: Int = 0,
        truncated: Boolean = false,
        relisted: Boolean = false,
        held: Map<HeldReason, Int> = emptyMap(),
        undone: Int = 0,
        heldBack: Int = 0,
        unreadable: Int = 0,
    ) : this(
        collection.id, collection.displayName, error, written, deleted, uploaded, pending, refused,
        conflicts, unchanged, missing, truncated, relisted, held, undone, heldBack, unreadable,
    )

    /** True when this run ended knowing less than the Collection was going to tell it. */
    val incomplete: Boolean get() = missing > 0 || truncated

    /**
     * True when the Collection did not finish this run.
     *
     * [pending] is the third way it can fail to finish: the listing may have completed perfectly and
     * the Collection still has something of this phone's that never left it. A conflict is
     * deliberately not one of these — the row was given up and the same run fetched the server's
     * version onto it, so there is nothing left to retry, which is the difference between "come back"
     * and "this is what the server has".
     */
    val failed: Boolean
        get() = incomplete || pending > 0 ||
            (error != null && error.errorClass != ErrorClass.ORIGIN_REFUSED_INFO)
}

/** What started a run, read from the extras the framework handed it. */
enum class RunKind {
    /** The framework's own run: a periodic slot or a network tickle. */
    SCHEDULED,

    /** The framework's run after a provider reported a local edit: step U and nothing else. */
    UPLOAD,

    /** The user asked, with Sync now or by pulling to refresh in another app. */
    MANUAL,
}

/** What made a run stop before it reached every Collection it set out to sync. */
enum class StopCause {
    /** A credential, certificate or proxy failure that the next Collection would meet as well. */
    CREDENTIALS,

    /** The phone's contacts or calendar provider refused a write. */
    LOCAL_STORAGE,

    /** The run could not build its HTTP client, so no Collection was reached. */
    CLIENT,
}

/** How a run ended, as one value rather than a set of flags a reader has to combine. */
sealed interface RunEnd {
    /** Every Collection the run set out to sync was visited. Each one's own outcome says how it went. */
    data object Finished : RunEnd

    /** The framework or the user cancelled the run. It says nothing about the server. */
    data object Cancelled : RunEnd

    /** The Account was removed from the phone, or its record is missing. */
    data object AccountGone : RunEnd

    /** A manual run of an authority with no Collection selected. Only a manual run reports this. */
    data object NothingSelected : RunEnd

    /** The run stopped for [cause], leaving [skipped] Collections it set out to sync unvisited. */
    data class StoppedEarly(val cause: StopCause, val skipped: Int) : RunEnd
}

/** Everything one run of one Account did. */
data class AccountSyncReport(
    val account: Account,
    val authority: String,
    val status: AccountSyncStatus,
    val collections: List<CollectionOutcome>,
    /** How the run ended. A [RunEnd.StoppedEarly] names the Collections it never reached. */
    val end: RunEnd,
    /** Set when the run failed outside any Collection — no usable Account, no usable client. */
    val error: SyncError?,
    val finishedAt: Long,
    /**
     * What started the run.
     *
     * The distinction is §8's evidence: a [RunKind.SCHEDULED] run is a slot that either arrived or
     * did not, while a manual one happens whenever the user presses a button and an upload run
     * whenever a provider goes dirty, so neither says anything about the schedule. Without it a
     * "Sync now" between two missed slots would be read as the schedule recovering.
     */
    val kind: RunKind,
    /** Eight hex characters, new for each run, so the log can group the lines one run wrote. */
    val runId: String,
)

/**
 * Receives the result of every run.
 *
 * Called once, after the last Collection, so a reader never sees half a run; persisting it is the
 * reader's business — the engine keeps no status of its own.
 */
fun interface SyncReporter {
    fun onSyncFinished(report: AccountSyncReport)
}
