package app.davkeep.sync

import android.accounts.Account
import android.content.ContentResolver
import android.content.Context
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.ContactsContract
import java.util.concurrent.atomic.AtomicBoolean
import app.davkeep.core.CollectionType
import app.davkeep.core.DavCollection
import app.davkeep.store.AccountManagerAccountStore

/** The authorities this app syncs: one per platform provider, so §3's pairing is named once. */
val SYNC_AUTHORITIES: List<String> = listOf(ContactsContract.AUTHORITY, CalendarContract.AUTHORITY)

/**
 * §8's schedule for an Account, in one place, so that no screen invents its own.
 *
 * Everything here is the platform's own sync settings for an Account — whether the framework may run
 * a sync on its own, and how often. §2 keeps the sync adapter the single mechanism, so there is no
 * second scheduler to keep in step, and nothing here starts a run except [syncNow], which is the
 * user asking.
 *
 * The settings live in the framework rather than in this app, and they are keyed by account and
 * authority, so each authority is scheduled on its own: an Account with only address books selected
 * has no calendar job waking the phone every interval to report that it had nothing to do.
 *
 * Every write here is idempotent, and that is not tidiness. Removing a periodic sync cancels the run
 * the framework is making for it, so a schedule rewritten on every checkbox tap cut short whatever
 * sync was in progress, and the walk that reschedules from inside a run cut short that run.
 */
object SyncScheduler {

    /**
     * One instance, because [removePeriodicSync] finds a periodic sync by *equal* extras: sharing
     * the bundle is what makes the removal match what [enable] added. Empty on purpose — a periodic
     * sync may not carry MANUAL, EXPEDITED or any of the other request-only extras.
     */
    private val PERIODIC_EXTRAS: Bundle = Bundle()

    /**
     * §8: the schedule follows the Collection selection, one authority at a time.
     *
     * An authority with nothing selected has nothing to sync, and a periodic job that does nothing
     * forever is worse than no job — it is a wakeup, a run and a status line for a question nobody
     * asked. Selection is the only way an Account comes to have anything to sync, which is why this
     * is the entry point every selection write ends with — and the entry point a changed interval
     * ends with too, since what it applies is the Account's whole schedule as it now stands.
     */
    fun applySelection(context: Context, account: Account, collections: List<DavCollection>) {
        val wanted = syncableAuthorities(collections)
        for (authority in SYNC_AUTHORITIES) {
            if (authority in wanted) {
                enable(context, account, authority)
            } else {
                disable(account, authority)
                // No run of this authority will come again to replace its last verdict, so whoever
                // keeps one is told to let it go. A failure would otherwise stay on the card and in
                // the shade for good, while the other authority syncs cleanly.
                authorityRetired?.invoke(context.applicationContext, account, authority)
            }
        }
    }

    /**
     * Told when [applySelection] leaves an authority with nothing to sync. Installed by the UI
     * wiring, which owns the stored verdicts and the notifications; this object has no view of
     * either. Must be idempotent: it is called for every unwanted authority on every apply.
     */
    @Volatile
    var authorityRetired: ((Context, Account, String) -> Unit)? = null

    /** The authorities [collections] give a run something to do for. See [syncableAuthorities]. */
    internal fun syncableAuthorities(collections: List<DavCollection>): Set<String> =
        app.davkeep.sync.syncableAuthorities(collections)

    /**
     * Whether the framework may sync this Account's [authority] on its own, at the Account's own
     * interval.
     *
     * The interval is read here rather than passed in so that there is one source for it: a caller
     * that computed its own could schedule one interval and store another.
     *
     * Nothing is written that already holds: the periodic sync is replaced only when none has the
     * wanted period, and the automatic flag is set only when it differs.
     */
    fun enable(context: Context, account: Account, authority: String) {
        val intervalSeconds = SyncPreferences(context).intervalSeconds(account)
        if (!ContentResolver.getSyncAutomatically(account, authority)) {
            ContentResolver.setSyncAutomatically(account, authority, true)
        }
        val current = ContentResolver.getPeriodicSyncs(account, authority)
        if (current.none { it.period == intervalSeconds && it.extras.isEmpty }) {
            // Removed before it is added. The framework keys a periodic sync on the account, the
            // authority *and* the extras, so an add that did not match an earlier add exactly would
            // leave two jobs racing to sync the same provider.
            ContentResolver.removePeriodicSync(account, authority, PERIODIC_EXTRAS)
            ContentResolver.addPeriodicSync(account, authority, PERIODIC_EXTRAS, intervalSeconds)
        }
    }

    /** Stops the framework's runs of this Account's [authority]: no network-tickle syncs, no periodic job. */
    fun disable(account: Account, authority: String) {
        if (ContentResolver.getSyncAutomatically(account, authority)) {
            ContentResolver.setSyncAutomatically(account, authority, false)
        }
        if (ContentResolver.getPeriodicSyncs(account, authority).isNotEmpty()) {
            ContentResolver.removePeriodicSync(account, authority, PERIODIC_EXTRAS)
        }
    }

    /** Stops the framework's runs of every authority of this Account. */
    fun disable(account: Account) {
        for (authority in SYNC_AUTHORITIES) disable(account, authority)
    }

