package app.davkeep.store

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import app.davkeep.core.ACCOUNT_TYPE
import app.davkeep.core.AccountExistsException
import app.davkeep.core.AccountStore
import app.davkeep.core.ClientCertificateStore
import app.davkeep.core.CollectionUpdate
import app.davkeep.core.CredentialStore
import app.davkeep.core.CredentialsUnreadableException
import app.davkeep.core.DavAccount
import app.davkeep.core.DavCollection
import app.davkeep.core.DavHeader

/**
 * The names an Account's Credentials are held under in a [CredentialStore].
 *
 * A header value is keyed by position rather than by name so that two headers sharing one name —
 * which the record keeps as two names — keep two values as well.
 */
internal object AccountSecrets {

    const val PASSWORD: String = "password"

    fun header(index: Int): String = "header:$index"
}

/**
 * The Account record of spec §4: one AccountManager account per Account, its non-secret fields as
 * JSON in that account's userdata, its Credentials in [credentials].
 *
 * The userdata half is not a convenience. AccountManager is where the sync framework and
 * ContactsProvider2 look for the account, and the account's existence there is what keeps the
 * providers from deleting its rows, so the record has to live with the account rather than beside it.
 *
 * Every write of a record is a read, a change and a write, and three threads write them: the sync
 * thread's daily walk, the settings screen and its background executor. Each write holds
 * [RECORD_LOCK], one for the process rather than one per instance, because every screen and every
 * sync builds a store of its own.
 */
