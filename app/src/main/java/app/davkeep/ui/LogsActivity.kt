package app.davkeep.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.concurrent.Executors
import app.davkeep.BuildConfig
import app.davkeep.R

/**
 * The log, on a screen of its own: one row per run, newest first, under a heading for each day.
 *
 * The questions a reader asks of it are a search in the toolbar and a row of chips (only the
 * problems, only syncs or only discovery, only one Account), and they compose. The file is read
 * once, off the main thread, never per keystroke, and what Share hands over is the filtered view,
 * because a reader who narrowed to one Account's problems is handing over exactly that question.
 */
class LogsActivity : AppCompatActivity() {

    private lateinit var list: RecyclerView
    private lateinit var loading: View
    private lateinit var message: TextView
    private lateinit var error: TextView
    private lateinit var chips: ChipGroup
    private lateinit var problemsChip: Chip
    private lateinit var syncChip: Chip
    private lateinit var discoveryChip: Chip

    private val adapter = LogsAdapter(onToggle = ::toggle)
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Null until the read lands: "still reading" and "nothing recorded" are different answers. */
    private var runs: List<LogRun>? = null

    /** Why the read failed, when it did; the screen says so instead of pretending the log is empty. */
    private var failure: String? = null

    /** What the current search, chips and direction match, in display order. */
    private var matched: List<LogRun> = emptyList()

    private var accounts: List<String> = emptyList()
    private val accountChips = LinkedHashMap<String, Chip>()

    /** Rows the reader opened or closed against their default, which is open for a failed run. */
    private val toggled = HashSet<String>()

    private var newestFirst = true
    private var search = ""
    private var selectedAccount: String? = null

    /** The account the screen was rotated with, applied once the read has made its chip. */
    private var restoredAccount: String? = null

    /** A chip set programmatically must not echo back as a change. */
    private var settingChips = false

    private var searchView: SearchView? = null

    /** A burst of keystrokes is one re-filter: typing never touches the disk, and rarely the list. */
    private val refilter = Runnable { applyQuery() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_logs)

        setSupportActionBar(findViewById<MaterialToolbar>(R.id.log_toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setTitle(R.string.log_screen_title)

        list = findViewById(R.id.log_list)
        loading = findViewById(R.id.log_loading)
        message = findViewById(R.id.log_message)
        error = findViewById(R.id.log_error)
        chips = findViewById(R.id.log_chips)

        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        problemsChip = addChip(getString(R.string.log_chip_problems)) { applyQuery() }
        syncChip = addChip(getString(R.string.log_chip_sync)) { applyQuery() }
        discoveryChip = addChip(getString(R.string.log_chip_discovery)) { applyQuery() }

        if (savedInstanceState != null) {
            newestFirst = savedInstanceState.getBoolean(STATE_NEWEST_FIRST, true)
            search = savedInstanceState.getString(STATE_SEARCH).orEmpty()
            restoredAccount = savedInstanceState.getString(STATE_ACCOUNT)
            settingChips = true
            problemsChip.isChecked = savedInstanceState.getBoolean(STATE_PROBLEMS)
            syncChip.isChecked = savedInstanceState.getBoolean(STATE_SYNC)
            discoveryChip.isChecked = savedInstanceState.getBoolean(STATE_DISCOVERY)
            settingChips = false
            savedInstanceState.getStringArrayList(STATE_TOGGLED)?.let { toggled += it }
        }

        read()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_NEWEST_FIRST, newestFirst)
        outState.putString(STATE_SEARCH, search)
        outState.putString(STATE_ACCOUNT, selectedAccount ?: restoredAccount)
        outState.putBoolean(STATE_PROBLEMS, problemsChip.isChecked)
        outState.putBoolean(STATE_SYNC, syncChip.isChecked)
        outState.putBoolean(STATE_DISCOVERY, discoveryChip.isChecked)
        outState.putStringArrayList(STATE_TOGGLED, ArrayList(toggled))
    }

