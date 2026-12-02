package app.davkeep.ui

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountAuthenticatorResponse
import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.security.KeyChain
import android.security.KeyChainAliasCallback
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import java.util.concurrent.Executors
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import app.davkeep.R
import app.davkeep.core.ACCOUNT_TYPE
import app.davkeep.core.AccountExistsException
import app.davkeep.core.AccountStore
import app.davkeep.core.CertificateImportResult
import app.davkeep.core.ClientCertificateInfo
import app.davkeep.core.ClientCertificateSource
import app.davkeep.core.ClientCertificateStore
import app.davkeep.core.CollectionUpdate
import app.davkeep.core.CredentialsUnreadableException
import app.davkeep.core.DavAccount
import app.davkeep.core.ErrorClass
import app.davkeep.core.FileTooLargeException
import app.davkeep.core.readBounded
import app.davkeep.error.ErrorSummary
import app.davkeep.error.credentialsUnreadable
import app.davkeep.net.CrossOriginRequestRefused
import app.davkeep.net.firstIllegalHeaderChar
import app.davkeep.net.firstIllegalHeaderNameChar
import app.davkeep.net.loggableUrl
import app.davkeep.sync.SyncPreferences
import app.davkeep.sync.SyncScheduler

/**
 * The label of an Account that already exists, to edit it or fill its configuration in again.
 *
 * A label rather than the whole record: the record is read from the store, and passing one through
 * an Intent would be passing a copy that can disagree with it.
 */
internal const val EXTRA_RECONFIGURE: String = "app.davkeep.reconfigure"

/**
 * Creating or editing one Account: its base URL, the headers and client certificate that
 * authenticate it, and an optional username and password.
 *
 * Only the base URL is required. Nothing here refuses a save for want of a credential, because an
 * unauthenticated server is a real configuration and a form rule would reject it; what the server
 * actually does is reported by the check that runs after the save.
 *
 * The client certificate is offered two ways, as alternatives: an alias in the system KeyChain, and
 * a `.p12` file this app holds itself. They fail differently — the alias stops resolving after a
 * device restore, an imported archive travels inside the Account's own encrypted export — so the
 * screen keeps them apart and names the one an Account has.
 *
 * Editing an Account fills the form from its record, which holds no secrets: the address, the
 * username, the certificate source and the Header names. A Header value or a password is never shown
 * again; an empty field keeps the stored one, and typing replaces it.
 */
class AccountSetupActivity : AppCompatActivity(), KeyChainAliasCallback {

    private lateinit var urlInput: EditText
    private lateinit var urlBox: TextInputLayout
    private lateinit var labelInput: EditText
    private lateinit var labelNote: TextView

    /** The note under the URL, which only ever says one thing: this address is not encrypted. */
    private lateinit var urlNote: TextView

    /** Why the address is locked, or where a username and password typed into it went. */
    private lateinit var urlInfo: TextView

    /** The note's own colour, put back when the label stops colliding with an account. */
    private var labelNoteColor: Int = 0

    /**
     * The labels already on the device. Read once, because the only thing that can add one while
     * this screen is open is this screen, and it reads again when it does. Stale the other way —
     * an account removed elsewhere leaves a warning behind — which is why it warns and does not
     * decide: the save is what refuses.
     */
    private var knownLabels: Set<String> = emptySet()

    private lateinit var headerRows: LinearLayout
    private lateinit var certStatusView: TextView
    private lateinit var certDetailsView: TextView
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var saveButton: Button
    private lateinit var saveProgress: TextView
    private lateinit var probeCard: LinearLayout
    private lateinit var probeSaved: TextView
    private lateinit var probeSummary: TextView
    private lateinit var probeDetails: TextView
    private lateinit var probeToggle: Button
    private lateinit var useAddressButton: Button

    /** Colors to return to: only the certificate section is ever recoloured, and only to warn. */
    private var certStatusColor = 0
    private var certDetailsColor = 0

    private var certificate: ClientCertificateSource? = null

    /** What the imported archive says about itself, once it has been read. */
    private var importedInfo: ClientCertificateInfo? = null

    /** A picked archive, held until the Account exists to hold it. */
    private var pendingImport: PendingImport? = null

    /** Whether the folded sections are open. Carried across a rotation with the rest of the form. */
    private var advancedOpen = false

    /** Set by "Clear password"; typed text clears it again, so the intent is never stale. */
    private var passwordCleared = false

    /** The last label this screen derived from the URL, so a typed label is never overwritten. */
    private var derivedLabel: String? = null
    private var stored = false

    /**
     * Whether the address is fixed: a connected Account being edited. Its address is what its synced
     * rows came from, and pointing it elsewhere would mix two servers' data in one Account.
     */
    private var urlLocked = false

    /**
     * The names of the Headers the Account already has a value for, in their stored order, so that
     * a position in it is a [HeaderRowInput.storedIndex]. An empty field keeps a stored value only
     * when [storedPositions] finds it one; any other empty field would save a Header with nothing
     * in it.
     */
    private val savedHeaderNames = ArrayList<String>()

    /** Where the server moved this address to, while "Use this address" is on offer. */
    private var movedTo: String? = null

    /**
     * Whether the stored record has been put into the form of an Account being edited. Kept across
     * a rotation, so a screen recreated before the record arrived reads it again.
     */
    private var prefilled = false

    /** Whether the stored record is still being read. Save waits for it. */
    private var prefillPending = false