class AccountManagerAccountStore(
    context: Context,
    private val credentials: CredentialStore = KeystoreCredentialStore(context),
    private val certificates: ClientCertificateStore = ClientCertificateStoreImpl(context),
) : AccountStore {

    private val accountManager: AccountManager = AccountManager.get(context.applicationContext)

    /**
     * Every Account, for enumeration.
     *
     * Reading Credentials is not needed to list Accounts and is deliberately not attempted here, so
     * this cannot fail after a device restore and the settings screen still shows every Account.
     * What it returns carries the header *names* with empty values and a null password — that is
     * enough to display and edit an Account, but call [load] for one you are about to use, because
     * [save] is total and would take those empty values for the truth.
     *
     * An account with no record at all — a save interrupted before its last step — has no baseUrl
     * to report and is left out; writing the record with [save] picks it up again. A record that
     * cannot be read throws rather than disappearing from the list.
     */
    override fun list(): List<DavAccount> =
        accountManager.getAccountsByType(ACCOUNT_TYPE).mapNotNull { readRecord(it) }

    /**
     * The Accounts of this app as AccountManager has them, with no record read.
     *
     * For a caller that reads each one with [record] and can carry on past one that will not read,
     * where [list] stops at the first.
     */
    fun androidAccounts(): List<Account> = accountManager.getAccountsByType(ACCOUNT_TYPE).asList()

    /**
     * One Account's record, read without Credentials exactly as [list] reads each one: null when it
     * has no record, and a throw when the record cannot be read.
     */
    fun record(account: Account): DavAccount? = readRecord(account)

    /**
     * The Account with its Credentials, ready to use.
     *
     * @throws CredentialsUnreadableException when Credentials are stored but cannot be decrypted —
     * after a device restore the Keystore key is gone, and reporting that as an authentication
     * failure is the opacity this app exists to remove (spec §5 class 5).
     */
    override fun load(account: Account): DavAccount? {
        val record = readRecord(account) ?: return null
        return record.copy(
            headers = record.headers.mapIndexed { index, header ->
                DavHeader(header.name, headerSecret(account, index))
            },
            password = credentials.get(account, AccountSecrets.PASSWORD),
        )
    }

    /**
     * Registers a new Account, refusing when one with this label is already on the device.
     *
     * The label is the Android account name, so this would not add a second account — it would
     * write this record over the account that is there, replacing an address, a stored password, a
     * certificate and a Collection selection the caller never saw and could not show. Refused
     * rather than overwritten, and [save] is the way to say the update was meant.
     */
    override fun create(davAccount: DavAccount): Unit = synchronized(RECORD_LOCK) {
        // Only a configured Account is one worth refusing for. An account with no record — a save
        // interrupted before its last step — holds nothing this form could overwrite, and the
        // settings screen does not show it. A disconnected one does show, and filling it in is
        // exactly what configuring it means: the rows it already holds stay where they are. Either
        // refusal would name an account the user could not act on; [save] adopts both.
        if (list().any { it.label == davAccount.label && it.baseUrl.isNotEmpty() }) {
            throw AccountExistsException(davAccount.label)
        }
        save(davAccount)
    }

    /**
     * Creates the AccountManager account if it does not exist yet, then writes the record and its
     * Credentials.
     *
     * Registration comes first because ContactsProvider2 deletes the groups and raw contacts of any
     * ACCOUNT_TYPE/ACCOUNT_NAME that is not registered in AccountManager (spec §7), and this store
     * is the only thing that registers one. The record itself is written last: it names the
     * Credentials, so a half-written Account must read back as one whose Credentials cannot be read
     * — never as one with no Credentials, nor with an empty header value that fails as an
     * authentication error somewhere else entirely.
     *
     * This is the update path: it is total over whatever the Account holds now, so a caller that
     * has not read the Account first will take its values away. Callers registering an account that
     * should not exist yet want [create].
     */
    override fun save(davAccount: DavAccount): Unit = synchronized(RECORD_LOCK) {
        val account = davAccount.androidAccount
        val previous = readRecord(account)
        if (accountManager.getAccountsByType(ACCOUNT_TYPE).none { it.name == davAccount.label }) {
            check(accountManager.addAccountExplicitly(account, null, null)) {
                "Could not register account ${davAccount.label}"
            }
        }
        writeSecrets(account, davAccount)
        writeRecord(account, davAccount)
        pruneSecrets(account, previous, davAccount)
    }

    /**
     * Keeps the Account and its rows, and takes away what makes it a server.
     *
     * The Account stays registered, which is the reason this exists at all: the providers delete
     * the rows of an account that is not in AccountManager (spec §7), so the only way to keep what
     * was synced is to keep the account it belongs to. What goes is the address, the Credentials,
     * the certificate and the Collection selection — everything a form could fill in again.
     */
    override fun disconnect(account: Account): Unit = synchronized(RECORD_LOCK) {
        val record = readRecord(account)
            ?: throw IllegalStateException("No account record exists for ${account.name}")
        // The identity first: once the record names no certificate, nothing left on the device says
        // which account the stored archive belongs to.
        certificates.remove(account)
        // save() is total, so an empty address, no headers, no password and no Collections take
        // away exactly what they say — and pruneSecrets drops the Credentials they named.
        save(
            record.copy(
                baseUrl = "",
                headers = emptyList(),
                certificate = null,
                username = null,
                password = null,
                collections = emptyList(),
            ),
        )
    }

    /**
     * Reaps what this app owns for [account]: its Credentials and, with the account, the userdata
     * that holds the ciphertext and the record.
     *
     * The provider reaps its own rows, and its sync state lives with them. The Keystore key is
     * per app rather than per Account — it is shared by every Account, so deleting it here would
     * destroy the others' Credentials and is exactly what this method must not do.
     */
    override fun delete(account: Account): Unit = synchronized(RECORD_LOCK) {
        // Cleared while the account still exists: once it is gone, its secrets can no longer be named.
        credentials.clear(account)
        // A refusal is reported rather than taken for a deletion: the caller would otherwise tell the
        // user an account is gone that is still on the phone, rows and all.
        check(accountManager.removeAccountExplicitly(account)) { "AccountManager refused to remove the account" }
    }

    /**
     * Rewrites the Collection selections of an existing Account and nothing else, so neither the
     * settings screen nor the daily walk can endanger Credentials they never read (ADR-0001).
     *
     * Only this Account's record is read, inside [RECORD_LOCK], so [transform] sees the list as it is
     * stored at the moment of the write: a checkbox tapped while a walk was out on the network and the
     * walk's merge both land, in whichever order they arrive. A record that is missing, or one whose
     * address [disconnect] took away, has no Collections to change, and nothing is written for it — a
     * walk that finishes after a disconnect must not put back the selection the user removed.
     */
    override fun updateCollections(
        account: Account,
        transform: (List<DavCollection>) -> List<DavCollection>,
    ): CollectionUpdate? = synchronized(RECORD_LOCK) {
        val record = readRecord(account) ?: return null
        if (record.baseUrl.isEmpty()) return null
        val updated = transform(record.collections)
        writeRecord(account, record.copy(collections = updated))
        CollectionUpdate(before = record.collections, after = updated)
    }

    private fun readRecord(account: Account): DavAccount? {
        val encoded = accountManager.getUserData(account, AccountRecordJson.USER_DATA_KEY)
            ?: return null
        return AccountRecordJson.fromJson(encoded, account.name)
    }

    private fun writeRecord(account: Account, davAccount: DavAccount) {
        accountManager.setUserData(
            account,
            AccountRecordJson.USER_DATA_KEY,
            AccountRecordJson.toJson(davAccount),
        )
    }

    private fun writeSecrets(account: Account, davAccount: DavAccount) {
        davAccount.password?.let { credentials.put(account, AccountSecrets.PASSWORD, it) }
        davAccount.headers.forEachIndexed { index, header ->
            credentials.put(account, AccountSecrets.header(index), header.value)
        }
    }

    /** Drops exactly the Credentials the Account no longer has: they can be replaced, never revealed. */
    private fun pruneSecrets(account: Account, previous: DavAccount?, updated: DavAccount) {
        if (updated.password == null) credentials.remove(account, AccountSecrets.PASSWORD)
        for (index in updated.headers.size until (previous?.headers?.size ?: 0)) {
            credentials.remove(account, AccountSecrets.header(index))
        }
    }

    private fun headerSecret(account: Account, index: Int): String =
        // The record lists this header, so a missing value is unreadable Credentials — not an
        // empty header, which would be sent and misread as the server rejecting a credential.
        credentials.get(account, AccountSecrets.header(index))
            ?: throw CredentialsUnreadableException(null)

    private companion object {
        /** Held by every read-change-write of a record, by every instance in the process. */
        val RECORD_LOCK = Any()
    }
}