    /**
     * §8's manual sync: the user asking, which bypasses every constraint — the schedule, the
     * unmetered-only setting, and any backoff the framework is holding.
     *
     * Only an authority with a selected, available Collection is asked for, or only [authority] when
     * it is one of them. A request for an authority with nothing to sync is a run that reports
     * nothing, so it is not made: the caller learns that from the false this returns and can say why.
     *
     * `SYNC_EXTRAS_MANUAL` is not a hint. It is the only way a run can say that a person started it,
     * and both the framework and the engine's pre-flight read exactly it.
     *
     * @return whether any sync was requested.
     */
    fun syncNow(account: Account, collections: List<DavCollection>, authority: String? = null): Boolean {
        val syncable = syncableAuthorities(collections)
        val targets = SYNC_AUTHORITIES.filter { it in syncable && (authority == null || it == authority) }
        for (target in targets) {
            // A manual sync runs even where the platform's own switch was turned off: the user
            // asking is the override, and `isAlwaysSyncable` only covers a freshly added Account.
            ContentResolver.setIsSyncable(account, target, 1)
            ContentResolver.requestSync(account, target, manualExtras())
        }
        return targets.isNotEmpty()
    }

    /**
     * Called when the Account is removed.
     *
     * The framework keeps what it was told about an Account in its own storage, keyed by name and
     * type, and the periodic sync it was given is a persisted job. An Account that no longer exists
     * must not leave one behind, waking the device to sync a name nothing resolves.
     */
    fun cancel(account: Account) {
        disable(account)
        for (authority in SYNC_AUTHORITIES) ContentResolver.cancelSync(account, authority)
    }

    /**
     * Re-applies every Account's schedule once per [SCHEDULE_VERSION], on a background thread.
     *
     * Builds before per-authority scheduling enabled both authorities for any selection, so a phone
     * that only syncs contacts still has a calendar job every interval. Nothing else would ever
     * rewrite that schedule until the user touched a checkbox, so this does, once. It returns at once:
     * reading every Account is AccountManager traffic the caller's thread must not wait for.
     *
     * Each record is read through [AccountManagerAccountStore.record], which reads no Credentials, so
     * it cannot fail after a device restore. A record that cannot be read at all is skipped, and the
     * migration is still marked done: no sync can use that record either, and whatever saves the
     * record again applies its schedule then. A failure to write a schedule is not skipped, and a
     * run that meets one is not marked done and tries again on the next start.
     */
    fun migrateSchedulesOnce(context: Context) {
        val appContext = context.applicationContext
        if (!migrationStarted.compareAndSet(false, true)) return
        Thread({
            try {
                val preferences = appContext.getSharedPreferences(MIGRATION_PREFERENCES, Context.MODE_PRIVATE)
                if (preferences.getInt(SCHEDULE_VERSION_KEY, 0) >= SCHEDULE_VERSION) return@Thread
                val store = AccountManagerAccountStore(appContext)
                // One Account at a time, so a record that will not read costs only its own Account.
                // Read through `list()`, it stopped the rewrite for every Account on every start.
                forEachReadable(store.androidAccounts(), store::record) { account, davAccount ->
                    applySelection(appContext, account, davAccount.collections)
                }
                preferences.edit().putInt(SCHEDULE_VERSION_KEY, SCHEDULE_VERSION).apply()
            } catch (e: Exception) {
                // Left unmarked, so the next start tries again. The schedules it could not rewrite
                // are the ones the Account already had, which still sync.
                migrationStarted.set(false)
            }
        }, "davkeep-schedule-migration").start()
    }

    /** One migration per process, whichever of the two callers asks first. */
    private val migrationStarted = AtomicBoolean(false)

    private const val MIGRATION_PREFERENCES = "sync_schedule"
    private const val SCHEDULE_VERSION_KEY = "schedule_version"

    /** Raised whenever what [applySelection] writes for a selection changes. 1: per authority. */
    private const val SCHEDULE_VERSION = 1

    /**
     * MANUAL is the extra the engine's pre-flight reads; it also implies IGNORE_SETTINGS and
     * IGNORE_BACKOFF, and EXPEDITED moves the request to the front of the queue rather than leaving
     * it behind whatever the framework had already planned.
     */
    private fun manualExtras(): Bundle = Bundle().apply {
        putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
        putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
        putBoolean(ContentResolver.SYNC_EXTRAS_IGNORE_BACKOFF, true)
        putBoolean(ContentResolver.SYNC_EXTRAS_IGNORE_SETTINGS, true)
    }
}

/**
 * The authorities a run could have anything to bring in for: contacts when an address book is
 * selected and available, the calendar when a calendar is.
 *
 * `selected && available` is [SyncEngine]'s own filter, and the two must agree: a Collection that is
 * selected but unavailable is one the server no longer lists, so an authority that has only those has
 * as little to sync as one with nothing selected at all.
 *
 * Top level rather than on [SyncScheduler], so a JVM test can call it without the object's `Bundle`.
 */
internal fun syncableAuthorities(collections: List<DavCollection>): Set<String> =
    collections.filter { it.selected && it.available }.mapTo(LinkedHashSet()) { authorityOf(it.type) }

/**
 * Calls [apply] for each of [accounts] whose record [read] returns, skipping one with no record and
 * one whose record throws. Only the read is guarded: a failure in [apply] propagates, so the caller
 * can tell a record that will never read from a write that may work next time.
 *
 * Generic so a JVM test can drive it without an Android `Account`.
 */
internal fun <A, R : Any> forEachReadable(accounts: List<A>, read: (A) -> R?, apply: (A, R) -> Unit) {
    for (account in accounts) {
        val record = try {
            read(account)
        } catch (e: Exception) {
            null
        } ?: continue
        apply(account, record)
    }
}

/** Whether a run of this Account could have anything to bring in, for either authority. */
internal fun hasSyncableCollections(collections: List<DavCollection>): Boolean =
    syncableAuthorities(collections).isNotEmpty()

/** The authority a Collection of [type] is synced under: one platform provider per type. */
internal fun authorityOf(type: CollectionType): String = when (type) {
    CollectionType.ADDRESS_BOOK -> ContactsContract.AUTHORITY
    CollectionType.CALENDAR -> CalendarContract.AUTHORITY
}