    /**
     * Whether anything on this screen has reported a problem worth reading.
     *
     * A save that reports nothing closes the screen, so every report has to be able to stop that:
     * a certificate that would not import is reported in the card and would otherwise vanish behind
     * a screen closing on the probe's verdict, which knows nothing about it.
     */
    private var reportedProblem = false
    private var authenticatorResponse: AccountAuthenticatorResponse? = null
    private var detailsText = ""

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val openDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) readArchive(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_account_setup)

        UiSyncWiring.install(this)

        urlInput = findViewById(R.id.url_input)
        urlBox = findViewById(R.id.url_input_box)
        labelInput = findViewById(R.id.label_input)
        labelNote = findViewById(R.id.label_note)
        labelNoteColor = labelNote.currentTextColor
        urlNote = findViewById(R.id.url_note)
        urlNote.setText(R.string.url_cleartext)
        urlInfo = findViewById(R.id.url_info)
        headerRows = findViewById(R.id.header_rows)
        certStatusView = findViewById(R.id.cert_status)
        certDetailsView = findViewById(R.id.cert_details)
        usernameInput = findViewById(R.id.username_input)
        passwordInput = findViewById(R.id.password_input)
        saveButton = findViewById(R.id.save_account)
        saveProgress = findViewById(R.id.save_progress)
        probeCard = findViewById(R.id.probe_card)
        probeSaved = findViewById(R.id.probe_saved)
        probeSummary = findViewById(R.id.probe_summary)
        probeDetails = findViewById(R.id.probe_details)
        probeToggle = findViewById(R.id.probe_details_toggle)
        useAddressButton = findViewById(R.id.probe_use_address)
        certStatusColor = certStatusView.currentTextColor
        certDetailsColor = certDetailsView.currentTextColor

        authenticatorResponse = IntentCompat.getParcelableExtra(
            intent,
            AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE,
            AccountAuthenticatorResponse::class.java,
        )

        urlInput.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) defaultLabelFromUrl() }
        // The up arrow is Back, through the same dispatcher, so leaving without saving still tells
        // the authenticator the account was cancelled.
        setSupportActionBar(findViewById(R.id.setup_toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setTitle(R.string.add_account)
        findViewById<MaterialToolbar>(R.id.setup_toolbar).setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
        findViewById<View>(R.id.setup_advanced_row).setOnClickListener { applyAdvanced(!advancedOpen) }
        findViewById<Button>(R.id.add_header).setOnClickListener { addHeaderRow("", "") }
        findViewById<Button>(R.id.cloudflare_shortcut).setOnClickListener { seedProxyHeaders() }
        findViewById<Button>(R.id.choose_certificate).setOnClickListener { chooseCertificate() }
        findViewById<Button>(R.id.import_certificate).setOnClickListener { importCertificate() }
        findViewById<Button>(R.id.clear_certificate).setOnClickListener { clearCertificate() }
        findViewById<Button>(R.id.clear_password).setOnClickListener { clearPassword() }
        // Material's box keeps its error until something clears it, and a complaint that the URL is
        // missing has no business sitting under a field that now has one.
        urlInput.doAfterTextChanged {
            urlInput.fieldError(null)
            updateUrlNote()
        }
        // The label can arrive without being typed: it is derived from the host when the URL field
        // loses focus, and Save derives it too.
        labelInput.doAfterTextChanged { updateLabelNote() }
        passwordInput.doAfterTextChanged { text -> if (!text.isNullOrEmpty()) passwordCleared = false }
        saveButton.setOnClickListener { save() }
        probeToggle.setOnClickListener { toggleDetails() }
        useAddressButton.setOnClickListener { useMovedAddress() }
        findViewById<Button>(R.id.probe_copy).setOnClickListener {
            copyToClipboard(this, getString(R.string.clip_label), detailsText.ifEmpty { probeSummary.text.toString() })
        }
        findViewById<Button>(R.id.probe_close).setOnClickListener { finish() }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!stored) {
                        authenticatorResponse?.onError(AccountManager.ERROR_CODE_CANCELED, "Account setup cancelled")
                    }
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            },
        )
        executor.execute {
            val labels = try {
                // Configured accounts only: a disconnected one is a label the user can fill in
                // again, and warning about it would make the honest case look like the dangerous one.
                UiDependencies.accountStore(this).list()
                    .filter { it.baseUrl.isNotEmpty() }
                    .map { it.label }
                    .toSet()
            } catch (e: Exception) {
                // A record that cannot be read is not this screen's to report — the save says so
                // when it gets there — and an empty set costs only the warning.
                emptySet()
            }
            main.post {
                if (isActive()) {
                    knownLabels = labels
                    updateLabelNote()
                }
            }
        }
        // An Account that already exists, being edited or configured again. The label is its
        // identity and is not changed here, and treating it as stored is what makes the save an
        // update rather than a registration — AccountStore.save, not AccountStore.create.
        val existing = intent.getStringExtra(EXTRA_RECONFIGURE)
        if (existing != null) {
            stored = true
            labelInput.setText(existing)
            findViewById<TextInputLayout>(R.id.label_input_box).isEnabled = false
            updateLabelNote()
            supportActionBar?.setTitle(R.string.edit_account)
            // A rotation restores the form as the user left it, so the record is read only until it
            // has been applied: reading it again would put back what the user had changed. A
            // rotation before the first read landed restored an empty form, though, and that must
            // read the record again, or Save would write the empty form over it.
            if (savedInstanceState?.getBoolean(KEY_PREFILLED) != true) prefill(existing)
        }
        restoreForm(savedInstanceState)
        // After a rotation the record is not read again, and the lock says which kind of Account
        // this is: only a connected one has an address to lock.
        if (existing != null && savedInstanceState != null && prefilled) {
            supportActionBar?.setTitle(if (urlLocked) R.string.edit_account else R.string.title_set_up_account)
        }
        // Never hide something already filled in: a rotation restores the header rows and the chosen
        // certificate, and folding them away would look like losing them.
        if (advancedOpen || headerRows.childCount > 0 || certificate != null || usernameInput.text.isNotEmpty()) {
            applyAdvanced(true)
        }
    }

    /**
     * Fills the form from the stored record, which reads no Credentials: the address, the username,
     * the certificate source and the Header names, each Header with an empty value that keeps the
     * stored one. Read on the executor, because the record lives in AccountManager.
     */
    private fun prefill(label: String) {
        // Save waits for the record: a save before it lands would write a form that holds none of
        // the record's Headers or certificate, and the store's save is total.
        prefillPending = true
        saveButton.isEnabled = false
        executor.execute {
            val record = try {
                UiDependencies.accountStore(this).list().firstOrNull { it.label == label }
            } catch (e: Exception) {
                null
            }
            main.post {
                if (!isActive()) return@post
                prefillPending = false
                saveButton.isEnabled = true
                if (record == null) return@post
                prefilled = true
                applyRecord(record)
            }
        }
    }

    private fun applyRecord(record: DavAccount) {
        val connected = record.baseUrl.isNotEmpty()
        supportActionBar?.setTitle(if (connected) R.string.edit_account else R.string.title_set_up_account)
        record.username?.let { usernameInput.setText(it) }
        if (connected) {
            // An older build stored the address as typed, password included. It is moved into the
            // fields here rather than shown, and the next Save stores the address without it. When
            // the record has a username of its own, the stored Credentials are the ones in use and
            // the address's copy is dropped.
            val parsed = record.baseUrl.toHttpUrlOrNull()
            val move = parsed?.let { moveUserInfo(it, record.username.orEmpty(), "") }
            if (move != null && move.moved) {
                urlInput.setText(move.url.toString())
                if (record.username.isNullOrEmpty()) {
                    usernameInput.setText(move.username)
                    passwordInput.setText(move.password)
                }
                applyAdvanced(true)
            } else {
                urlInput.setText(record.baseUrl)
            }
            lockUrl()
            if (move != null && move.moved && record.username.isNullOrEmpty()) {
                showUrlInfo(getString(R.string.url_moved_note))
            }
        }
        certificate = record.certificate
        importedInfo = null
        if (record.certificate is ClientCertificateSource.Imported) readImportedInfo()
        refreshCertificateView()
        // A rotation before the record landed restored the rows typed in the meantime, by name
        // only. An empty one under a name the record has is the row the record puts back here, and
        // kept as well it would be a second Header of that name with no value of its own.
        val recordNames = record.headers.mapTo(HashSet()) { it.name }
        for (index in headerRows.childCount - 1 downTo 0) {
            val row = headerRows.getChildAt(index)
            val name = row.findViewById<EditText>(R.id.header_name).text.toString().trim()
            val value = row.findViewById<EditText>(R.id.header_value).text.toString().trim()
            if (value.isEmpty() && name in recordNames) headerRows.removeViewAt(index)
        }
        savedHeaderNames.clear()
        record.headers.forEachIndexed { index, header ->
            savedHeaderNames += header.name
            addHeaderRow(header.name, "", saved = true, storedIndex = index)
        }
        if (record.headers.isNotEmpty() || record.certificate != null || !record.username.isNullOrEmpty()) {
            applyAdvanced(true)
        }
    }

    /**
     * Greys the address out and says why. The box is what greys out: a TextInputLayout left enabled
     * keeps drawing an active outline around a field nobody can type into.
     */
    private fun lockUrl() {
        urlLocked = true
        urlBox.isEnabled = false
        showUrlInfo(getString(R.string.url_locked_note))
    }

    private fun showUrlInfo(text: String?) {
        urlInfo.text = text.orEmpty()
        urlInfo.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    /**
     * Opens or closes the folded sections.
     *
     * One drawable rotated rather than two: an open-state chevron would be a second vector to keep
     * in step with this one.
     */
    private fun applyAdvanced(open: Boolean) {
        advancedOpen = open
        findViewById<View>(R.id.setup_advanced_content).visibility = if (open) View.VISIBLE else View.GONE
        findViewById<ImageView>(R.id.setup_chevron).rotation = if (open) 180f else 0f
    }

    /**
     * Survives a rotation or a theme change, which recreate this activity and would otherwise take
     * the header rows and the chosen certificate with them.
     *
     * Header *values*, the password and a picked file's passphrase are deliberately absent: the
     * instance state is not where secrets belong, and the fields that hold them switch the
     * platform's own view-state saving off for the same reason. After a rotation they are retyped,
     * and the row names are still there to retype into — the certificate *source* is kept,
     * because losing it would make the next save delete an identity that is still working. A
     * picked file waiting to import is dropped, and the source it would have replaced is the one
     * kept, which is why [holdForImport] leaves the source alone.
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_URL, urlInput.text.toString())
        outState.putString(KEY_LABEL, labelInput.text.toString())
        outState.putString(KEY_USERNAME, usernameInput.text.toString())
        outState.putString(
            KEY_CERT_SOURCE,
            when (certificate) {
                is ClientCertificateSource.KeyChainAlias -> CERT_KEYCHAIN
                ClientCertificateSource.Imported -> CERT_IMPORTED
                null -> null
            },
        )
        outState.putString(KEY_CERT_ALIAS, (certificate as? ClientCertificateSource.KeyChainAlias)?.alias)
        outState.putBoolean(KEY_STORED, stored)
        outState.putBoolean(KEY_URL_LOCKED, urlLocked)
        outState.putBoolean(KEY_PASSWORD_CLEARED, passwordCleared)
        outState.putBoolean(KEY_ADVANCED_OPEN, advancedOpen)
        outState.putString(KEY_URL_INFO, urlInfo.text?.toString()?.takeIf { urlInfo.visibility == View.VISIBLE })
        outState.putString(KEY_SUMMARY, probeSummary.text?.toString()?.takeIf { probeCard.visibility == View.VISIBLE })
        outState.putBoolean(KEY_SAVED_VISIBLE, probeSaved.visibility == View.VISIBLE)
        outState.putString(KEY_DETAILS, detailsText)
        outState.putBoolean(KEY_DETAILS_VISIBLE, probeDetails.visibility == View.VISIBLE)
        outState.putString(KEY_MOVED_TO, movedTo)
        outState.putStringArrayList(KEY_SAVED_HEADERS, ArrayList(savedHeaderNames))
        outState.putBoolean(KEY_PREFILLED, prefilled)
        val names = ArrayList<String>(headerRows.childCount)
        // Each row's position in the stored record, -1 for none: two rows that share a name are
        // told apart by it. See [HeaderRowInput.storedIndex].
        val storedIndices = IntArray(headerRows.childCount)
        for (index in 0 until headerRows.childCount) {
            val row = headerRows.getChildAt(index)
            names += row.findViewById<EditText>(R.id.header_name).text.toString()
            storedIndices[index] = row.tag as? Int ?: -1
        }
        outState.putStringArrayList(KEY_HEADER_NAMES, names)
        outState.putIntArray(KEY_HEADER_STORED_INDICES, storedIndices)
    }

    private fun restoreForm(state: Bundle?) {
        if (state == null) return
        advancedOpen = state.getBoolean(KEY_ADVANCED_OPEN)
        urlInput.setText(state.getString(KEY_URL))
        labelInput.setText(state.getString(KEY_LABEL))
        usernameInput.setText(state.getString(KEY_USERNAME))
        derivedLabel = null
        when (state.getString(KEY_CERT_SOURCE)) {
            CERT_KEYCHAIN -> state.getString(KEY_CERT_ALIAS)?.let {
                certificate = ClientCertificateSource.KeyChainAlias(it)
            }

            CERT_IMPORTED -> {
                certificate = ClientCertificateSource.Imported
                // What the archive says is read back from the archive: it is not carried here.
                readImportedInfo()
            }
        }
        refreshCertificateView()
        state.getStringArrayList(KEY_SAVED_HEADERS)?.let {
            savedHeaderNames.clear()
            savedHeaderNames += it
        }
        prefilled = state.getBoolean(KEY_PREFILLED)
        val storedIndices = state.getIntArray(KEY_HEADER_STORED_INDICES)
        state.getStringArrayList(KEY_HEADER_NAMES)?.forEachIndexed { index, name ->
            val storedIndex = storedIndices?.getOrNull(index)?.takeIf { it >= 0 }
            addHeaderRow(name, "", saved = name in savedHeaderNames, storedIndex = storedIndex)
        }
        passwordCleared = state.getBoolean(KEY_PASSWORD_CLEARED)
        if (state.getBoolean(KEY_STORED)) {
            stored = true
            // The box is what greys out: a TextInputLayout left enabled keeps drawing an active
            // outline around a field nobody can type into. Disabling it reaches the field inside.
            findViewById<TextInputLayout>(R.id.label_input_box).isEnabled = false
            updateLabelNote()
        }
        if (state.getBoolean(KEY_URL_LOCKED)) {
            urlLocked = true
            urlBox.isEnabled = false
        }
        showUrlInfo(state.getString(KEY_URL_INFO))
        detailsText = state.getString(KEY_DETAILS).orEmpty()
        probeDetails.text = detailsText
        state.getString(KEY_SUMMARY)?.let {
            probeCard.visibility = View.VISIBLE
            probeSummary.text = it
        }
        probeSaved.visibility = if (state.getBoolean(KEY_SAVED_VISIBLE)) View.VISIBLE else View.GONE
        if (state.getBoolean(KEY_DETAILS_VISIBLE)) {
            probeDetails.visibility = View.VISIBLE
            probeToggle.setText(R.string.details_hide)
        }
        movedTo = state.getString(KEY_MOVED_TO)
        useAddressButton.visibility = if (movedTo == null) View.GONE else View.VISIBLE
    }

    override fun onDestroy() {
        // The user's passphrase and the archive it opened are dropped with the screen: used, not kept.
        discardPendingImport()
        executor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ certificate

    /** The KeyChain's answer is the alias; the key itself never enters this process. */
    private fun chooseCertificate() {
        val host = normalizeBaseUrl(urlInput.text.toString())?.host
        val current = (certificate as? ClientCertificateSource.KeyChainAlias)?.alias
        KeyChain.choosePrivateKeyAlias(this, this, null, null, host, -1, current)
    }

    /**
     * The KeyChain calls back on a thread of its own, and everything this touches is the screen's:
     * the held archive, the certificate source and the views that describe them.
     */
    override fun alias(alias: String?) {
        runOnUiThread {
            if (!isActive()) return@runOnUiThread
            // A null alias means the chooser was dismissed, which is not a request to forget the alias.
            if (alias == null) return@runOnUiThread
            // One identity, not two: choosing an alias abandons a picked file.
            discardPendingImport()
            certificate = ClientCertificateSource.KeyChainAlias(alias)
            importedInfo = null
            refreshCertificateView()
        }
    }

    /**
     * Opens the system picker for anything at all.
     *
     * `.p12` has no MIME type a picker can be trusted with — it arrives as `application/x-pkcs12`,
     * as `application/octet-stream`, or as nothing at all — so the filter is left off and the
     * file's own first byte decides whether it is an archive. That verdict is then about the file:
     * a passphrase prompt for something that was never a PKCS#12 file blames the wrong thing.
     */
    private fun importCertificate() {
        openDocument.launch(arrayOf("*/*"))
    }

    private fun readArchive(uri: Uri) {
        executor.execute {
            val archive = try {
                contentResolver.openInputStream(uri)?.use { readBounded(it) }
                    ?: throw IllegalStateException("the picked file could not be opened")
            } catch (e: FileTooLargeException) {
                // A file this large is not a certificate, and saying so is more use than "unreadable".
                val message = getString(R.string.certificate_too_large, e.maxMegabytes)
                main.post { if (isActive()) showCertificateFailure(message) }
                return@execute
            } catch (e: Exception) {
                main.post { if (isActive()) showCertificateFailure(getString(R.string.certificate_unreadable_plain)) }
                return@execute
            }
            main.post {
                if (isActive()) askCertificatePassphrase(archive, retry = false) { holdForImport(archive, it) }
            }
        }
    }

    /**
     * The passphrase that opens the picked file, asked for once and used once: it is never stored,
     * and the archive is re-wrapped under a random passphrase this app generates. A passphrase
     * chosen for a file is one the user has almost certainly used somewhere else.
     */
    private fun askCertificatePassphrase(archive: ByteArray, retry: Boolean, onPassphrase: (CharArray) -> Unit) {
        val view = layoutInflater.inflate(R.layout.dialog_passphrase, null)
        view.findViewById<TextView>(R.id.passphrase_note).setText(R.string.certificate_passphrase_note)
        val input = view.findViewById<EditText>(R.id.passphrase_input)
        // The label belongs to the field's box now, not the EditText: a hint set on the inner view
        // is what a TextInputLayout ignores.
        view.findViewById<TextInputLayout>(R.id.passphrase_input_box)
            .hint = getString(R.string.certificate_passphrase)
        // One field: an import opens an existing file, so there is nothing to confirm against. The
        // box goes, not just the field, or an empty outlined row is left behind.
        view.findViewById<View>(R.id.passphrase_repeat_box).visibility = View.GONE
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (retry) R.string.certificate_wrong_passphrase_title else R.string.import_certificate)
            .setView(view)
            .setPositiveButton(R.string.import_start, null)
            // Cancel changes nothing: an archive held from an earlier attempt stays held, and the
            // section keeps describing it until the user replaces or clears the certificate.
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val passphrase = input.text.toString()
            if (passphrase.isEmpty()) {
                input.fieldError(getString(R.string.passphrase_required))
                return@setOnClickListener
            }
            dialog.dismiss()
            onPassphrase(passphrase.toCharArray())
        }
    }

    /**
     * Keeps a picked archive until the Account exists to hold it.
     *
     * The re-wrapped archive goes into the Account's own userdata through the CredentialStore, and
     * an Account this screen has not saved yet has no userdata to write to — so the import runs on
     * save, and a form the user abandons imports nothing. The passphrase travels with it in memory
     * only, and is dropped by [onDestroy] if the form is given up.
     *
     * A retype arrives here with the archive that is already held, so the handover must not zero it:
     * only a superseded archive — a different file — is wiped.
     */
    private fun holdForImport(archive: ByteArray, passphrase: CharArray) {
        pendingImport?.let { held ->
            if (held.archive !== archive) held.archive.fill(0)
            held.passphrase.fill('\u0000')
        }
        pendingImport = PendingImport(archive, passphrase)
        // The two sources are alternatives, and a picked file replaces the current source only
        // once it has imported (see [installCertificate]). Until then [certificate] keeps naming
        // the source in force. Nulling it here would put "no certificate" into the instance state,
        // and a rotation, which drops the file, would make the next Save delete a working identity.
        // The section already describes the waiting file, because [refreshCertificateView] puts it
        // first, and [importedInfo] still describes the source in force for when the file goes.
        refreshCertificateView()
    }

    /**
     * Forgets whichever source is selected. What the Account actually holds follows on save: a
     * record that names no certificate is what makes an imported archive unreachable, and the
     * archive is deleted there — see [installCertificate].
     */
    private fun clearCertificate() {
        discardPendingImport()
        certificate = null
        importedInfo = null
        refreshCertificateView()
    }

    /** Reads back what an Account's imported identity says about itself; none of it is a secret. */
    private fun readImportedInfo() {
        val label = labelInput.text.toString().trim()
        if (label.isEmpty()) return
        executor.execute {
            val info = try {
                UiDependencies.clientCertificateStore(this).info(Account(label, ACCOUNT_TYPE))
            } catch (e: Exception) {
                // An archive that cannot be read by its own app is reported, not crashed on, and the
                // user is told to import the file again.
                null
            }
            main.post {
                if (!isActive()) return@post
                importedInfo = info
                refreshCertificateView()
            }
        }
    }

    /**
     * One place that decides what the certificate section says, so that no path — picking, clearing,
     * a failed import, a restored screen — can leave it describing a certificate that is not there.
     */
    private fun refreshCertificateView() {
        val pending = pendingImport
        val source = certificate
        val info = importedInfo
        when {
            pending != null -> {
                showCertificateStatus(getString(R.string.certificate_import_pending))
                showCertificateDetails(null, warn = false)
            }

            source is ClientCertificateSource.KeyChainAlias -> {
                showCertificateStatus(getString(R.string.certificate_keychain, source.alias))
                showCertificateDetails(null, warn = false)
            }

            source is ClientCertificateSource.Imported -> {
                // An expired certificate is imported and flagged, never refused: whether it is
                // still accepted is the server's answer, and this screen cannot give it.
                showCertificateStatus(
                    getString(
                        if (info == null) R.string.certificate_imported_missing else R.string.certificate_imported,
                    ),
                )
                showCertificateDetails(info?.let { certificateDetails(this, it) }, warn = info?.expired == true)
            }

            else -> {
                showCertificateStatus(getString(R.string.no_certificate))
                showCertificateDetails(null, warn = false)
            }
        }
    }

    private fun showCertificateStatus(text: String, failed: Boolean = false) {
        certStatusView.text = text
        certStatusView.setTextColor(if (failed) warningColor() else certStatusColor)
    }

    private fun showCertificateDetails(text: String?, warn: Boolean) {
        certDetailsView.visibility = if (text == null) View.GONE else View.VISIBLE
        certDetailsView.text = text.orEmpty()
        certDetailsView.setTextColor(if (warn) warningColor() else certDetailsColor)
    }

    /**
     * The four import outcomes, each named for what to do next. Collapsing them into "the import
     * failed" would throw away the distinction the parse exists to make: a wrong passphrase is
     * retyped, a file that is not an archive is replaced, and a file with no key is neither.
     *
     * Whatever the outcome, the screen ends up holding the identity the Account holds — [prior] when
     * nothing was imported. A screen that forgot an identity it still had would delete it on the
     * next save, which is the one way a mistyped passphrase could cost a working certificate.
     * [priorInfo] is what an imported [prior] says about itself, read on the executor, so the section
     * describes it rather than calling it missing.
     */
    private fun reportImport(
        result: CertificateImportResult?,
        prior: ClientCertificateSource?,
        priorInfo: ClientCertificateInfo?,
    ) {
        certificate = if (result is CertificateImportResult.Success) {
            ClientCertificateSource.Imported
        } else {
            prior
        }
        importedInfo = if (result is CertificateImportResult.Success) result.info else priorInfo
        // Only a wrong passphrase leaves the file worth keeping: every other outcome either used it
        // or proved it is not one this app can use, so the held archive goes with it.
        // The passphrase is dropped either way: the import used a copy of it, and a retype brings a
        // new one.
        if (result !is CertificateImportResult.WrongPassphrase) {
            discardPendingImport()
        } else {
            pendingImport?.passphrase?.fill('\u0000')
        }
        when (result) {
            // Nothing was imported and the reason has already been reported where it happened.
            null -> refreshCertificateView()
            is CertificateImportResult.Success -> refreshCertificateView()
            CertificateImportResult.NotAPkcs12 ->
                showCertificateFailure(getString(R.string.certificate_not_pkcs12))

            CertificateImportResult.NoPrivateKey ->
                showCertificateFailure(getString(R.string.certificate_no_private_key))

            CertificateImportResult.WrongPassphrase -> {
                showCertificateFailure(getString(R.string.certificate_wrong_passphrase))
                offerRetype()
            }
        }
    }

    /**
     * A wrong passphrase is the one outcome the user can fix on the spot, so the retyped passphrase
     * goes straight back through the one import path there is: the Account exists by the time an
     * import can fail, and the check that follows reports what the server makes of the identity.
     */
    private fun offerRetype() {
        val archive = pendingImport?.archive ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.certificate_wrong_passphrase_title)
            .setMessage(R.string.certificate_wrong_passphrase_message)
            .setPositiveButton(R.string.certificate_retype) { _, _ ->
                askCertificatePassphrase(archive, retry = true) { passphrase ->
                    holdForImport(archive, passphrase)
                    save()
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                // Dropping the file is the honest answer to "no": nothing is left waiting to import.
                discardPendingImport()
                refreshCertificateView()
            }
            .show()
    }

    private fun showCertificateFailure(message: String) {
        reportedProblem = true
        showCertificateStatus(message, failed = true)
        showCertificateDetails(null, warn = false)
    }

    /**
     * Drops a held archive and the passphrase that opened it: both a file the user gave up on and
     * the passphrase typed for it are of no further use here.
     */
    private fun discardPendingImport() {
        pendingImport?.let {
            it.passphrase.fill('\u0000')
            it.archive.fill(0)
        }
        pendingImport = null
    }

    /** Material's error colour: nothing in this section is verified here, so warning is all it has. */
    private fun warningColor(): Int =
        MaterialColors.getColor(certStatusView, com.google.android.material.R.attr.colorError)

    // ------------------------------------------------------------ password

    /**
     * The one explicit way to remove a stored password. Clearing the field is not enough, because an
     * empty field means "keep what is stored".
     */
    private fun clearPassword() {
        passwordInput.setText("")
        passwordCleared = true
        Toast.makeText(this, R.string.password_will_be_removed, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------ headers

    /**
     * Adds one Header row. A [saved] row is one whose name already has a value stored: its field
     * stays empty, because a value is never shown again, and says so under it.
     */
    private fun addHeaderRow(name: String, value: String, saved: Boolean = false, storedIndex: Int? = null): EditText {
        val row = LayoutInflater.from(this).inflate(R.layout.row_header, headerRows, false)
        // Where the stored record keeps this row's value: see [HeaderRowInput.storedIndex].
        row.tag = storedIndex
        row.findViewById<EditText>(R.id.header_name).setText(name)
        val valueView = row.findViewById<EditText>(R.id.header_value)
        valueView.setText(value)
        valueView.doAfterTextChanged { valueView.fieldError(null) }
        if (saved) {
            row.findViewById<TextInputLayout>(R.id.header_value_box).helperText =
                getString(R.string.header_value_saved_hint)
        }
        row.findViewById<View>(R.id.header_remove).setOnClickListener { headerRows.removeView(row) }
        headerRows.addView(row)
        return valueView
    }

    /**
     * Seeds the two header names an identity-aware proxy expects, with empty values to paste into.
     *
     * The shortcut exists because a misspelled name and a rejected token are indistinguishable from
     * outside — both come back as the same redirect — so the one thing worth removing is the
     * spelling.
     */
    private fun seedProxyHeaders() {
        val present = HashSet<String>()
        for (index in 0 until headerRows.childCount) {
            present += headerRows.getChildAt(index)
                .findViewById<EditText>(R.id.header_name).text.toString().trim()
        }
        var focus: EditText? = null
        for (name in PROXY_HEADER_NAMES) {
            if (name in present) continue
            focus = addHeaderRow(name, "")
        }
        focus?.requestFocus()
    }

    /**
     * Refuses a Header that cannot be saved as it is, on the field that holds it, and opens the
     * section so the field can be seen.
     *
     * A named Header with no value is refused unless the row keeps a stored value, its own or one of
     * its name that no other row keeps (see [storedPositions]), because a Header sent with nothing
     * in it is never what was meant. A value with a character
     * HTTP cannot carry — a pasted line break, a typographic quote — is refused with the Header's
     * name and the position, never the value: the value is a live credential, and the message can
     * be read over a shoulder.
     *
     * @return whether every row can be saved.
     */
    private fun validateHeaders(): Boolean {
        val inputs = (0 until headerRows.childCount).map { index ->
            val row = headerRows.getChildAt(index)
            HeaderRowInput(
                row.findViewById<EditText>(R.id.header_name).text.toString(),
                row.findViewById<EditText>(R.id.header_value).text.toString(),
                row.tag as? Int,
            )
        }
        val positions = storedPositions(inputs, savedHeaderNames)
        for (index in 0 until headerRows.childCount) {
            val row = headerRows.getChildAt(index)
            val nameView = row.findViewById<EditText>(R.id.header_name)
            val name = nameView.text.toString().trim()
            if (name.isEmpty()) continue
            // Before the value: OkHttp throws on such a name, and the message names the position
            // only, because a field that fails here may hold a pasted "Name: value" line.
            val badName = firstIllegalHeaderNameChar(name)
            if (badName != null) {
                applyAdvanced(true)
                nameView.fieldError(getString(R.string.header_name_illegal, badName + 1))
                nameView.requestFocus()
                return false
            }
            val valueView = row.findViewById<EditText>(R.id.header_value)
            val value = valueView.text.toString().trim()
            if (value.isEmpty()) {
                if (positions[index] != null) continue
                applyAdvanced(true)
                valueView.fieldError(getString(R.string.header_value_required, name))
                valueView.requestFocus()
                return false
            }
            val illegal = firstIllegalHeaderChar(value)
            if (illegal != null) {
                applyAdvanced(true)
                valueView.fieldError(getString(R.string.header_value_illegal, name, illegal + 1))
                valueView.requestFocus()
                return false
            }
        }
        return true
    }

    /**
     * The Header rows as they are now, with the view each came from. Read on the main thread when
     * Save is tapped: the rows stay editable while the save runs, and the executor must never walk
     * a view hierarchy the user is changing. Rows with a blank name are left out, so the list lines
     * up one to one with the Headers [headersToSave] writes.
     */
    private fun snapshotHeaderRows(): List<Pair<View, HeaderRowInput>> {
        val rows = ArrayList<Pair<View, HeaderRowInput>>(headerRows.childCount)
        for (index in 0 until headerRows.childCount) {
            val row = headerRows.getChildAt(index)
            val name = row.findViewById<EditText>(R.id.header_name).text.toString().trim()
            if (name.isEmpty()) continue
            val value = row.findViewById<EditText>(R.id.header_value).text.toString().trim()
            rows += row to HeaderRowInput(name, value, row.tag as? Int)
        }
        return rows
    }

    // ------------------------------------------------------------ address and label

    /**
     * The note under the URL, which says the one thing about a scheme the field cannot: `http://`
     * sends everything this account carries in the clear.
     *
     * A warning and not a refusal. A server on a network the user trusts is a documented use, and
     * the field already accepts both schemes; what was missing was saying which one this is.
     */
    private fun updateUrlNote() {
        val cleartext = normalizeBaseUrl(urlInput.text.toString())?.scheme == "http"
        urlNote.visibility = if (cleartext) View.VISIBLE else View.GONE
    }

    /**
     * Takes a username and password out of the typed address and puts them in their own fields, and
     * answers with the address as it will be stored. Null when the text is not an address.
     */
    private fun takeUserInfo(): HttpUrl? {
        val parsed = normalizeBaseUrl(urlInput.text.toString()) ?: return null
        val move = moveUserInfo(parsed, usernameInput.text.toString(), passwordInput.text.toString())
        if (!move.moved) return parsed
        urlInput.setText(move.url.toString())
        usernameInput.setText(move.username)
        passwordInput.setText(move.password)
        applyAdvanced(true)
        showUrlInfo(getString(R.string.url_moved_note))
        return move.url
    }

    /**
     * The note under the label. Before Save it is the only place a collision can be seen, and the
     * label is derived from the host, so a server that is already configured gets here without
     * anyone typing its name.
     *
     * A warning, not the guard: [AccountStore.create] is what refuses, and it refuses whether or
     * not this has been read.
     */
    private fun updateLabelNote() {
        if (stored) {
            labelNote.setText(R.string.label_locked)
            labelNote.setTextColor(labelNoteColor)
            return
        }
        if (labelInput.text.toString().trim() in knownLabels) {
            labelNote.setText(R.string.label_taken)
            labelNote.setTextColor(
                MaterialColors.getColor(labelNote, com.google.android.material.R.attr.colorError),
            )
        } else {
            labelNote.setText(R.string.label_note)
            labelNote.setTextColor(labelNoteColor)
        }
    }

    private fun defaultLabelFromUrl() {
        if (urlLocked) return
        val host = takeUserInfo()?.host ?: return
        val current = labelInput.text.toString().trim()
        if (current.isEmpty() || current == derivedLabel) {
            labelInput.setText(host)
            derivedLabel = host
        }
    }

    // ------------------------------------------------------------ save

    /**
     * The store's save is total — an object that omits a header value or a password removes the
     * stored secret — and ADR-0001 means this screen can offer replace but never reveal. So once the
     * account exists, an empty field means "keep what is stored", deleting a row removes its header,
     * and "Clear password" is the one explicit way to remove a password. The first save takes
     * everything verbatim, because there is nothing yet to keep.
     *
     * The Collections are never on this screen, so every save carries the stored ones over: a save
     * that built the record from the form alone would clear the selection.
     */
    private fun save() {
        // The record of an Account being edited is not in the form yet. Saving now would write the
        // form without its Headers or certificate. See [prefill].
        if (prefillPending) return
        if (urlInput.text.toString().isBlank()) {
            urlInput.fieldError(getString(R.string.error_url_required))
            return
        }
        val parsed = takeUserInfo()
        if (parsed == null) {
            urlInput.fieldError(getString(R.string.error_url_scheme))
            return
        }
        if (!validateHeaders()) return
        urlInput.setText(parsed.toString())
        val label = labelInput.text.toString().trim().ifEmpty { parsed.host }
        labelInput.setText(label)
        val typedPassword = passwordInput.text.toString()
        val typedUsername = usernameInput.text.toString().trim().ifEmpty { null }
        // The stored secrets are needed only to fill what the screen cannot show.
        val keepStoredPassword = !passwordCleared && typedPassword.isEmpty()
        // Everything the executor needs from the screen is read here, on the main thread: the rows
        // and the certificate stay live while the save runs.
        val headerSnapshot = snapshotHeaderRows()
        val headerInputs = headerSnapshot.map { it.second }
        val formCertificate = certificate
        // The executor imports from its own copy, which it wipes. The screen's copy stays the
        // screen's: onDestroy can wipe it while the import is still reading, and a wrong passphrase
        // is retyped against the archive the screen still holds.
        val importCopy = pendingImport?.let { PendingImport(it.archive.copyOf(), it.passphrase.copyOf()) }
        val needsStoredSecrets = stored && (keepStoredPassword || headerInputs.any { it.value.isEmpty() })
        // Only a new Account is offered a moved address: an existing one's address is locked, or
        // was registered by this session and is the one the user typed.
        val newAccount = !stored
        // The flag gates whether *this* save closes the screen, so it starts clean. Carried over, a
        // failure the user has since fixed would keep the screen open after a save that reported
        // nothing — the opposite of what the flag is for.
        reportedProblem = false
        movedTo = null
        useAddressButton.visibility = View.GONE
        setBusy(true)
        executor.execute {
            val store = UiDependencies.accountStore(this)
            val certificates = UiDependencies.clientCertificateStore(this)
            val account = Account(label, ACCOUNT_TYPE)
            val storedSecrets = if (needsStoredSecrets) {
                try {
                    store.load(account)
                } catch (e: CredentialsUnreadableException) {
                    // Writing blanks is worse than refusing: this is exactly §5 class 5.
                    val error = credentialsUnreadable(e)
                    importCopy?.wipe()
                    main.post { if (isActive()) reportFailure(error.summary, errorDetails(this, error), saved = false) }
                    return@execute
                }
            } else {
                null
            }
            // The record as it stands: its certificate, for the one decision that has to compare
            // against it, and its Collections, which this screen never shows and must not clear.
            val record = try {
                store.list().firstOrNull { it.label == label }
            } catch (e: Exception) {
                // Saving without the stored Collections would clear the selection, so nothing is.
                importCopy?.wipe()
                val message = getString(R.string.save_failed_plain)
                main.post { if (isActive()) reportFailure(message, message, saved = false) }
                return@execute
            }
            val prior = record?.certificate
            var davAccount = DavAccount(
                label = label,
                baseUrl = parsed.toString(),
                headers = headersToSave(headerInputs, storedSecrets?.headers.orEmpty()),
                certificate = formCertificate,
                username = typedUsername,
                password = when {
                    typedPassword.isNotEmpty() -> typedPassword
                    passwordCleared -> null
                    else -> storedSecrets?.password
                },
                collections = record?.collections.orEmpty(),
            )
            try {
                // The first save is the one that can collide: a label already on the device belongs
                // to an account this form has never seen, and writing over it would take away an
                // address, a password and a Collection selection that are nowhere on this screen.
                // Later saves are of an account this session registered, and update it.
                if (stored) store.save(davAccount) else store.create(davAccount)
            } catch (e: AccountExistsException) {
                importCopy?.wipe()
                main.post { if (isActive()) showAccountExists(e.label) }
                return@execute
            } catch (e: Exception) {
                importCopy?.wipe()
                val message = getString(R.string.save_failed_plain)
                main.post { if (isActive()) reportFailure(message, message, saved = false) }
                return@execute
            }
            davAccount = installCertificate(store, certificates, account, davAccount, prior, importCopy)
            // §8: a new Account is scheduled from here, and a new Account that arrives with nothing
            // selected is left unscheduled — a periodic job with nothing to sync is a wakeup for a
            // question nobody asked, and selecting a Collection is what enables the schedule.
            SyncScheduler.applySelection(this, account, davAccount.collections)
            val savedNames = davAccount.headers.map { it.name }
            val savedRows = headerSnapshot.map { it.first }
            main.post { if (isActive()) onStored(davAccount, savedNames, savedRows) }
            // The check is a report, not a condition: the account is already saved either way. It
            // follows redirects that stay on the Account's own origin, so a server that moved its
            // DAV root can be told apart from one that turned the request away.
            val attempt = DavProbe.propfindFollowingRedirects(
                factory = UiDependencies.httpClientFactory(this),
                classifier = UiDependencies.errorClassifier(),
                davAccount = davAccount,
                url = davAccount.baseUrl,
                depth = 0,
                body = CHECK_BODY,
                variant = getString(R.string.diagnose_variant_with_credentials),
            )
            val clean = attempt.outcome.error.summary == ErrorSummary.NO_ERROR
            if (clean && attempt.hops.isNotEmpty() && attempt.url != davAccount.baseUrl && newAccount) {
                main.post { if (isActive()) offerMovedAddress(attempt) }
                return@execute
            }
            if (!clean) {
                main.post { if (isActive()) showOutcome(attempt) }
                return@execute
            }
            discoverAfterSave(store, account, davAccount)
        }
    }

    /**
     * §8's walk, run once the server has answered, so the screen can close with what the Account now
     * has rather than with an Account that shows no Collections until someone taps Check
     * collections. New Collections arrive unselected; choosing them is the user's.
     *
     * Runs on the executor, after the check.
     */
    private fun discoverAfterSave(store: AccountStore, account: Account, davAccount: DavAccount) {
        val outcome = CollectionDiscovery.discover(
            factory = UiDependencies.httpClientFactory(this),
            classifier = UiDependencies.errorClassifier(),
            davAccount = davAccount,
        )
        SyncLog(this).appendDiscovery(
            davAccount.label,
            outcome.logLevel,
            outcome.summary,
            outcome.notes,
        )
        var update: CollectionUpdate? = null
        if (outcome.completed) {
            update = try {
                store.updateCollections(account) { current ->
                    CollectionDiscovery.merge(current, outcome.collections, outcome.retiresMissing)
                }
            } catch (e: Exception) {
                null
            }
            if (update != null) {
                SyncScheduler.applySelection(this, account, update.after)
                // A walk that ran to the end, as the daily one would have: the next sync need not
                // spend another one today.
                SyncPreferences(this).setLastEnumeratedAt(account, System.currentTimeMillis())
            }
        }
        val found = if (update != null) outcome.collections.size else 0
        val details = (listOf(outcome.summary) + outcome.notes).joinToString("\n")
        // A walk that did not finish learned nothing about how many Collections there are, so it
        // must not be told apart from one that finished and found none only in the details.
        val listed = outcome.completed && update != null
        main.post { if (isActive()) finishWithDiscovery(found, details, listed) }
    }

    /**
     * Applies the certificate this form holds to the Account that now exists to hold it, and answers
     * with the Account to carry on with.
     *
     * The order is the point: a re-wrapped archive is written into the Account's own userdata, which
     * an Account that has not been registered does not have. A failed import leaves the Account as
     * it was — a mistyped passphrase must not cost an identity that was already working — and
     * dropping an imported identity deletes its archive, which nothing else can reach.
     *
     * [pending] is the executor's own copy of the picked file and its passphrase, taken on the main
     * thread when Save was tapped. Both are wiped here, whatever the outcome.
     *
     * @return [saved], or a copy naming the certificate that is now in force.
     */
    private fun installCertificate(
        store: AccountStore,
        certificates: ClientCertificateStore,
        account: Account,
        saved: DavAccount,
        prior: ClientCertificateSource?,
        pending: PendingImport?,
    ): DavAccount {
        if (pending == null) {
            if (prior is ClientCertificateSource.Imported &&
                saved.certificate !is ClientCertificateSource.Imported
            ) {
                // A credential can be replaced, never revealed — including by leaving it behind.
                certificates.remove(account)
            }
            return saved
        }
        var importFailed = false
        val result = try {
            certificates.import(account, pending.archive, pending.passphrase)
        } catch (e: Exception) {
            importFailed = true
            null
        } finally {
            // The user's passphrase is used once and dropped: the archive is re-wrapped, and this
            // is the one secret on the screen most likely to be reused elsewhere. This is a copy:
            // the screen keeps its own archive for a retype, and drops its passphrase in reportImport.
            pending.wipe()
        }
        val applied = if (result is CertificateImportResult.Success) {
            saved.copy(certificate = ClientCertificateSource.Imported)
        } else {
            // Whatever the Account had before this save, it still has: it is not the import's loss.
            saved.copy(certificate = prior)
        }
        var saveFailed = false
        try {
            store.save(applied)
        } catch (e: Exception) {
            saveFailed = true
        }
        // What the identity the Account keeps says about itself, so the section can describe it.
        val priorInfo = if (result !is CertificateImportResult.Success && prior is ClientCertificateSource.Imported) {
            try {
                certificates.info(account)
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }
        main.post {
            if (!isActive()) return@post
            reportImport(result, prior, priorInfo)
            if (importFailed) showCertificateFailure(getString(R.string.certificate_import_failed_plain))
            if (saveFailed) {
                // The Account itself was saved before this; only the certificate step was not. It
                // is said in the certificate section, which nothing after this rewrites: the card's
                // summary belongs to the check that is still running, and so does the busy state.
                applyAdvanced(true)
                showCertificateFailure(getString(R.string.certificate_save_failed))
            }
        }
        return if (saveFailed) saved else applied
    }

    /**
     * [writtenRows] are the row views this save read, in the order their Headers were written, so
     * each now names its position in the stored record. A row added while the save ran has none.
     */
    private fun onStored(davAccount: DavAccount, headerNames: List<String>, writtenRows: List<View>) {
        savedHeaderNames.clear()
        savedHeaderNames += headerNames
        writtenRows.forEachIndexed { index, row -> row.tag = index }
        if (!stored) {
            stored = true
            // The label is the account identity; renaming would create a second account and a
            // second copy of the same data.
            // The box is what greys out: a TextInputLayout left enabled keeps drawing an active
            // outline around a field nobody can type into. Disabling it reaches the field inside.
            findViewById<TextInputLayout>(R.id.label_input_box).isEnabled = false
            updateLabelNote()
            setResult(Activity.RESULT_OK)
            authenticatorResponse?.onResult(
                Bundle().apply {
                    putString(AccountManager.KEY_ACCOUNT_NAME, davAccount.label)
                    putString(AccountManager.KEY_ACCOUNT_TYPE, ACCOUNT_TYPE)
                },
            )
        }
        // Save stays disabled until the check has an answer: a second tap would save again over a
        // check still out on the network, and its answer would land on the wrong attempt.
        probeCard.visibility = View.VISIBLE
        probeSaved.visibility = View.VISIBLE
        probeSummary.setText(R.string.validation_progress)
        detailsText = ""
        probeDetails.text = ""
        probeDetails.visibility = View.GONE
        probeToggle.setText(R.string.details)
    }

    /**
     * A failure the screen stays open for. [saved] says whether the Account was saved before it, so
     * the line that says it is saved appears only when that is true.
     */
    private fun reportFailure(summary: String, details: String, saved: Boolean) {
        setBusy(false)
        reportedProblem = true
        probeCard.visibility = View.VISIBLE
        probeSaved.visibility = if (saved) View.VISIBLE else View.GONE
        probeSummary.text = summary
        detailsText = details
        probeDetails.text = details
        probeDetails.visibility = View.VISIBLE
        probeToggle.setText(R.string.details_hide)
    }

    /**
     * A refusal, not a question. Nothing this screen can show would tell the user what saving over
     * the account takes away — the password is never displayed and the Collections are on another
     * screen — so the account is named, and what to do about it is said plainly. Nothing is
     * deleted from here: removing an account is a decision about its data, and that lives where the
     * data is.
     */
    private fun showAccountExists(label: String) {
        setBusy(false)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.account_exists_title)
            .setMessage(getString(R.string.account_exists_message, label))
            .setPositiveButton(R.string.account_exists_change_label) { _, _ ->
                labelInput.requestFocus()
            }
            .show()
    }

    /**
     * The server answered at another address on the same host. The Account is saved as typed, and
     * the screen offers the address the server named: a DAV root that moved is something the user
     * can confirm, not something to switch to unasked.
     */
    private fun offerMovedAddress(attempt: DavAttempt) {
        setBusy(false)
        movedTo = attempt.url
        probeCard.visibility = View.VISIBLE
        probeSummary.text = getString(R.string.url_moved, loggableUrl(attempt.url))
        detailsText = errorDetails(this, attempt.outcome.error)
        probeDetails.text = detailsText
        useAddressButton.visibility = View.VISIBLE
    }

    private fun useMovedAddress() {
        val target = movedTo ?: return
        movedTo = null
        useAddressButton.visibility = View.GONE
        urlInput.setText(target)
        save()
    }

    /**
     * Shows the check's answer and keeps the screen open: the address or the Credentials are on this
     * screen, and the details expander is the only place the evidence is shown.
     *
     * A redirect to another host is named as one. The Account's Headers would have gone with it, so
     * it was not followed, and "check the address" is the useful reading.
     */
    private fun showOutcome(attempt: DavAttempt) {
        setBusy(false)
        val outcome = attempt.outcome
        val elsewhere = redirectedElsewhere(attempt)
        probeCard.visibility = View.VISIBLE
        probeSummary.text = if (elsewhere != null) {
            getString(R.string.url_redirected_elsewhere, loggableUrl(elsewhere))
        } else {
            outcome.error.summary
        }
        detailsText = errorDetails(this, outcome.error)
        probeDetails.text = detailsText
    }

    /**
     * Where a cross-origin redirect pointed, or null when the answer was not one. A redirect to the
     * proxy's sign-in page is the proxy refusing the Credentials, which the classifier already says,
     * so it is not reported as a wrong address.
     */
    private fun redirectedElsewhere(attempt: DavAttempt): String? {
        val evidence = attempt.outcome.evidence
        (evidence.transportFailure as? CrossOriginRequestRefused)?.let { return it.url.toString() }
        val status = evidence.httpStatus ?: return null
        if (status !in 300..399) return null
        if (attempt.outcome.error.errorClass == ErrorClass.PROXY_REJECTED_CREDENTIALS) return null
        val location = evidence.locationHeader ?: return null
        val target = resolveUrl(attempt.url, location) ?: return null
        return target.takeUnless { isSameOrigin(attempt.url, it) }
    }

    /**
     * A save that worked is over: the form closes and the account list — where the account now is —
     * comes back, with what discovery found.
     *
     * Only a clean run closes. Anything reported along the way — a certificate that would not
     * import — keeps the screen open, which is what [reportedProblem] is for, and so does a walk that
     * found nothing: the address is on this screen, and the walk's steps are in the details.
     */
    private fun finishWithDiscovery(found: Int, details: String, listed: Boolean) {
        setBusy(false)
        if (!reportedProblem && found > 0) {
            Toast.makeText(
                this,
                resources.getQuantityString(R.plurals.setup_found_n, found, found),
                Toast.LENGTH_LONG,
            ).show()
            finish()
            return
        }
        probeCard.visibility = View.VISIBLE
        if (found == 0) {
            probeSummary.setText(if (listed) R.string.setup_found_none else R.string.setup_not_listed)
            detailsText = details
            probeDetails.text = details
            probeDetails.visibility = View.VISIBLE
            probeToggle.setText(R.string.details_hide)
        } else {
            probeSummary.text = resources.getQuantityString(R.plurals.setup_found_n, found, found)
        }
    }

    private fun toggleDetails() {
        val show = probeDetails.visibility != View.VISIBLE
        probeDetails.visibility = if (show) View.VISIBLE else View.GONE
        probeToggle.setText(if (show) R.string.details_hide else R.string.details)
    }

    private fun setBusy(busy: Boolean) {
        saveButton.isEnabled = !busy
        saveProgress.visibility = if (busy) View.VISIBLE else View.GONE
        saveProgress.setText(R.string.saving)
    }

    private fun isActive(): Boolean = !isFinishing && !isDestroyed

    /**
     * A picked `.p12` and the passphrase that opened it, held from the moment the file is chosen
     * until the Account exists to hold the re-wrapped copy. Deliberately not instance state: the
     * passphrase is a secret, and a rotation means the file is picked again rather than kept. The
     * certificate source is left as it was while a file waits, so a file lost this way falls back
     * to the identity the Account already has rather than to none.
     */
    private class PendingImport(val archive: ByteArray, val passphrase: CharArray) {
        fun wipe() {
            passphrase.fill('\u0000')
            archive.fill(0)
        }
    }

    private companion object {
        /**
         * Header names for an identity-aware proxy's service token. Names, never values: the value
         * is a live credential and the user pastes it into a masked field.
         */
        val PROXY_HEADER_NAMES = listOf("CF-Access-Client-Id", "CF-Access-Client-Secret")

        /**
         * The save-time check's request: the same properties [DavProbe.propfind] asks for, so a
         * check that follows redirects reads the answer the way the plain probe did.
         */
        val CHECK_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:resourcetype/>
                <d:displayname/>
                <d:current-user-principal/>
              </d:prop>
            </d:propfind>
        """.trimIndent()

        const val KEY_URL = "url"
        const val KEY_LABEL = "label"
        const val KEY_USERNAME = "username"
        const val KEY_CERT_SOURCE = "certSource"
        const val KEY_CERT_ALIAS = "certAlias"
        const val CERT_KEYCHAIN = "keychain"
        const val CERT_IMPORTED = "imported"
        const val KEY_STORED = "stored"
        const val KEY_URL_LOCKED = "urlLocked"
        const val KEY_URL_INFO = "urlInfo"
        const val KEY_PASSWORD_CLEARED = "passwordCleared"
        const val KEY_ADVANCED_OPEN = "advancedOpen"
        const val KEY_HEADER_NAMES = "headerNames"
        const val KEY_SAVED_HEADERS = "savedHeaderNames"
        const val KEY_HEADER_STORED_INDICES = "headerStoredIndices"
        const val KEY_PREFILLED = "prefilled"
        const val KEY_SUMMARY = "summary"
        const val KEY_SAVED_VISIBLE = "savedVisible"
        const val KEY_DETAILS = "details"
        const val KEY_DETAILS_VISIBLE = "detailsVisible"
        const val KEY_MOVED_TO = "movedTo"
    }
}
