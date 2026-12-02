package app.davkeep.ui

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import app.davkeep.BuildConfig
import android.content.ContentResolver
import android.content.Intent
import android.content.SyncStatusObserver
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.snackbar.Snackbar
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import app.davkeep.R
import app.davkeep.net.firstIllegalHeaderChar
import app.davkeep.net.firstIllegalHeaderNameChar
import app.davkeep.net.loggableUrl
import app.davkeep.core.ACCOUNT_TYPE
import app.davkeep.core.AccountStore
import app.davkeep.core.ClientCertificateInfo
import app.davkeep.core.ClientCertificateSource
import app.davkeep.core.ClientCertificateStore
import app.davkeep.core.CredentialsUnreadableException
import app.davkeep.core.DavAccount
import app.davkeep.core.DavCollection
import app.davkeep.core.FileTooLargeException
import app.davkeep.core.NotAnExportException
import app.davkeep.core.SyncError
import app.davkeep.core.readBounded
import app.davkeep.error.credentialsUnreadable
import app.davkeep.sync.SYNC_AUTHORITIES
import app.davkeep.sync.SyncPreferences
import app.davkeep.sync.SyncScheduler
import app.davkeep.sync.deferralStands

/**
 * The launcher, and the per-Account screen the platform opens from an account's sync settings.
 *
 * Every Account is listed with its own status and its own per-Collection breakdown: one broken
 * Collection reports itself and nothing else. Nothing here syncs on its own — "Sync now" and
 * "Sync anyway" are the only ways a sync starts from this screen, and both are the user asking.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var root: CoordinatorLayout
    private lateinit var accountsContainer: LinearLayout
    private lateinit var emptyState: View
    private lateinit var settingsScroll: NestedScrollView
    private lateinit var permissionBanner: View
    private lateinit var permissionButton: Button
    private lateinit var addAccountButton: ExtendedFloatingActionButton

    /** Reads and writes of the Account records, which are quick and must stay in order. */
    private val executor = Executors.newSingleThreadExecutor()

    /**
     * Requests to the server: discovery, the Add a Collection probe and Test connection. A thread of
     * their own, because each can take seconds, and a checkbox tapped meanwhile must not wait behind
     * one to be written.
     */
    private val network = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var statusObserver: Any? = null

    /** What the screen last drew, so a change of busy state can redraw it without reading again. */
    private var lastScreens: List<AccountScreen> = emptyList()

    /** The labels of the Accounts with a request out on [network]; their cards show progress. */
    private val checking = HashSet<String>()

    /**
     * Which of this app's Accounts the framework reports as syncing or waiting to sync, per
     * authority. The status observer fires for every app's syncs; only a change here redraws.
     */
    private var lastActivity: Set<String> = emptySet()
    private val activityLock = Any()
    private val debouncedRefresh = Runnable { if (isActive()) refresh() }

    /** The Account whose "Sync now" waits for the provider permissions. Kept across a rotation. */
    private var pendingSyncLabel: String? = null

    /** Asked automatically once per visit, so declining is not punished with a dialog per refresh. */
    private var askedProviderPermissions = false

    /** Android stops showing the request after repeated refusals; then only its settings can grant. */
    private var providerPermissionsDeniedForGood = false

    /**
     * The document the export goes into, chosen before the passphrase is asked for. Kept across a
     * rotation so the dialog can be asked again; the passphrase itself never is.
     */
    private var pendingExportUri: Uri? = null
    private var exportDialog: AlertDialog? = null

    private val createDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            // A cancelled picker created nothing, so there is nothing to clean up.
            if (uri == null) return@registerForActivityResult
            pendingExportUri = uri
            askExportPassphrase(uri)
        }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) askImportPassphrase(uri)
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* the answer is the user's */ }

    /**
     * The provider permissions are *dangerous* ones: declaring them in the manifest grants nothing.
     * Without them every sync dies opening the contacts or calendar provider with a `databaseError`
     * that the framework treats as a hard error and therefore never retries.
     *
     * A "Sync now" that arrived without them is carried out here, once all four are granted, and not
     * before: a sync queued ahead of the grant fails at the provider and is not retried.
     */
    private val providerPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            val missing = missingProviderPermissions()
            // After a request, a permission Android will no longer ask for has no rationale either.
            providerPermissionsDeniedForGood =
                missing.isNotEmpty() && missing.any { !shouldShowRequestPermissionRationale(it) }
            val label = pendingSyncLabel
            pendingSyncLabel = null
            if (missing.isEmpty()) {
                // Asked after the provider answer, never stacked on top of it.
                requestNotificationPermissionIfNeeded()
                lastScreens.firstOrNull { it.davAccount.label == label && !it.disconnected }
                    ?.let { startSync(it) }
            }
            updatePermissionBanner()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        UiSyncWiring.install(this)

        root = findViewById(R.id.settings_root)
        accountsContainer = findViewById(R.id.accounts_container)
        emptyState = findViewById(R.id.settings_empty)
        settingsScroll = findViewById(R.id.settings_scroll)
        permissionBanner = findViewById(R.id.permission_banner)
        permissionButton = findViewById(R.id.permission_button)
        addAccountButton = findViewById(R.id.add_account)

        addAccountButton.setOnClickListener { addAccount() }
        findViewById<Button>(R.id.settings_empty_add).setOnClickListener { addAccount() }
        permissionButton.setOnClickListener { onPermissionButton() }
        findViewById<MaterialToolbar>(R.id.settings_toolbar).setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_logs -> startActivity(Intent(this, LogsActivity::class.java))
                R.id.action_export -> exportAccounts()
                R.id.action_import -> importAccounts()
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        // Read from the build rather than written into a string, so it cannot drift from the APK.
        findViewById<TextView>(R.id.settings_version).text = getString(
            R.string.settings_version,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )

        savedInstanceState?.let { state ->
            pendingSyncLabel = state.getString(KEY_PENDING_SYNC)
            askedProviderPermissions = state.getBoolean(KEY_ASKED_PERMISSIONS)
            providerPermissionsDeniedForGood = state.getBoolean(KEY_DENIED_FOR_GOOD)
            pendingExportUri = state.getString(KEY_PENDING_EXPORT)?.let(Uri::parse)
        }
        // The document was created before the rotation and the passphrase was not given yet: ask
        // again rather than leave an empty file behind with nothing said about it.
        pendingExportUri?.let { askExportPassphrase(it) }

        // Sync start and finish and pending changes are the only signals the platform exposes for
        // "something happened"; the status itself lives with the account record. The observer fires
        // for every app's Accounts, on a binder thread, so it compares this app's own state first
        // and redraws only when that moved, at most once per debounce window.
        statusObserver = ContentResolver.addStatusChangeListener(
            ContentResolver.SYNC_OBSERVER_TYPE_ACTIVE or ContentResolver.SYNC_OBSERVER_TYPE_PENDING,
            SyncStatusObserver { _ ->
                val now = syncActivity()
                val changed = synchronized(activityLock) {
                    (now != lastActivity).also { lastActivity = now }
                }
                if (changed) scheduleRefresh()
            },
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A notification names the Account whose card it is about; the highlight follows the newest.
        setIntent(intent)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_SYNC, pendingSyncLabel)
        outState.putBoolean(KEY_ASKED_PERMISSIONS, askedProviderPermissions)
        outState.putBoolean(KEY_DENIED_FOR_GOOD, providerPermissionsDeniedForGood)
        outState.putString(KEY_PENDING_EXPORT, pendingExportUri?.toString())
    }

    override fun onDestroy() {
        statusObserver?.let { ContentResolver.removeStatusChangeListener(it) }
        statusObserver = null
        main.removeCallbacks(debouncedRefresh)
        // Dismissed, not cancelled: a rotation is not the user giving up the export, and the dialog
        // is asked again from the saved Uri.
        exportDialog?.dismiss()
        exportDialog = null
        executor.shutdown()
        network.shutdown()
        super.onDestroy()
    }

    private fun addAccount() {
        startActivity(Intent(this, AccountSetupActivity::class.java))
    }

    // ------------------------------------------------------------ listing

    private data class AccountScreen(
        val davAccount: DavAccount,
        val account: Account,
        val report: AccountReport?,
        /** The certificate line, already rendered: reading an imported identity is not free. */
        val certificate: String?,
        /** Whether the framework is running a sync of this Account right now, for either authority. */
        val syncing: Boolean,
        /**
         * An Account with no server: its configuration was removed and its rows were kept, so there
         * is nothing to sync and nothing to show a sync's outcome for. The record's own address is
         * the signal — an Account that has never been filled in does not exist, because a record is
         * only written by a save.
         */
        val disconnected: Boolean = davAccount.baseUrl.isEmpty(),
    )

    private fun scheduleRefresh() {
        main.removeCallbacks(debouncedRefresh)
        main.postDelayed(debouncedRefresh, REFRESH_DEBOUNCE_MS)
    }

    private fun refresh() {
        executor.execute {
            val screens = readAccounts()
            main.post {
                if (!isActive()) return@post
                populate(screens)
                // Automatic runs have no gesture to hang this question on, so ask as soon as a
                // configured Account exists — otherwise the framework fires a periodic sync that
                // fails unretryably at the provider and nobody ever sees why. Once per visit, so
                // declining is not punished with a dialog on every refresh; the banner stays.
                if (screens.any { !it.disconnected } && !askedProviderPermissions) {
                    askedProviderPermissions = true
                    requestProviderPermissionsIfNeeded()
                }
            }
        }
    }

    private fun readAccounts(): List<AccountScreen> {
        val store = UiDependencies.accountStore(this)
        val certificates = UiDependencies.clientCertificateStore(this)
        val status = SyncStatusStore(this)
        return store.list().map { davAccount ->
            val account = davAccount.androidAccount
            AccountScreen(
                davAccount = davAccount,
                account = account,
                report = status.read(account),
                certificate = certificateLabel(certificates, davAccount),
                syncing = SYNC_AUTHORITIES.any { ContentResolver.isSyncActive(account, it) },
            )
        }
    }

    /**
     * This app's sync activity as a set of facts, for telling a status change that concerns one of
     * its Accounts from one that concerns any other app's.
     */
    private fun syncActivity(): Set<String> {
        val accounts = try {
            AccountManager.get(this).getAccountsByType(ACCOUNT_TYPE)
        } catch (e: Exception) {
            return emptySet()
        }
        return buildSet {
            for (account in accounts) {
                for (authority in SYNC_AUTHORITIES) {
                    if (ContentResolver.isSyncActive(account, authority)) add("${account.name}\n$authority\nactive")
                    if (ContentResolver.isSyncPending(account, authority)) add("${account.name}\n$authority\npending")
                }
            }
        }
    }

    /**
     * What the Account's certificate is, in one line, or null when it has none.
     *
     * A KeyChain alias is named as an alias and an imported identity by what it says about itself,
     * because the two fail differently: an alias is a name for a key this app never sees, and an
     * imported archive is key material this app is answerable for.
     */
    private fun certificateLabel(certificates: ClientCertificateStore, davAccount: DavAccount): String? {
        val source = davAccount.certificate ?: return null
        val info = if (source is ClientCertificateSource.Imported) {
            readCertificateInfo(certificates, davAccount.androidAccount)
        } else {
            null
        }
        return certificateLine(this, source, info)
    }

    /**
     * Null when the imported archive cannot be read — after a restore, or after a copy stopped
     * parsing. The record stays as it is and the line says what to do about it.
     */
    private fun readCertificateInfo(certificates: ClientCertificateStore, account: Account): ClientCertificateInfo? =
        try {
            certificates.info(account)
        } catch (e: Exception) {
            null
        }

    private fun populate(screens: List<AccountScreen>) {
        lastScreens = screens
        accountsContainer.removeAllViews()
        emptyState.visibility = if (screens.isEmpty()) View.VISIBLE else View.GONE
        // The empty state carries its own Add account button; two of them on one screen is one too many.
        if (screens.isEmpty()) addAccountButton.hide() else addAccountButton.show()
        updatePermissionBanner()
        // The platform, or a notification, opens this screen for one account; the extra names whose
        // card it is.
        val highlighted = intent?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        var target: View? = null
        screens.forEach { screen ->
            val isTarget = screen.davAccount.label == highlighted
            val card = accountCard(screen, isTarget)
            accountsContainer.addView(card)
            if (isTarget) target = card
        }
        // The card's top is relative to the list, which sits below the banner and the empty state.
        target?.let { card ->
            settingsScroll.post { settingsScroll.smoothScrollTo(0, accountsContainer.top + card.top) }
        }
    }

    private fun accountCard(screen: AccountScreen, highlighted: Boolean): View {
        if (screen.disconnected) return disconnectedCard(screen, highlighted)

        val card = LayoutInflater.from(this).inflate(R.layout.row_account, accountsContainer, false)
        val label = screen.davAccount.label
        val collections = screen.davAccount.collections
        val verdict = cardStatus(screen.report, collections)
        val deferred = deferralStands(screen.report?.deferred == true, collections)

        bindHeader(card, label, highlighted, statusChip(verdict.status, screen.syncing, deferred))
        card.findViewById<TextView>(R.id.account_status_detail).text = statusDetail(this, verdict.detail)

        // The oldest success among the authorities that sync, so a calendar that has not synced in a
        // week is not covered by contacts that synced a minute ago.
        val authorities = SyncScheduler.syncableAuthorities(collections).ifEmpty { SYNC_AUTHORITIES.toSet() }
        card.findViewById<TextView>(R.id.account_last_sync).text =
            lastSyncLabel(this, screen.report?.lastSuccessAt(authorities))
        val lastTried = card.findViewById<TextView>(R.id.account_last_tried)
        val tried = if (showsLastTried(verdict.status)) lastTriedLabel(this, screen.report?.lastSyncAt ?: 0L) else null
        lastTried.text = tried.orEmpty()
        lastTried.visibility = if (tried == null) View.GONE else View.VISIBLE

        val certificate = card.findViewById<TextView>(R.id.account_certificate)
        certificate.text = screen.certificate.orEmpty()
        certificate.visibility = if (screen.certificate == null) View.GONE else View.VISIBLE

        card.findViewById<View>(R.id.account_progress).visibility =
            if (label in checking) View.VISIBLE else View.GONE

        val collectionRows = card.findViewById<LinearLayout>(R.id.account_collections)
        card.findViewById<TextView>(R.id.account_no_collections).visibility =
            if (collections.isEmpty()) View.VISIBLE else View.GONE
        collections.forEach { collectionRows.addView(collectionRow(screen, it, collectionRows)) }

        // §8: the waiting state is what a deferred run recorded, never inferred from the network:
        // a queued sync on a metered network may be waiting for something else entirely, and the
        // user needs the state that actually happened.
        card.findViewById<View>(R.id.account_wifi).visibility = if (deferred) View.VISIBLE else View.GONE

        // §8's exemption, offered only where there is evidence and the user has not already answered
        // it. It states what was observed and leaves the conclusion to the user: what this app can
        // see is when its own syncs ran, never what Android decided.
        val battery = card.findViewById<View>(R.id.account_battery)
        if (batteryExemptionAdvised(screen.report, isBatteryOptimisationExempt())) {
            battery.visibility = View.VISIBLE
            val missed = screen.report?.missedSlots ?: 0
            card.findViewById<TextView>(R.id.account_battery_evidence).text =
                resources.getQuantityString(R.plurals.battery_evidence_n, missed, missed)
            card.findViewById<Button>(R.id.account_battery_request).setOnClickListener { requestBatteryExemption() }
            card.findViewById<Button>(R.id.account_battery_dismiss).setOnClickListener { dismissBatteryPrompt(screen) }
        } else {
            battery.visibility = View.GONE
        }

        // Disabled while a run is in progress: a second request would only queue behind it.
        val syncNow = card.findViewById<Button>(R.id.account_sync_now)
        syncNow.isEnabled = !screen.syncing
        syncNow.setOnClickListener { requestManualSync(screen) }
        val syncAnyway = card.findViewById<Button>(R.id.account_sync_anyway)
        syncAnyway.isEnabled = !screen.syncing
        syncAnyway.setOnClickListener { requestManualSync(screen) }

        // After a failure the Credentials or the address are the likely thing to change, so the way
        // to them is a button rather than an overflow entry.
        val edit = card.findViewById<Button>(R.id.account_edit)
        edit.visibility = if (verdict.status == AccountStatus.FAILED) View.VISIBLE else View.GONE
        edit.setOnClickListener { configure(screen) }

        card.findViewById<View>(R.id.account_more).setOnClickListener { anchor -> showAccountMenu(anchor, screen) }
        return card
    }

    private fun bindHeader(card: View, label: String, highlighted: Boolean, chip: StatusChip) {
        val title = card.findViewById<TextView>(R.id.account_label)
        title.text = label
        if (highlighted) title.setTypeface(title.typeface, Typeface.BOLD)
        ViewCompat.setAccessibilityHeading(title, true)
        bindChip(card.findViewById(R.id.account_status_chip), chip)
    }

    /**
     * The chip's word, icon and colours. The error container for a failure, the secondary container
     * for every other state; the word is always there, so the colour is never the only signal.
     */
    private fun bindChip(chip: Chip, state: StatusChip) {
        chip.setText(state.labelResource())
        chip.setChipIconResource(state.iconResource())
        val container = if (state.isFailure()) {
            com.google.android.material.R.attr.colorErrorContainer
        } else {
            com.google.android.material.R.attr.colorSecondaryContainer
        }
        val onContainer = if (state.isFailure()) {
            com.google.android.material.R.attr.colorOnErrorContainer
        } else {
            com.google.android.material.R.attr.colorOnSecondaryContainer
        }
        val foreground = MaterialColors.getColor(chip, onContainer)
        chip.chipBackgroundColor = ColorStateList.valueOf(MaterialColors.getColor(chip, container))
        chip.setTextColor(foreground)
        chip.chipIconTint = ColorStateList.valueOf(foreground)
    }

    private fun showAccountMenu(anchor: View, screen: AccountScreen) {
        val popup = PopupMenu(this, anchor)
        popup.inflate(R.menu.menu_account)
        // The network actions wait for the one already out for this Account.
        popup.menu.setGroupEnabled(R.id.group_network, screen.davAccount.label !in checking)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_check_collections -> checkCollections(screen)
                R.id.action_add_collection -> addCollection(screen)
                R.id.action_test_connection -> diagnose(screen)
                R.id.action_edit_account -> configure(screen)
                R.id.action_sync_settings -> showSyncSettings(screen)
                R.id.action_disconnect -> confirmDisconnect(screen)
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        popup.show()
    }

    /**
     * The card for an Account whose configuration has been removed and whose data has not.
     *
     * Nothing here is a failure, so nothing here reads like one: no recorded outcome, no schedule,
     * no certificate, no Collections. Showing the last run's report would say a sync had failed,
     * and the truth is that no sync is coming.
     */
    private fun disconnectedCard(screen: AccountScreen, highlighted: Boolean): View {
        val card = LayoutInflater.from(this)
            .inflate(R.layout.row_account_disconnected, accountsContainer, false)
        bindHeader(card, screen.davAccount.label, highlighted, StatusChip.DISCONNECTED)
        card.findViewById<Button>(R.id.account_configure).setOnClickListener { configure(screen) }
        card.findViewById<Button>(R.id.account_remove).setOnClickListener { confirmDelete(screen) }
        return card
    }

    /**
     * Opens the setup screen on an Account that already exists: to edit a configured one, or to fill
     * a disconnected one in again. The Account is never removed on the way, so what it synced stays
     * where it is.
     */
    private fun configure(screen: AccountScreen) {
        startActivity(
            Intent(this, AccountSetupActivity::class.java)
                .putExtra(EXTRA_RECONFIGURE, screen.davAccount.label),
        )
    }

    private fun collectionRow(screen: AccountScreen, collection: DavCollection, parent: LinearLayout): View {
        val row = LayoutInflater.from(this).inflate(R.layout.row_collection, parent, false)
        val title = collectionTitle(collection)
        row.findViewById<TextView>(R.id.collection_name).text = title
        applyCollectionColor(row.findViewById(R.id.collection_color), collection.color)

        // Type, outcome and, when edits are not sent, "read-only", on the row's one summary line.
        // The Collection's URL is not here: it is the longest thing about a Collection and the least
        // often read, and it has a screen of its own to be read on.
        val report = screen.report?.collections?.firstOrNull { it.collectionId == collection.id }
        val parts = buildList {
            add(collectionTypeTitle(this@SettingsActivity, collection.type))
            add(getString(collectionRowStateResource(collection, report)))
            if (!collection.writable) add(getString(R.string.collection_read_only))
        }
        row.findViewById<TextView>(R.id.collection_summary).text =
            parts.joinToString(getString(R.string.collection_summary_separator))

        val check = row.findViewById<CheckBox>(R.id.collection_selected)
        check.contentDescription = getString(R.string.collection_select_named, title)
        check.isChecked = collection.selected
        // Listener last: re-rendering must not look like the user toggled something.
        check.setOnCheckedChangeListener { _, selected -> writeSelection(screen, collection, selected) }

        // The row carries the one control a list needs — is this synced — and hands the rest to a
        // screen with room to explain them. TalkBack announces where the tap goes.
        row.setOnClickListener {
            startActivity(CollectionSettingsActivity.intent(this, screen.account, collection))
        }
        ViewCompat.replaceAccessibilityAction(
            row,
            AccessibilityActionCompat.ACTION_CLICK,
            getString(R.string.collection_open_named, title),
            null,
        )
        return row
    }

    // ------------------------------------------------------------ actions

    /**
     * A manual sync bypasses every constraint, including the account's own unmetered-only rule and
     * its schedule, so "Sync now" and "Sync anyway" are one call.
     *
     * Without the provider permissions nothing is queued: the request goes out first, and the sync
     * follows from its answer. A sync queued ahead of the grant fails at the provider with an error
     * the framework does not retry.
     */
    private fun requestManualSync(screen: AccountScreen) {
        if (missingProviderPermissions().isNotEmpty()) {
            pendingSyncLabel = screen.davAccount.label
            askProviderPermissions()
            return
        }
        // The moment the user starts a sync is the moment an answer about failure notifications
        // means something; asking at first launch would mean nothing.
        requestNotificationPermissionIfNeeded()
        startSync(screen)
    }

    private fun startSync(screen: AccountScreen) {
        val requested = SyncScheduler.syncNow(screen.account, screen.davAccount.collections)
        showMessage(getString(if (requested) R.string.sync_requested else R.string.select_collection_first))
    }

    private fun writeSelection(screen: AccountScreen, collection: DavCollection, selected: Boolean) {
        executor.execute {
            // From the record as it is now, not from the list this card was drawn with: two quick
            // taps on different rows would otherwise have the second undo the first.
            val update = try {
                UiDependencies.accountStore(this)
                    .updateCollection(screen.account, collection.id) { it.copy(selected = selected) }
            } catch (e: Exception) {
                null
            }
            if (update == null) {
                main.post { if (isActive()) { showMessage(getString(R.string.change_failed)); refresh() } }
                return@execute
            }
            // §8: the schedule follows the selection, and it follows it here because this screen is
            // where an Account first comes to have something to sync.
            SyncScheduler.applySelection(this, screen.account, update.after)
            main.post { if (isActive()) refresh() }
        }
    }

    /**
     * §8's schedule for one Account: the interval and the unmetered-only rule, in one dialog.
     *
     * The interval list opens on the interval the Account is actually on. An interval this build
     * does not offer — userdata another build wrote — leaves nothing checked rather than checking
     * the first option, which would show an answer the Account does not have. Each change is written
     * as it is made, so the dialog needs no Save.
     */
    private fun showSyncSettings(screen: AccountScreen) {
        val view = layoutInflater.inflate(R.layout.dialog_sync_settings, null)
        val group = view.findViewById<RadioGroup>(R.id.sync_interval_group)
        val preferences = SyncPreferences(this)
        val current = preferences.intervalSeconds(screen.account)
        val rowHeight = (MIN_TOUCH_DP * resources.displayMetrics.density).toInt()
        var checkedId = View.NO_ID
        for (seconds in SyncPreferences.OFFERED_INTERVAL_SECONDS) {
            val option = MaterialRadioButton(this).apply {
                id = View.generateViewId()
                text = intervalLabel(this@SettingsActivity, seconds)
                minHeight = rowHeight
                tag = seconds
            }
            group.addView(option, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (seconds == current) checkedId = option.id
        }
        if (checkedId != View.NO_ID) group.check(checkedId)
        // Listeners last: setting the current state must not look like the user changing it.
        group.setOnCheckedChangeListener { radios, id ->
            val seconds = radios.findViewById<View>(id)?.tag as? Long ?: return@setOnCheckedChangeListener
            writeInterval(screen.account, seconds)
        }
        val unmetered = view.findViewById<CheckBox>(R.id.sync_unmetered_only)
        unmetered.isChecked = preferences.unmeteredOnly(screen.account)
        unmetered.setOnCheckedChangeListener { _, checked -> writeUnmeteredOnly(screen.account, checked) }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sync_settings)
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    /**
     * §8's unmetered-only setting, written where the sync engine reads it.
     *
     * Nothing on the card changes with it: whether a run is waiting is what that run recorded, not
     * what this toggle says, and re-rendering here would only redraw the same state.
     */
    private fun writeUnmeteredOnly(account: Account, enabled: Boolean) {
        executor.execute {
            try {
                SyncPreferences(this).setUnmeteredOnly(account, enabled)
            } catch (e: Exception) {
                main.post { if (isActive()) { showMessage(getString(R.string.change_failed)); refresh() } }
            }
        }
    }

    /**
     * The chosen interval is stored and the schedule is then re-applied from it, so it takes effect
     * now instead of at the next run: a periodic sync is a persisted job, and the platform only
     * learns of a change when it is told.
     *
     * The schedule is applied to the Collections as they are stored when this runs, not as the card
     * drew them: a checkbox tapped after the card was drawn is in the record and not in that copy,
     * and applying the copy would schedule a selection the Account no longer has.
     */
    private fun writeInterval(account: Account, seconds: Long) {
        executor.execute {
            try {
                SyncPreferences(this).setIntervalSeconds(account, seconds)
                val collections = UiDependencies.accountStore(this).list()
                    .firstOrNull { it.label == account.name }?.collections.orEmpty()
                SyncScheduler.applySelection(this, account, collections)
            } catch (e: Exception) {
                main.post { if (isActive()) { showMessage(getString(R.string.change_failed)); refresh() } }
                return@execute
            }
            main.post { if (isActive()) refresh() }
        }
    }

    /**
     * Whether Android already lets this app's background work run unrestrained.
     *
     * Read on every render rather than remembered: the user can change it in the system settings at
     * any moment, and the row that offers it must disappear as soon as it is granted.
     */
    private fun isBatteryOptimisationExempt(): Boolean =
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) ?: false

    /**
     * §8's exemption request.
     *
     * `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` is normal-protection, so the manifest declaration plus
     * this intent is the whole mechanism — there is no runtime grant to ask for. Google Play
     * restricts the permission to apps that can state a need for it, which this one can: a sync
     * provider whose periodic job is suppressed does not work. A published build would have to
     * declare that need, so the row is justified or dropped rather than the declaration kept
     * quietly.
     */
    private fun requestBatteryExemption() {
        // Re-checked at the tap: the row was rendered from what was true then, and the only way it
        // can be stale is that the user has since granted it in the system settings.
        if (isBatteryOptimisationExempt()) {
            refresh()
            return
        }
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.fromParts("package", packageName, null),
        )
        try {
            startActivity(intent)
        } catch (e: Exception) {
            // Some devices ship no screen for this; being told where it lives beats a button that
            // appears to do nothing.
            showMessage(getString(R.string.battery_unavailable))
        }
    }

    /**
     * §8's permanent dismissal, written to the Account's own userdata so the answer lasts exactly
     * as long as the evidence it silences: the prompt is offered once per Account, and an Account
     * that is removed takes the answer with it rather than leaving it to silence another.
     */
    private fun dismissBatteryPrompt(screen: AccountScreen) {
        executor.execute {
            try {
                SyncStatusStore(this).dismissBatteryPrompt(screen.account)
            } catch (e: Exception) {
                main.post { if (isActive()) showMessage(getString(R.string.change_failed)) }
                return@execute
            }
            main.post { if (isActive()) refresh() }
        }
    }

    /**
     * Runs one request to the server for an Account on [network], with the card showing progress
     * and the network actions disabled until it is done. One at a time per Account: a second tap
     * while the first is out would only queue a duplicate behind it.
     */
    private fun runNetwork(label: String, work: () -> Unit) {
        if (!checking.add(label)) return
        populate(lastScreens)
        network.execute {
            try {
                work()
            } finally {
                main.post {
                    checking.remove(label)
                    if (isActive()) populate(lastScreens)
                }
            }
        }
    }

    private fun checkCollections(screen: AccountScreen) = runNetwork(screen.davAccount.label) {
        val loaded = loadAccount(screen.account) ?: return@runNetwork
        val outcome = CollectionDiscovery.discover(
            factory = UiDependencies.httpClientFactory(this),
            classifier = UiDependencies.errorClassifier(),
            davAccount = loaded,
        )
        // §8: the walk is a sequence, and a sequence shown once in a dialog is gone the moment it
        // closes. WARN rather than INFO when it did not run to the end, when a step failed, or when
        // it found nothing — those are the outcomes someone comes back to the log to understand.
        SyncLog(this).appendDiscovery(
            loaded.label,
            outcome.logLevel,
            outcome.summary,
            outcome.notes,
        )
        if (!outcome.completed) {
            // §8: every attempt is surfaced with its outcome, including the ones that failed —
            // which is the whole difference between this and "couldn't find any services".
            val body = (listOf(outcome.summary) + outcome.notes).joinToString("\n")
            main.post { if (isActive()) showTextDialog(getString(R.string.refresh_collections), body) }
            return@runNetwork
        }
        // Merged into what is stored now, not into the list the card was drawn with: the walk was
        // out on the network for seconds, and a checkbox tapped meanwhile is in the record, not in
        // that snapshot. A walk in which a step failed retires nothing, because a Collection the
        // failed step would have listed is not gone.
        val update = try {
            UiDependencies.accountStore(this).updateCollections(screen.account) { current ->
                CollectionDiscovery.merge(current, outcome.collections, outcome.retiresMissing)
            }
        } catch (e: Exception) {
            null
        }
        if (update == null) {
            main.post { if (isActive()) showMessage(getString(R.string.change_failed)) }
            return@runNetwork
        }
        // A Collection discovered here arrives unselected, so this usually keeps a selection's
        // schedule as it was; an Account that had none is left unscheduled until one is chosen.
        SyncScheduler.applySelection(this, screen.account, update.after)
        // §8's cadence is one walk of an Account per day, and this is a walk: unstamped, the run
        // that follows would spend a second one on the same day the user has just asked. The stamp
        // also resets the backoff a failed daily walk built up. Stamped only here, where the walk
        // ran to the end and its result was stored.
        SyncPreferences(this).setLastEnumeratedAt(screen.account, System.currentTimeMillis())
        val added = update.after.size - update.before.size
        val counts = resources.getQuantityString(R.plurals.collections_checked_n, added, update.after.size, added)
        val body = (listOf(outcome.summary, counts) + outcome.notes).joinToString("\n")
        main.post {
            if (!isActive()) return@post
            showTextDialog(getString(R.string.refresh_collections), body)
            refresh()
        }
    }

    /**
     * The URL is checked inside the dialog, which stays open until it holds something that can be
     * sent: a dialog that closed on a typo would take the typo with it.
     */
    private fun addCollection(screen: AccountScreen) {
        val view = layoutInflater.inflate(R.layout.dialog_text_input, null)
        val input = view.findViewById<EditText>(R.id.text_input)
        input.doAfterTextChanged { input.fieldError(null) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.add_collection)
            .setView(view)
            .setPositiveButton(R.string.add_collection_positive, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val parsed = input.text.toString().trim().toHttpUrlOrNull()
            if (parsed == null) {
                input.fieldError(getString(R.string.collection_url_invalid))
                return@setOnClickListener
            }
            // The Account's client refuses a request to any other origin before it is sent, so a URL
            // on another server could only ever come back as a refusal. Said here, on the field.
            if (!sameOrigin(screen.davAccount.baseUrl, parsed.toString())) {
                val server = screen.davAccount.baseUrl.toHttpUrlOrNull()?.resolve("/")?.let { loggableUrl(it.toString()) }
                    ?: loggableUrl(screen.davAccount.baseUrl)
                input.fieldError(getString(R.string.collection_url_other_server, server))
                return@setOnClickListener
            }
            dialog.dismiss()
            probeCollection(screen, parsed.toString())
        }
    }

    /**
     * A pasted Collection URL skips discovery: one `PROPFIND Depth: 0` says whether the URL is an
     * address book or a calendar, and a URL that is neither is reported as what it actually said.
     */
    private fun probeCollection(screen: AccountScreen, url: String) = runNetwork(screen.davAccount.label) {
        val loaded = loadAccount(screen.account) ?: return@runNetwork
        val outcome = DavProbe.propfind(
            factory = UiDependencies.httpClientFactory(this),
            classifier = UiDependencies.errorClassifier(),
            davAccount = loaded,
            url = url,
            variant = getString(R.string.add_collection),
        )
        if (outcome.evidence.httpStatus != WEBDAV_MULTI_STATUS) {
            val message = getString(R.string.collection_check_failed, outcome.error.summary)
            main.post { if (isActive()) showErrorDialog(message, outcome.error) }
            return@runNetwork
        }
        val description = WebDavXml.collectionDescription(outcome.evidence.body)
        val type = description.type
        if (type == null) {
            main.post { if (isActive()) showMessage(getString(R.string.not_a_collection_plain)) }
            return@runNetwork
        }
        val collection = DavCollection(
            id = CollectionDiscovery.collectionId(url),
            url = url,
            type = type,
            displayName = description.displayName,
            color = null,
            // New Collections arrive unselected.
            selected = false,
            available = true,
            // Named by URL, so no walk will ever list it: pinned, or the next enumeration
            // retires the one Collection the user had to type out by hand.
            pinned = true,
        )
        // From the record as it is now: the probe above was a network round trip.
        val update = try {
            UiDependencies.accountStore(this).putCollection(screen.account, collection)
        } catch (e: Exception) {
            null
        }
        if (update == null) {
            main.post { if (isActive()) showMessage(getString(R.string.change_failed)) }
            return@runNetwork
        }
        // Re-adding a selected URL keeps the schedule it had; a new one is unselected and does not
        // start one.
        SyncScheduler.applySelection(this, screen.account, update.after)
        val name = collectionTitle(collection)
        main.post { if (isActive()) { showMessage(getString(R.string.collection_added, name)); refresh() } }
    }

    /**
     * Up to four requests, and only when the user asks: all Credentials, no Headers, no client
     * certificate, nothing. Each row is one request, never a retry, because a burst of
     * credential-varying requests is what an attack looks like and what gets a service token
     * rate-limited. A request identical to one already sent is skipped and said to be, and closing
     * the dialog stops the ones not sent yet.
     */
    private fun diagnose(screen: AccountScreen) {
        val view = layoutInflater.inflate(R.layout.dialog_diagnose, null)
        val progress = view.findViewById<TextView>(R.id.diagnose_progress)
        val rows = view.findViewById<LinearLayout>(R.id.diagnose_rows)
        val copy = view.findViewById<Button>(R.id.diagnose_copy)
        val transcript = StringBuilder()
        val closed = AtomicBoolean(false)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.diagnose_title, screen.davAccount.label))
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .create()
        dialog.setOnDismissListener { closed.set(true) }
        copy.setOnClickListener {
            copyToClipboard(this, getString(R.string.clip_label), transcript.toString().trimEnd())
        }
        dialog.show()

        fun addRow(name: String, result: String) {
            val row = layoutInflater.inflate(R.layout.row_diagnose, rows, false)
            row.findViewById<TextView>(R.id.diagnose_name).text = name
            row.findViewById<TextView>(R.id.diagnose_result).text = result
            rows.addView(row)
            transcript.append(name).append('\n').append(result).append("\n\n")
        }

        runNetwork(screen.davAccount.label) {
            val loaded = loadAccount(screen.account)
            if (loaded == null) {
                main.post { if (dialog.isShowing) progress.setText(R.string.diagnose_unreadable) }
                return@runNetwork
            }
            val plan = diagnosePlan(loaded)
            val total = plan.count { it is DiagnoseStep.Send }
            var sent = 0
            for (step in plan) {
                if (closed.get()) return@runNetwork
                val name = getString(step.variant)
                when (step) {
                    is DiagnoseStep.Skip -> {
                        val reason = getString(step.reason)
                        main.post { if (dialog.isShowing) addRow(name, reason) }
                    }

                    is DiagnoseStep.Send -> {
                        sent++
                        val number = sent
                        main.post {
                            if (dialog.isShowing) progress.text = getString(R.string.diagnose_progress, number, total)
                        }
                        val outcome = DavProbe.propfind(
                            factory = UiDependencies.httpClientFactory(this),
                            classifier = UiDependencies.errorClassifier(),
                            davAccount = step.account,
                            url = loaded.baseUrl,
                            variant = name,
                        )
                        val result = diagnoseRow(this, outcome, loaded.baseUrl)
                        main.post { if (dialog.isShowing) addRow(name, result) }
                    }
                }
            }
            main.post {
                if (!dialog.isShowing) return@post
                progress.setText(R.string.diagnose_done)
                copy.isEnabled = true
            }
        }
    }

    /**
     * Disconnecting keeps the synced contacts and events, and that is what happens when the user
     * says nothing more. Deleting them is a checkbox inside the confirmation, so the outcome that
     * destroys them is reached for rather than fallen into (ADR 0002).
     */
    private fun confirmDisconnect(screen: AccountScreen) {
        val view = layoutInflater.inflate(R.layout.dialog_remove_account, null)
        view.findViewById<TextView>(R.id.remove_message).setText(R.string.disconnect_message)
        val alsoDelete = view.findViewById<CheckBox>(R.id.remove_also_delete)
        alsoDelete.setText(R.string.remove_also_delete)
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.disconnect_title, screen.davAccount.label))
            .setView(view)
            .setPositiveButton(R.string.disconnect_account) { _, _ ->
                if (alsoDelete.isChecked) delete(screen) else disconnect(screen)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** A disconnected Account has nothing left to disconnect, so its one removal is the whole one. */
    private fun confirmDelete(screen: AccountScreen) {
        val view = layoutInflater.inflate(R.layout.dialog_remove_account, null)
        view.findViewById<TextView>(R.id.remove_message).setText(R.string.delete_message)
        view.findViewById<View>(R.id.remove_also_delete).visibility = View.GONE
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.delete_title, screen.davAccount.label))
            .setView(view)
            .setPositiveButton(R.string.delete_account) { _, _ -> delete(screen) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Keeps the Account and its rows, and takes away what made it a server. */
    private fun disconnect(screen: AccountScreen) {
        remove(screen, getString(R.string.account_disconnected_named, screen.davAccount.label)) { store ->
            store.disconnect(screen.account)
        }
    }

    /**
     * Removes the Account, and with it its rows: the providers reap the rows of an account that is
     * gone (spec §7), so removing the account is the only way to take them, and it is what was asked
     * for. Nothing is disconnected first, because nothing of the Account is left to keep.
     */
    private fun delete(screen: AccountScreen) {
        remove(screen, getString(R.string.account_removed, screen.davAccount.label)) { store ->
            store.delete(screen.account)
        }
    }

    private fun remove(screen: AccountScreen, done: String, change: (AccountStore) -> Unit) {
        val label = screen.davAccount.label
        executor.execute {
            try {
                // While the Account still exists, because the schedule is the framework's and is keyed
                // by the Account's name and type: a periodic job left behind would wake the device to
                // sync an Account nothing resolves.
                SyncScheduler.cancel(screen.account)
                change(UiDependencies.accountStore(this))
            } catch (e: Exception) {
                main.post { if (isActive()) { showMessage(getString(R.string.remove_failed, label)); refresh() } }
                return@execute
            }
            // Each is about an Account that no longer syncs; one that fails must not stop the others.
            runCatching { SyncStatusStore(this).clear(screen.account) }
            runCatching { SyncLog(this).forget(label) }
            runCatching { SyncNotifications(this).dismiss(label) }
            main.post { if (isActive()) { showMessage(done); refresh() } }
        }
    }

    // ------------------------------------------------------------ export and import

    /**
     * One file with every Account and its secrets, which is the copy that can leave the device:
     * ADR-0001's on-device store is wrapped in a Keystore key a restore does not carry.
     *
     * The document is chosen first and the passphrase second, so the passphrase is never held
     * while another app's picker is on screen and could outlive this one. Giving up after the
     * document exists deletes it, so an abandoned export does not leave an empty file behind.
     */
    private fun exportAccounts() {
        createDocument.launch(getString(R.string.export_filename))
    }

    private fun askExportPassphrase(uri: Uri) {
        exportDialog?.dismiss()
        exportDialog = passphraseDialog(
            titleRes = R.string.export_accounts,
            noteRes = R.string.export_note,
            confirm = true,
            onCancel = { abandonExport(uri) },
        ) { passphrase ->
            pendingExportUri = null
            exportDialog = null
            writeExport(uri, passphrase)
        }
    }

    /** The document exists and nothing will be written into it, so it goes. */
    private fun abandonExport(uri: Uri) {
        pendingExportUri = null
        exportDialog = null
        executor.execute {
            runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
            main.post { if (isActive()) showMessage(getString(R.string.export_interrupted)) }
        }
    }

    private fun importAccounts() {
        openDocument.launch(arrayOf("application/json", "text/plain"))
    }

    private fun askImportPassphrase(uri: Uri) {
        passphraseDialog(R.string.import_accounts, R.string.import_note, confirm = false) { passphrase ->
            readImport(uri, passphrase)
        }
    }

    /**
     * A typo in a backup passphrase makes the file unreadable for good, which is why export asks
     * for it twice.
     *
     * [onCancel] runs when the user backs out, by the button or by Back, and not when the dialog is
     * dismissed by the screen going away.
     */
    private fun passphraseDialog(
        titleRes: Int,
        noteRes: Int,
        confirm: Boolean,
        onCancel: (() -> Unit)? = null,
        onPassphrase: (String) -> Unit,
    ): AlertDialog {
        val view = layoutInflater.inflate(R.layout.dialog_passphrase, null)
        view.findViewById<TextView>(R.id.passphrase_note).setText(noteRes)
        val first = view.findViewById<EditText>(R.id.passphrase_input)
        val second = view.findViewById<EditText>(R.id.passphrase_repeat)
        first.doAfterTextChanged { first.fieldError(null) }
        second.doAfterTextChanged { second.fieldError(null) }
        // Import asks once, so the whole box goes rather than the field alone — hiding only the
        // field would leave an empty outlined row under the first one.
        if (!confirm) view.findViewById<View>(R.id.passphrase_repeat_box).visibility = View.GONE
        val settled = AtomicBoolean(false)
        val cancel = { if (settled.compareAndSet(false, true)) onCancel?.invoke() }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setView(view)
            .setPositiveButton(if (confirm) R.string.export_start else R.string.import_start, null)
            .setNegativeButton(R.string.cancel) { _, _ -> cancel() }
            .setOnCancelListener { cancel() }
            .create()
        // A stray tap beside the dialog is not a decision to abandon an export.
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val passphrase = first.text.toString()
            when {
                passphrase.isEmpty() -> first.fieldError(getString(R.string.passphrase_required))
                confirm && passphrase.length < MIN_PASSPHRASE -> first.fieldError(
                    resources.getQuantityString(R.plurals.passphrase_short_n, MIN_PASSPHRASE, MIN_PASSPHRASE),
                )

                confirm && passphrase != second.text.toString() ->
                    second.fieldError(getString(R.string.passphrase_mismatch))

                else -> {
                    settled.set(true)
                    dialog.dismiss()
                    onPassphrase(passphrase)
                }
            }
        }
        return dialog
    }

    private fun writeExport(uri: Uri, passphrase: String) {
        showMessage(getString(R.string.export_working))
        executor.execute {
            val store = UiDependencies.accountStore(this)
            val loaded = ArrayList<DavAccount>()
            val certificates = HashMap<String, AccountExport.ImportedCertificate>()
            val unreadable = ArrayList<String>()
            val withoutCertificate = ArrayList<String>()
            // A disconnected Account has no address and no Credentials, so there is nothing of it to
            // carry; importing it would only make a second disconnected Account.
            store.list().filter { it.baseUrl.isNotEmpty() }.forEach { listed ->
                // list() never touches the Keystore and returns header names with empty values, so
                // an export built on it would ship blanks; load() is the only source of secrets.
                try {
                    val account = store.load(listed.androidAccount) ?: return@forEach
                    if (account.certificate is ClientCertificateSource.Imported) {
                        // An imported identity is the one credential a restore cannot rebuild, so it
                        // is carried whole: the archive this app re-wrapped, and its own passphrase.
                        // One that cannot be read is left out and named, rather than written as a
                        // record that claims an identity the file does not hold.
                        val certificate = runCatching {
                            UiDependencies.importedCertificate(this, listed.androidAccount)
                        }.getOrNull()
                        if (certificate == null) {
                            withoutCertificate += listed.label
                            loaded += account.copy(certificate = null)
                        } else {
                            certificates[account.label] = certificate
                            loaded += account
                        }
                    } else {
                        loaded += account
                    }
                } catch (e: CredentialsUnreadableException) {
                    // Refusing to write blanks beats writing a file that fails as a bad password.
                    unreadable += listed.label
                }
            }
            try {
                val document = AccountExport.encode(loaded, certificates, passphrase.toCharArray())
                contentResolver.openOutputStream(uri)?.use { it.write(document.toByteArray(Charsets.UTF_8)) }
                    ?: error("the picked file could not be opened for writing")
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                main.post { if (isActive()) showMessage(getString(R.string.export_failed_plain)) }
                return@execute
            }
            val lines = buildList {
                add(resources.getQuantityString(R.plurals.export_done_n, loaded.size, loaded.size))
                if (unreadable.isNotEmpty()) add(getString(R.string.export_skipped_names, quotedNames(unreadable)))
                if (withoutCertificate.isNotEmpty()) {
                    add(getString(R.string.export_no_certificate, quotedNames(withoutCertificate)))
                }
            }
            main.post { if (isActive()) showResultDialog(lines) }
        }
    }

    private fun readImport(uri: Uri, passphrase: String) {
        showMessage(getString(R.string.import_working))
        executor.execute {
            val document = try {
                contentResolver.openInputStream(uri)?.use {
                    readBounded(it).toString(Charsets.UTF_8)
                } ?: error("the picked file could not be opened")
            } catch (e: FileTooLargeException) {
                val message = getString(R.string.import_too_large, e.maxMegabytes)
                main.post { if (isActive()) showMessage(message) }
                return@execute
            } catch (e: Exception) {
                main.post { if (isActive()) showMessage(getString(R.string.import_failed_plain)) }
                return@execute
            }
            // Every refusal is named for what the user can do about it, and none of them names a class.
            val entries = try {
                AccountExport.decode(document, passphrase.toCharArray())
            } catch (e: NotAnExportException) {
                post(getString(R.string.import_not_export))
                return@execute
            } catch (e: AccountExport.UnknownFormatVersionException) {
                // Never guessed: a file from a format this build does not know is refused whole.
                post(getString(R.string.import_version, e.version))
                return@execute
            } catch (e: AccountExport.WrongPassphraseException) {
                post(getString(R.string.import_wrong_passphrase))
                return@execute
            } catch (e: FileTooLargeException) {
                post(getString(R.string.import_too_large, e.maxMegabytes))
                return@execute
            } catch (e: Exception) {
                post(getString(R.string.import_failed_plain))
                return@execute
            }
            sortImport(entries)
        }
    }

    /** One message, shown when the screen is still there to show it. */
    private fun post(message: String) {
        main.post { if (isActive()) showMessage(message) }
    }

    /** What happened to each Account in an import file, gathered for the one result dialog. */
    /** Account labels inside a sentence: each in straight quotes, joined with commas and "and". */
    private fun quotedNames(labels: List<String>): String = joinParts(labels.map { "\"$it\"" })

    private class ImportTally {
        val imported = ArrayList<String>()
        val filledIn = ArrayList<String>()
        val skipped = ArrayList<String>()
        val failed = ArrayList<String>()
        val withoutCertificate = ArrayList<String>()

        /**
         * One sentence per imported Account with a Header value HTTP cannot carry. The export does not
         * check values, and an Account saved by an older build may hold a pasted invisible space; it
         * is imported anyway, so the user can type the value again, and named here so the first sync
         * failing is not how they find out.
         */
        val illegalHeaders = ArrayList<String>()

        /** Configured here, with Credentials this phone can no longer read: replaced only on a yes. */
        val replaceable = ArrayList<AccountExport.Entry>()
    }

    /**
     * Sorts every Account in the file into what happens to it.
     *
     * A label that is new here is created. A disconnected one is filled in again, which is what the
     * store's create permits for that state. A configured one whose Credentials still load is left
     * as it is, because importing is additive; one whose Credentials cannot be read any more is
     * offered for replacing, which is the case the export exists for after a restore.
     */
    private fun sortImport(entries: List<AccountExport.Entry>) {
        val store = UiDependencies.accountStore(this)
        val stored = store.list().associateBy { it.label }
        val tally = ImportTally()
        entries.forEach { entry ->
            val label = entry.account.label
            val prior = stored[label]
            when {
                prior == null -> importNew(store, entry, tally)
                prior.baseUrl.isEmpty() -> fillIn(store, entry, tally)
                else -> try {
                    val loaded = store.load(prior.androidAccount)
                    val opens = { UiDependencies.clientCertificateStore(this).identity(prior.androidAccount) != null }
                    if (loaded != null && certificateNeedsRepair(loaded, entry, opens)) {
                        tally.replaceable += entry
                    } else {
                        tally.skipped += label
                    }
                } catch (e: CredentialsUnreadableException) {
                    tally.replaceable += entry
                } catch (e: Exception) {
                    tally.skipped += label
                }
            }
        }
        main.post {
            if (!isActive()) return@post
            if (tally.replaceable.isEmpty()) showImportResult(tally) else askReplace(tally)
        }
    }

    /**
     * The record as it will be written: an entry naming an imported identity the file does not carry
     * would claim an identity nothing can produce, so it is written without one and named.
     */
    private fun importable(entry: AccountExport.Entry): DavAccount =
        if (entry.account.certificate is ClientCertificateSource.Imported && entry.importedCertificate == null) {
            entry.account.copy(certificate = null)
        } else {
            entry.account
        }

    private fun lostCertificate(entry: AccountExport.Entry): Boolean =
        entry.account.certificate is ClientCertificateSource.Imported && entry.importedCertificate == null

    /** A new Account that fails part way is removed again: half an import is not an Account. */
    private fun importNew(store: AccountStore, entry: AccountExport.Entry, tally: ImportTally) {
        val account = importable(entry)
        var created = false
        try {
            store.create(account)
            created = true
            finishImport(account, entry)
            tally.imported += account.label
            if (lostCertificate(entry)) tally.withoutCertificate += account.label
            checkHeaders(account, tally)
        } catch (e: Exception) {
            if (created) {
                runCatching { SyncScheduler.cancel(account.androidAccount) }
                runCatching { store.delete(account.androidAccount) }
            }
            tally.failed += account.label
        }
    }

    /**
     * A disconnected Account set up again from the file. Never deleted on failure: its synced rows
     * belong to it, and deleting it would take them.
     */
    private fun fillIn(store: AccountStore, entry: AccountExport.Entry, tally: ImportTally) {
        val account = importable(entry)
        try {
            store.create(account)
            finishImport(account, entry)
            tally.filledIn += account.label
            if (lostCertificate(entry)) tally.withoutCertificate += account.label
            checkHeaders(account, tally)
        } catch (e: Exception) {
            tally.failed += account.label
        }
    }

    /** The first Header value of [account] that HTTP cannot carry, named by Header and position only. */
    private fun checkHeaders(account: DavAccount, tally: ImportTally) {
        for (header in account.headers) {
            // The name first, and never shown: a name that fails may hold a pasted value.
            val badName = firstIllegalHeaderNameChar(header.name)
            if (badName != null) {
                tally.illegalHeaders += getString(R.string.import_header_name_illegal, "\"${account.label}\"", badName + 1)
                return
            }
            val illegal = firstIllegalHeaderChar(header.value) ?: continue
            tally.illegalHeaders += getString(R.string.import_header_illegal, "\"${account.label}\"", header.name, illegal + 1)
            return
        }
    }

    /** Written after the Account exists, which is where the archive belongs; then scheduled. */
    private fun finishImport(account: DavAccount, entry: AccountExport.Entry) {
        entry.importedCertificate?.let {
            UiDependencies.restoreImportedCertificate(this, account.androidAccount, it)
        }
        SyncScheduler.applySelection(this, account.androidAccount, account.collections)
    }

    /** Asked once, for every such Account together: they are all the same decision. */
    private fun askReplace(tally: ImportTally) {
        val names = quotedNames(tally.replaceable.map { it.account.label })
        val decided = AtomicBoolean(false)
        val keep = {
            if (decided.compareAndSet(false, true)) {
                tally.replaceable.forEach { tally.skipped += it.account.label }
                tally.replaceable.clear()
                showImportResult(tally)
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_replace_title)
            .setMessage(getString(R.string.import_replace_message, names))
            .setPositiveButton(R.string.import_replace) { _, _ ->
                if (decided.compareAndSet(false, true)) replace(tally)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> keep() }
            .setOnCancelListener { keep() }
            .show()
    }

    /**
     * Replaces Credentials this phone can no longer read with the file's. Never deleted on failure:
     * the Account and its rows were here before the import.
     */
    private fun replace(tally: ImportTally) {
        executor.execute {
            val store = UiDependencies.accountStore(this)
            tally.replaceable.forEach { entry ->
                val account = importable(entry)
                try {
                    store.save(account)
                    val certificate = entry.importedCertificate
                    if (certificate != null) {
                        UiDependencies.restoreImportedCertificate(this, account.androidAccount, certificate)
                    } else {
                        // An archive the old Credentials held is unreadable with them, and the record
                        // no longer names it.
                        UiDependencies.clientCertificateStore(this).remove(account.androidAccount)
                    }
                    SyncScheduler.applySelection(this, account.androidAccount, account.collections)
                    tally.imported += account.label
                    if (lostCertificate(entry)) tally.withoutCertificate += account.label
                    checkHeaders(account, tally)
                } catch (e: Exception) {
                    tally.failed += account.label
                }
            }
            tally.replaceable.clear()
            main.post { if (isActive()) showImportResult(tally) }
        }
    }

    private fun showImportResult(tally: ImportTally) {
        val lines = buildList {
            add(resources.getQuantityString(R.plurals.import_done_n, tally.imported.size, tally.imported.size))
            if (tally.filledIn.isNotEmpty()) {
                add(resources.getQuantityString(R.plurals.import_filled_in, tally.filledIn.size, quotedNames(tally.filledIn)))
            }
            // An Account already on this phone keeps what it has: importing is additive.
            if (tally.skipped.isNotEmpty()) {
                add(resources.getQuantityString(R.plurals.import_skipped_names, tally.skipped.size, quotedNames(tally.skipped)))
            }
            if (tally.withoutCertificate.isNotEmpty()) {
                add(getString(R.string.import_no_certificate_names, quotedNames(tally.withoutCertificate)))
            }
            if (tally.failed.isNotEmpty()) add(getString(R.string.import_failed_names, quotedNames(tally.failed)))
            addAll(tally.illegalHeaders)
        }
        showResultDialog(lines)
        refresh()
    }

    /** An import's or an export's outcome, one group per paragraph. */
    private fun showResultDialog(lines: List<String>) {
        val view = layoutInflater.inflate(R.layout.dialog_import_result, null)
        view.findViewById<TextView>(R.id.import_result_body).text = lines.joinToString("\n\n")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_export_result_title)
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    // ------------------------------------------------------------ notifications

    /**
     * Asked when the user starts a sync by hand, after the provider permissions, never at first
     * launch: the question is only meaningful next to the thing that would produce the notification.
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.notifications_title)
            .setMessage(R.string.notifications_message)
            .setPositiveButton(R.string.notifications_allow) { _, _ ->
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            .setNegativeButton(R.string.notifications_later, null)
            .show()
    }

    // ------------------------------------------------------------ provider permissions

    private val providerPermissionNames = arrayOf(
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.WRITE_CONTACTS,
        Manifest.permission.READ_CALENDAR,
        Manifest.permission.WRITE_CALENDAR,
    )

    private fun missingProviderPermissions(): List<String> = providerPermissionNames.filter {
        ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
    }

    /**
     * The banner stays while any of the four is missing, and its button says what it will do: ask,
     * or, once Android has stopped asking, open the app's settings where the grant now lives.
     */
    private fun updatePermissionBanner() {
        val missing = missingProviderPermissions()
        if (missing.isEmpty()) providerPermissionsDeniedForGood = false
        permissionBanner.visibility = if (missing.isEmpty()) View.GONE else View.VISIBLE
        permissionButton.setText(
            if (providerPermissionsDeniedForGood) R.string.permission_open_settings else R.string.permission_allow,
        )
    }

    private fun onPermissionButton() {
        if (providerPermissionsDeniedForGood) openAppSettings() else askProviderPermissions()
    }

    /** The system's own request, or the way to the settings when Android will not show it again. */
    private fun askProviderPermissions() {
        val missing = missingProviderPermissions()
        if (missing.isEmpty()) return
        if (providerPermissionsDeniedForGood) {
            pendingSyncLabel = null
            showMessage(getString(R.string.permission_denied_message), R.string.permission_open_settings) {
                openAppSettings()
            }
            return
        }
        providerPermissions.launch(missing.toTypedArray())
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
            )
        } catch (e: Exception) {
            showMessage(getString(R.string.permission_denied_message))
        }
    }

    /**
     * Asked once per visit when a configured Account exists, with the reason first: these are
     * ordinary personal-data permissions a user is right to refuse, but refusing them means the app
     * cannot work at all, and a silent failure would be the worst of the three outcomes.
     */
    private fun requestProviderPermissionsIfNeeded() {
        if (missingProviderPermissions().isEmpty() || providerPermissionsDeniedForGood) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.provider_permissions_title)
            .setMessage(R.string.provider_permissions_message)
            .setPositiveButton(R.string.provider_permissions_allow) { _, _ -> askProviderPermissions() }
            .setNegativeButton(R.string.provider_permissions_later, null)
            .show()
    }

    // ------------------------------------------------------------ plumbing

    /** Null when the credentials cannot be read: the caller has already reported why. */
    private fun loadAccount(account: Account): DavAccount? = try {
        UiDependencies.accountStore(this).load(account)
    } catch (e: CredentialsUnreadableException) {
        main.post { if (isActive()) showCredentialsUnreadable(e) }
        null
    }

    private fun showCredentialsUnreadable(cause: Throwable) {
        val error = credentialsUnreadable(cause)
        showErrorDialog(error.summary, error)
    }

    private fun showErrorDialog(title: String, error: SyncError) {
        showTextDialog(title, errorDetails(this, error))
    }

    private fun showTextDialog(title: String, body: String) {
        val view = layoutInflater.inflate(R.layout.dialog_text, null)
        view.findViewById<TextView>(R.id.text_body).text = body
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    /** A one-sentence confirmation, above the floating button rather than under it. */
    private fun showMessage(text: String, actionRes: Int? = null, action: (() -> Unit)? = null) {
        val bar = Snackbar.make(root, text, Snackbar.LENGTH_LONG)
        if (addAccountButton.isShown) bar.anchorView = addAccountButton
        if (actionRes != null && action != null) bar.setAction(actionRes) { action() }
        bar.show()
    }

    private fun isActive(): Boolean = !isFinishing && !isDestroyed

    private companion object {
        const val WEBDAV_MULTI_STATUS = 207
        const val MIN_PASSPHRASE = 8
        const val MIN_TOUCH_DP = 48
        const val REFRESH_DEBOUNCE_MS = 300L

        const val KEY_PENDING_SYNC = "pendingSync"
        const val KEY_ASKED_PERMISSIONS = "askedProviderPermissions"
        const val KEY_DENIED_FOR_GOOD = "providerPermissionsDeniedForGood"
        const val KEY_PENDING_EXPORT = "pendingExport"
    }
}

/**
 * True when a configured Account names an imported certificate that will not open and the file
 * carries one: the Account is offered for replacing rather than left as it is.
 *
 * The record is written before the archive, so a restore that failed part way leaves an Account
 * whose password and Headers load and whose certificate does not. Skipping it as configured would
 * make the archive in the file the one copy that can never be put back. [opens] is asked last, and
 * only for such an Account, because it decrypts the stored archive.
 */
internal fun certificateNeedsRepair(stored: DavAccount, entry: AccountExport.Entry, opens: () -> Boolean): Boolean =
    stored.certificate is ClientCertificateSource.Imported &&
        entry.importedCertificate != null &&
        !opens()