    /** Back, in every way it can be asked for: the arrow, the gesture and the button all finish. */
    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_logs, menu)
        val item = menu.findItem(R.id.log_menu_search)
        val view = item.actionView as? SearchView
        searchView = view
        view?.queryHint = getString(R.string.log_search_hint)
        // A search that survived a rotation opens with it, so what the list shows stays explained.
        if (search.isNotEmpty() && view != null) {
            item.expandActionView()
            view.setQuery(search, false)
            view.clearFocus()
        }
        view?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                onSearch(query.orEmpty(), immediately = true)
                searchView?.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                onSearch(newText.orEmpty(), immediately = false)
                return true
            }
        })
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.log_menu_oldest_first)?.isChecked = !newestFirst
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.log_menu_share -> {
            share()
            true
        }

        R.id.log_menu_oldest_first -> {
            newestFirst = !newestFirst
            item.isChecked = !newestFirst
            applyQuery()
            true
        }

        R.id.log_menu_about -> {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.log_menu_about)
                .setMessage(R.string.log_note)
                .setPositiveButton(R.string.ok, null)
                .show()
            true
        }

        R.id.log_menu_clear -> {
            confirmClear()
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    override fun onDestroy() {
        main.removeCallbacks(refilter)
        executor.shutdown()
        super.onDestroy()
    }

    private fun onSearch(text: String, immediately: Boolean) {
        search = text
        main.removeCallbacks(refilter)
        if (immediately) applyQuery() else main.postDelayed(refilter, SEARCH_DELAY_MS)
    }

    /**
     * The file is read once, on the executor, and every outcome is a state the screen can be in:
     * runs, nothing recorded, or a failure that says what failed. A sync log is the only record of
     * what syncs did, so a read that breaks is something to show, not an empty list.
     */
    private fun read() {
        runs = null
        failure = null
        matched = emptyList()
        render()

        executor.execute {
            val outcome = try {
                Result.success(groupRuns(SyncLog(this).read()))
            } catch (e: Exception) {
                Result.failure(e)
            }
            main.post {
                if (isFinishing || isDestroyed) return@post
                runs = outcome.getOrNull()
                failure = outcome.exceptionOrNull()?.let { it.javaClass.simpleName }
                showAccountChips(runs.orEmpty().mapNotNull { it.account }.distinct())
                applyQuery()
            }
        }
    }

    /**
     * One chip per Account, and only when there are two: a chip that can only ever narrow to the
     * whole log is a control that does nothing. The chips are exclusive among themselves, because a
     * run has one Account.
     */
    private fun showAccountChips(names: List<String>) {
        accountChips.values.forEach { chips.removeView(it) }
        accountChips.clear()
        accounts = names
        val wanted = restoredAccount ?: selectedAccount
        restoredAccount = null
        selectedAccount = null
        if (names.size < 2) return
        for (name in names) {
            accountChips[name] = addChip(name) { checked ->
                if (checked) {
                    selectedAccount = name
                    settingChips = true
                    accountChips.forEach { (other, chip) -> if (other != name) chip.isChecked = false }
                    settingChips = false
                } else if (selectedAccount == name) {
                    selectedAccount = null
                }
                applyQuery()
            }
        }
        if (wanted != null && wanted in accountChips) {
            settingChips = true
            accountChips.getValue(wanted).isChecked = true
            settingChips = false
            selectedAccount = wanted
        }
    }

    private fun addChip(text: String, onChange: (Boolean) -> Unit): Chip {
        val chip = LayoutInflater.from(this).inflate(R.layout.item_log_chip, chips, false) as Chip
        chip.text = text
        // The state is this screen's to keep: a chip made in code has no id to restore it by.
        chip.isSaveEnabled = false
        chip.setOnCheckedChangeListener { _, checked -> if (!settingChips) onChange(checked) }
        chips.addView(chip)
        return chip
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.log_clear_title)
            .setMessage(R.string.log_clear_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.log_menu_clear) { _, _ -> clear() }
            .show()
    }

    private fun clear() {
        executor.execute {
            SyncLog(this).clear()
            main.post { if (!isFinishing && !isDestroyed) read() }
        }
    }

    private fun query() = LogQuery(
        search = search,
        levels = if (problemsChip.isChecked) setOf(SyncLog.Level.WARN, SyncLog.Level.ERROR) else emptySet(),
        kinds = buildSet {
            if (syncChip.isChecked) add(SyncLog.Kind.SYNC)
            if (discoveryChip.isChecked) add(SyncLog.Kind.DISCOVERY)
        },
        account = selectedAccount,
        newestFirst = newestFirst,
    )

    /** Re-answers the question from the runs already in memory. */
    private fun applyQuery() {
        matched = runs?.let { query().selectRuns(it) } ?: emptyList()
        // A new question is read from its first answer, not from wherever the last one was scrolled.
        list.scrollToPosition(0)
        render()
    }

    private fun toggle(run: LogRun) {
        if (!toggled.remove(run.key)) toggled += run.key
        render()
    }

    private fun expanded(run: LogRun): Boolean = run.failed != (run.key in toggled)

    /**
     * One state at a time, and never one state standing in for another. "The log is empty" and "the
     * log cannot be read" call for different things from the person reading it.
     */
    private fun render() {
        val failed = failure
        val all = runs
        val listing = failed == null && all != null && matched.isNotEmpty()

        loading.visibility = if (failed == null && all == null) View.VISIBLE else View.GONE

        error.visibility = if (failed == null) View.GONE else View.VISIBLE
        if (failed != null) error.text = getString(R.string.log_read_failed)

        val silent = failed == null && all != null && matched.isEmpty()
        message.visibility = if (silent) View.VISIBLE else View.GONE
        if (silent) message.setText(if (all.isNullOrEmpty()) R.string.log_empty else R.string.log_filter_empty)

        list.visibility = if (listing) View.VISIBLE else View.GONE
        adapter.submitList(
            if (listing) {
                logItems(
                    words = ResourceLogWords(this),
                    runs = matched,
                    expanded = ::expanded,
                    showAccount = accounts.size > 1,
                    now = Instant.now(),
                    zone = ZoneId.systemDefault(),
                    locale = Locale.getDefault(),
                )
            } else {
                emptyList()
            },
        )
    }

    /** What the reader narrowed to, phrased for the shared log's second line. */
    private fun filterParts(): List<String> = buildList {
        if (problemsChip.isChecked) add(getString(R.string.log_filter_problems))
        if (syncChip.isChecked) add(getString(R.string.log_filter_sync))
        if (discoveryChip.isChecked) add(getString(R.string.log_filter_discovery))
        selectedAccount?.let { add(getString(R.string.log_filter_account, it)) }
        search.trim().takeIf { it.isNotEmpty() }?.let { add(getString(R.string.log_filter_search, it)) }
    }

    /**
     * What Share hands over: every run the filter matched, in the order the screen shows them. When
     * there is nothing to show, the screen's own words travel, so a shared log is never blank.
     */
    private fun export(): String {
        val failed = failure
        val all = runs
        return when {
            failed != null -> getString(R.string.log_read_failed)
            all == null -> getString(R.string.log_loading)
            all.isEmpty() -> getString(R.string.log_empty)
            matched.isEmpty() -> getString(R.string.log_filter_empty)
            else -> logShareText(
                words = ResourceLogWords(this),
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                sharedAt = ZonedDateTime.now(),
                runs = matched,
                total = all.size,
                filterParts = filterParts(),
                newestFirst = newestFirst,
            )
        }
    }

    private fun share() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_share_subject))
            putExtra(Intent.EXTRA_TEXT, export())
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share)))
    }

    private companion object {
        const val SEARCH_DELAY_MS = 250L

        const val STATE_NEWEST_FIRST = "newest_first"
        const val STATE_SEARCH = "search"
        const val STATE_ACCOUNT = "account"
        const val STATE_PROBLEMS = "problems"
        const val STATE_SYNC = "sync"
        const val STATE_DISCOVERY = "discovery"
        const val STATE_TOGGLED = "toggled"
    }
}

