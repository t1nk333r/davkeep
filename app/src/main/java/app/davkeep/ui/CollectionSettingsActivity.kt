package app.davkeep.ui

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import app.davkeep.R
import app.davkeep.core.ACCOUNT_TYPE
import app.davkeep.core.DavCollection
import app.davkeep.sync.SyncScheduler
import java.util.concurrent.Executors

/**
 * One Collection's settings, on a screen of its own.
 *
 * Both switches used to live in the Collection's row on the accounts screen. The write one needs a
 * sentence to be honest — it decides whether this phone may change the server — and a sentence in
 * every row turned a list into a wall. A row is a summary; this is where it is changed.
 *
 * The screen owns nothing: it reads the Account record when it opens and writes the whole Collection
 * list back through the same writer the accounts screen uses, so two screens cannot hold different
 * ideas of what is selected.
 */
class CollectionSettingsActivity : AppCompatActivity() {

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var account: Account
    private lateinit var collectionId: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_collection_settings)

        val name = intent.getStringExtra(EXTRA_ACCOUNT_NAME)
        val id = intent.getStringExtra(EXTRA_COLLECTION_ID)
        if (name == null || id == null) {
            // Nothing to show and nothing to correct: a screen with no subject closes rather than
            // rendering an empty one.
            finish()
            return
        }
        account = Account(name, ACCOUNT_TYPE)
        collectionId = id

        findViewById<MaterialToolbar>(R.id.collection_toolbar).apply {
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
            setNavigationOnClickListener { finish() }
        }
    }

    override fun onResume() {
        super.onResume()
        // onCreate returns early for a screen with no subject; it is already finishing.
        if (::account.isInitialized) render()
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    /**
     * Reads the record and draws it.
     *
     * Read on every resume rather than held: a sync that ran while this screen was open changes what
     * the state line says, and the record is the only place that is true. Both reads go to
     * AccountManager, so they run on the executor and the drawing comes back to the main thread.
     *
     * The record is read without Credentials. This screen needs none, and reading them would make it
     * unreachable exactly when the accounts screen still lists the Account: after a restore the
     * Keystore key is gone, decrypting throws, and the screen used to close the instant it opened —
     * with the write switch, which lives only here, out of reach and nothing said about why.
     */
    private fun render() {
        executor.execute {
            val stored = try {
                UiDependencies.accountStore(this).list().firstOrNull { it.label == account.name }
            } catch (e: Exception) {
                null
            }
            val collection = stored?.collections?.firstOrNull { it.id == collectionId }
            // What the row had to ellipsize: the last outcome in full, and — for a Collection a walk
            // retired — the fact that its switches still mean something for rows already on the phone.
            val report = collection?.let {
                SyncStatusStore(this).read(account)?.collections?.firstOrNull { it.collectionId == collection.id }
            }
            main.post {
                if (!isActive()) return@post
                if (collection == null) {
                    // The Account or the Collection was removed while this screen was open.
                    finish()
                    return@post
                }
                draw(collection, report)
            }
        }
    }

    private fun draw(collection: DavCollection, report: CollectionReport?) {
        val name = collectionTitle(collection)
        // The Activity's own title too, which is what recents and TalkBack announce for the screen.
        title = name
        findViewById<MaterialToolbar>(R.id.collection_toolbar).apply {
            title = name
            subtitle = collectionTypeTitle(this@CollectionSettingsActivity, collection.type)
        }
        findViewById<TextView>(R.id.collection_state).text = collectionState(this, collection, report)
        // Without userinfo: an address an older build stored as typed can carry a password.
        val address = displayUrl(collection.url)
        findViewById<TextView>(R.id.collection_url).text = address
        findViewById<Button>(R.id.collection_copy).setOnClickListener {
            copyToClipboard(this, getString(R.string.collection_address), address)
        }

        bind(R.id.collection_selected, collection.selected) { value ->
            write(reschedule = true) { it.copy(selected = value) }
        }
        bind(R.id.collection_writable, collection.writable) { value ->
            write(reschedule = false) { it.copy(writable = value) }
        }
    }

    /** Listener last, so that re-rendering never reads as the user having toggled something. */
    private fun bind(id: Int, value: Boolean, onChange: (Boolean) -> Unit) {
        findViewById<MaterialSwitch>(id).apply {
            setOnCheckedChangeListener(null)
            isChecked = value
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
    }

    /**
     * Changes one field of this Collection, on the record as it is when the write runs.
     *
     * [reschedule] is what separates the two switches: §8's schedule follows what is selected, and
     * nothing about the schedule depends on which way edits flow.
     *
     * A failed write is said, not just undone: a switch that snaps back with no explanation reads as a
     * tap that did not register, and the user taps again at something that cannot be written.
     */
    private fun write(reschedule: Boolean, change: (DavCollection) -> DavCollection) {
        executor.execute {
            val update = try {
                UiDependencies.accountStore(this).updateCollection(account, collectionId, change)
            } catch (e: Exception) {
                null
            }
            if (update == null) {
                main.post {
                    if (isActive()) {
                        Toast.makeText(this, R.string.change_failed, Toast.LENGTH_LONG).show()
                        render()
                    }
                }
                return@execute
            }
            if (reschedule) SyncScheduler.applySelection(this, account, update.after)
            main.post { if (isActive()) render() }
        }
    }

    /** Destroyed covers a rotation, after which the executor is shut down and takes no more work. */
    private fun isActive(): Boolean = !isFinishing && !isDestroyed

    companion object {
        private const val EXTRA_ACCOUNT_NAME = "account_name"
        private const val EXTRA_COLLECTION_ID = "collection_id"

        fun intent(context: Context, account: Account, collection: DavCollection): Intent =
            Intent(context, CollectionSettingsActivity::class.java)
                .putExtra(EXTRA_ACCOUNT_NAME, account.name)
                .putExtra(EXTRA_COLLECTION_ID, collection.id)
    }
}