/**
 * The question the reader is asking of the log: what to match, and in which direction.
 *
 * An empty set is no filter, so a chip that is off narrows nothing. The entries sit in the file
 * oldest first, so that is the order they arrive in; newest first is the default because the last
 * thing the app did is the first thing a failure is looked for in. Direction is a view of the same
 * list, which is what lets a search, the chips and a direction compose in any order.
 */
internal data class LogQuery(
    val search: String = "",
    val levels: Set<SyncLog.Level> = emptySet(),
    val kinds: Set<SyncLog.Kind> = emptySet(),
    val account: String? = null,
    val newestFirst: Boolean = true,
) {

    /** The entries that match, in the direction asked for. */
    fun select(entries: List<SyncLog.Entry>): List<SyncLog.Entry> {
        val needle = search.trim()
        val matched = entries.filter { matches(it, needle) }
        return if (newestFirst) matched.asReversed() else matched
    }

    /**
     * The runs that match, in the direction asked for.
     *
     * A run is asked as a whole: its worst level for the levels, any of its kinds for the kinds (a
     * sync run that walked discovery answers to both), and any of its lines for the search.
     */
    fun selectRuns(runs: List<LogRun>): List<LogRun> {
        val needle = search.trim()
        val matched = runs.filter { run ->
            (levels.isEmpty() || run.level in levels) &&
                (kinds.isEmpty() || run.entries.any { it.kind in kinds }) &&
                (account == null || run.account == account) &&
                (needle.isEmpty() || run.entries.any { mentions(it, needle) })
        }
        return if (newestFirst) matched.asReversed() else matched
    }

    private fun matches(entry: SyncLog.Entry, needle: String): Boolean {
        if (levels.isNotEmpty() && entry.level !in levels) return false
        if (kinds.isNotEmpty() && entry.kind !in kinds) return false
        if (account != null && entry.account != account) return false
        return needle.isEmpty() || mentions(entry, needle)
    }

    /**
     * The search covers the fields a reader has in hand: what the entry says happened, the Account,
     * the Collection, the authority, the request and its status, the error class, the server's own
     * words and the walk's steps. It is case-insensitive and substring, because a log is searched
     * with a fragment someone half remembers.
     */
    private fun mentions(entry: SyncLog.Entry, needle: String): Boolean =
        entry.summary.mentions(needle) ||
            entry.account.mentions(needle) ||
            entry.displayName.mentions(needle) ||
            entry.collectionId.mentions(needle) ||
            entry.authority.mentions(needle) ||
            entry.method.mentions(needle) ||
            entry.httpStatus?.toString().mentions(needle) ||
            entry.errorClass?.name.mentions(needle) ||
            entry.davCondition.mentions(needle) ||
            entry.cause.mentions(needle) ||
            entry.firstBodyLine.mentions(needle) ||
            entry.steps.any { it.mentions(needle) }

    private fun String?.mentions(needle: String): Boolean = this != null && contains(needle, ignoreCase = true)
}
