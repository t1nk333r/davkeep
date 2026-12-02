package app.davkeep.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.format.DateUtils
import android.view.View
import android.view.ViewParent
import android.widget.EditText
import android.widget.Toast
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputLayout
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import app.davkeep.R
import app.davkeep.core.ClientCertificateInfo
import app.davkeep.core.ClientCertificateSource
import app.davkeep.core.CollectionType
import app.davkeep.core.DavAccount
import app.davkeep.core.DavCollection
import app.davkeep.core.SyncError
import app.davkeep.net.loggableUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Shared rendering rules, so both screens describe the same facts the same way. */

private const val MAX_BODY_LINE = 300

/**
 * `displayname` when the server gave one, otherwise the URL's last segment, verbatim.
 *
 * An opaque name is shown as it is: a UUID dressed up as something friendly removes the user's
 * only means of noticing that the wrong Collection is selected.
 */
internal fun collectionTitle(collection: DavCollection): String =
    collection.displayName?.takeIf { it.isNotBlank() } ?: urlLastSegment(collection.url)

internal fun urlLastSegment(url: String): String {
    val trimmed = url.substringBefore('?').substringBefore('#').trimEnd('/')
    return trimmed.substringAfterLast('/').ifEmpty { trimmed }
}

/** The type as a word inside a sentence: "address book", "calendar". */
internal fun collectionTypeLabel(context: Context, type: CollectionType): String = context.getString(
    when (type) {
        CollectionType.ADDRESS_BOOK -> R.string.type_addressbook
        CollectionType.CALENDAR -> R.string.type_calendar
    },
)

/**
 * The type as a label that starts a line: a Collection row's summary, the Collection screen's
 * subtitle. Separate from [collectionTypeLabel] because a sentence and a label capitalise apart.
 */
internal fun collectionTypeTitle(context: Context, type: CollectionType): String = context.getString(
    when (type) {
        CollectionType.ADDRESS_BOOK -> R.string.type_addressbook_label
        CollectionType.CALENDAR -> R.string.type_calendar_label
    },
)

/**
 * Which fixed phrase a Collection's state is, or null when the state is the last report's own
 * summary. Pure, so the order of the checks is testable without a device.
 *
 * Availability comes first: a Collection the server no longer lists stays unavailable whatever the
 * user selected. A deselected Collection comes next, because the report it carries is from before it
 * was turned off and would describe a sync that is no longer happening.
 */
internal fun collectionStateResource(collection: DavCollection, report: CollectionReport?): Int? = when {
    !collection.available -> R.string.collection_unavailable
    !collection.selected -> R.string.collection_off
    report == null -> R.string.collection_not_synced
    report.outcome == CollectionOutcome.OK -> R.string.collection_synced
    report.summary == null -> R.string.collection_not_synced
    else -> null
}

/**
 * A Collection's last outcome, in the fewest words that stay true.
 *
 * Shared because two screens show it — the row on the accounts screen, ellipsized, and the
 * Collection's own screen, in full — and two copies of it drifted immediately: one reported the
 * same stored report as "synced" and the other as "not synced yet".
 *
 * A Collection that vanished from the server is unavailable, never deleted.
 */
internal fun collectionState(
    context: Context,
    collection: DavCollection,
    report: CollectionReport?,
): String = collectionStateResource(collection, report)?.let { context.getString(it) }
    ?: report?.summary.orEmpty()

/**
 * A Collection's state in the fewest words, for its row on the accounts screen, where the line also
 * carries the type and "read-only" and is cut to one line. A failure's full sentence is on the
 * Collection's own screen ([collectionState]); here it is only a word.
 */
internal fun collectionRowStateResource(collection: DavCollection, report: CollectionReport?): Int =
    collectionStateResource(collection, report)?.let { if (it == R.string.collection_unavailable) R.string.collection_gone else it }
        ?: when (report?.outcome) {
            CollectionOutcome.FAILED -> R.string.collection_failed
            CollectionOutcome.SKIPPED -> R.string.collection_refused
            else -> R.string.collection_synced
        }

/**
 * A Collection's URL as the screen shows and copies it: without a username or password. Builds
 * before this one stored the address as typed, `https://user:secret@host/` included, and every
 * Collection URL resolved against it carried the same userinfo.
 */
internal fun displayUrl(url: String): String =
    url.toHttpUrlOrNull()?.takeIf { it.username.isNotEmpty() || it.password.isNotEmpty() }
        ?.newBuilder()?.username("")?.password("")?.build()?.toString()
        ?: url

/** The Collections a run would visit: [app.davkeep.sync.SyncEngine]'s own filter. */
internal fun syncedCollections(collections: List<DavCollection>): List<DavCollection> =
    collections.filter { it.selected && it.available }

/**
 * What the card's detail sentence says, before it is put into words.
 *
 * Kept apart from the strings so that which case applies is testable without a device: the card
 * used to count every Collection the last report named, including ones the user had since turned
 * off, and said "1 of 3 Collections failed" about an Account with one Collection selected.
 */
internal sealed interface StatusDetail {
    data object NothingSelected : StatusDetail
    data object NeverSynced : StatusDetail
    data object Ok : StatusDetail
    data class Partial(val failed: Int, val total: Int) : StatusDetail
    data class Failed(val total: Int) : StatusDetail

    /** A run-level reason, which counts of zero would hide. */
    data class Summary(val text: String) : StatusDetail
}

/** The verdict and the sentence under it, from the same pruned report so the two cannot disagree. */
internal data class CardStatus(val status: AccountStatus, val detail: StatusDetail)

/**
 * The card's verdict for an Account, from the selected, available Collections only.
 *
 * With nothing selected there is nothing to sync and nothing to judge, so the card says how to start
 * rather than repeating the verdict of a sync that will not run again. Otherwise the report is pruned
 * to the Collections still in the run, and the verdict is counted from what is left: a Collection the
 * user turned off after it failed no longer makes the Account read as failing.
 *
 * A run-level reason is the exception, because it is about the run rather than any one Collection —
 * the Credentials were refused before the first one, say — and counts of zero would hide it. The
 * failing authority's, not the last run's: the last run may be the one that succeeded.
 */
internal fun cardStatus(report: AccountReport?, collections: List<DavCollection>): CardStatus {
    val synced = syncedCollections(collections)
    if (synced.isEmpty()) return CardStatus(AccountStatus.NEVER_SYNCED, StatusDetail.NothingSelected)
    if (report == null) return CardStatus(AccountStatus.NEVER_SYNCED, StatusDetail.NeverSynced)
    // Pruned by authority as well: an authority with nothing selected no longer runs, so whatever
    // it said last, a failure included, would otherwise never be replaced.
    val pruned = report
        .withCollections(synced.map { it.id }.toSet())
        .withAuthorities(app.davkeep.sync.syncableAuthorities(collections))
    pruned.composedSummary?.let { return CardStatus(pruned.composedStatus, StatusDetail.Summary(it)) }
    val considered = pruned.collections.filter { it.outcome != CollectionOutcome.SKIPPED }
    if (considered.isEmpty()) {
        // Nothing left to count: either every selected Collection only had something to say (§5
        // class 3), or none of them has synced since it was turned on.
        return if (pruned.composedStatus == AccountStatus.OK) {
            CardStatus(AccountStatus.OK, StatusDetail.Ok)
        } else {
            CardStatus(AccountStatus.NEVER_SYNCED, StatusDetail.NeverSynced)
        }
    }
    val failed = considered.count { it.outcome == CollectionOutcome.FAILED }
    return when (failed) {
        0 -> CardStatus(AccountStatus.OK, StatusDetail.Ok)
        considered.size -> CardStatus(AccountStatus.FAILED, StatusDetail.Failed(considered.size))
        else -> CardStatus(AccountStatus.PARTIAL, StatusDetail.Partial(failed, considered.size))
    }
}

internal fun statusDetail(context: Context, detail: StatusDetail): String = when (detail) {
    StatusDetail.NothingSelected -> context.getString(R.string.status_detail_nothing_selected)
    StatusDetail.NeverSynced -> context.getString(R.string.status_detail_never_synced)
    StatusDetail.Ok -> context.getString(R.string.status_detail_ok)
    // Keyed on the total, which the noun belongs to: "1 of 3 Collections failed."
    is StatusDetail.Partial -> context.resources.getQuantityString(
        R.plurals.status_detail_partial_n,
        detail.total,
        detail.failed,
        detail.total,
    )

    is StatusDetail.Failed -> context.resources.getQuantityString(
        R.plurals.status_detail_failed_n,
        detail.total,
        detail.total,
    )

    is StatusDetail.Summary -> detail.text
}

/** The card's detail sentence for an Account and its Collections. */
internal fun statusDetail(context: Context, report: AccountReport?, collections: List<DavCollection>): String =
    statusDetail(context, cardStatus(report, collections).detail)

/**
 * What the status chip on an Account's card says. One value per chip text, so the chip has exactly
 * one way to say each state.
 */
internal enum class StatusChip { SYNCED, SYNCING, FAILED, PARTIAL, WAITING, NEVER_SYNCED, DISCONNECTED }

/**
 * The chip for a connected Account.
 *
 * A run in progress outranks everything: it is about to replace whatever the chip would say. A
 * deferred run comes next, because §8's waiting state is what the user acts on with "Sync anyway",
 * and the detail sentence under the chip still carries a failure that came before it.
 */
internal fun statusChip(status: AccountStatus, syncing: Boolean, deferred: Boolean): StatusChip = when {
    syncing -> StatusChip.SYNCING
    deferred -> StatusChip.WAITING
    else -> when (status) {
        AccountStatus.OK -> StatusChip.SYNCED
        AccountStatus.PARTIAL -> StatusChip.PARTIAL
        AccountStatus.FAILED -> StatusChip.FAILED
        AccountStatus.NEVER_SYNCED -> StatusChip.NEVER_SYNCED
    }
}

internal fun StatusChip.labelResource(): Int = when (this) {
    StatusChip.SYNCED -> R.string.status_ok
    StatusChip.SYNCING -> R.string.status_syncing
    StatusChip.FAILED -> R.string.status_failed
    StatusChip.PARTIAL -> R.string.status_partial
    StatusChip.WAITING -> R.string.status_waiting
    StatusChip.NEVER_SYNCED -> R.string.status_never_synced
    StatusChip.DISCONNECTED -> R.string.status_disconnected
}

internal fun StatusChip.iconResource(): Int = when (this) {
    StatusChip.SYNCED -> R.drawable.ic_status_ok
    StatusChip.FAILED, StatusChip.PARTIAL -> R.drawable.ic_status_error
    StatusChip.SYNCING, StatusChip.WAITING, StatusChip.NEVER_SYNCED, StatusChip.DISCONNECTED ->
        R.drawable.ic_status_sync
}

/**
 * Whether the chip is drawn in the error container colours. A failure of some Collections is still a
 * failure; every other state, including a disconnected Account, is information.
 */
internal fun StatusChip.isFailure(): Boolean = this == StatusChip.FAILED || this == StatusChip.PARTIAL

/** "Last synced" is shown for these, and "Last tried" only where the last try is not the last success. */
internal fun showsLastTried(status: AccountStatus): Boolean =
    status == AccountStatus.FAILED || status == AccountStatus.PARTIAL

internal fun lastSyncLabel(context: Context, atMillis: Long?): String =
    if (atMillis == null || atMillis <= 0L) {
        context.getString(R.string.last_sync_never)
    } else {
        context.getString(R.string.last_sync, DateUtils.getRelativeTimeSpanString(atMillis))
    }

/** Null when nothing has been tried yet, so the line can be left out. */
internal fun lastTriedLabel(context: Context, atMillis: Long): String? =
    if (atMillis <= 0L) {
        null
    } else {
        context.getString(R.string.last_tried, DateUtils.getRelativeTimeSpanString(atMillis))
    }

/**
 * §8's interval as the card and the chooser say it.
 *
 * A value nothing offers is spelled in minutes rather than replaced with the default: a build that
 * offered more intervals, or one that offered fewer, still leaves the Account on the interval it
 * was actually given, and a row that named a different one would describe a schedule the framework
 * does not have.
 */
internal fun intervalLabel(context: Context, seconds: Long): String {
    val label = intervalLabelResource(seconds)
    return if (label == null) {
        context.getString(R.string.interval_minutes, seconds / 60)
    } else {
        context.getString(label)
    }
}

/**
 * The string one interval is known by, or null when nothing offers it.
 *
 * Separate from [intervalLabel] so that "every interval the chooser offers has a name of its own"
 * is checkable without a device: two options that rendered identically would be a chooser whose
 * answer the user cannot predict.
 */
internal fun intervalLabelResource(seconds: Long): Int? = when (seconds) {
    15L * 60 -> R.string.interval_15_minutes
    30L * 60 -> R.string.interval_30_minutes
    60L * 60 -> R.string.interval_hourly
    2L * 60 * 60 -> R.string.interval_2_hours
    6L * 60 * 60 -> R.string.interval_6_hours
    24L * 60 * 60 -> R.string.interval_daily
    else -> null
}

/**
 * A client certificate's expiry as a plain date, in the device's own zone.
 *
 * A date and not a verdict: an expired certificate is reported and offered, never refused, because
 * whether one is still accepted is the server's answer to give — the app has no way to know, and a
 * refusal here would take away the only way to find out.
 */
internal fun certificateDate(notAfter: Long): String =
    DateTimeFormatter.ISO_LOCAL_DATE.format(Instant.ofEpochMilli(notAfter).atZone(ZoneId.systemDefault()))

/**
 * The Account's client certificate as one line, for the settings screen and for the setup screen's
 * own status line. Null when the Account has none, so a caller can leave its row out.
 *
 * The two sources are named apart on purpose: a KeyChain alias that no longer resolves and an
 * archive that is gone after a restore look identical in a TLS failure, and telling them apart is
 * the whole reason both are offered.
 */
internal fun certificateLine(
    context: Context,
    source: ClientCertificateSource?,
    info: ClientCertificateInfo?,
): String? = when (source) {
    null -> null
    is ClientCertificateSource.KeyChainAlias -> context.getString(R.string.certificate_keychain, source.alias)
    ClientCertificateSource.Imported -> when {
        info == null -> context.getString(R.string.certificate_imported_missing)
        info.expired -> context.getString(
            R.string.certificate_imported_expired,
            info.subject,
            certificateDate(info.notAfter),
        )

        else -> context.getString(
            R.string.certificate_imported_valid,
            info.subject,
            certificateDate(info.notAfter),
        )
    }
}

/** What an imported identity says about itself, one fact per line. */
internal fun certificateDetails(context: Context, info: ClientCertificateInfo): String = listOf(
    context.getString(R.string.certificate_subject, info.subject),
    context.getString(R.string.certificate_issuer, info.issuer),
    context.getString(
        if (info.expired) R.string.certificate_expired else R.string.certificate_expires,
        certificateDate(info.notAfter),
    ),
).joinToString("\n")

/**
 * The Details expander's text: what was observed, verbatim, in a fixed order, so that a support
 * conversation can start from it. Nothing here is inferred — "Client certificate sent: no" is a
 * report that the KeyChain alias callback never fired, not a claim about what the server wanted.
 *
 * The cause goes through [logCause], the log's own redaction: these lines can be copied out of the
 * app, and an exception's message is free text that can carry an address with a token in its query.
 */
internal fun errorDetails(context: Context, error: SyncError): String = buildString {
    appendLine(
        context.getString(
            R.string.details_status,
            error.httpStatus?.toString() ?: context.getString(R.string.value_no_response),
        ),
    )
    appendLine(context.getString(R.string.details_body, error.firstBodyLine ?: context.getString(R.string.value_none)))
    appendLine(
        context.getString(
            R.string.details_certificate,
            context.getString(if (error.certificateOffered) R.string.value_yes else R.string.value_no),
        ),
    )
    appendLine(context.getString(R.string.details_method, error.requestMethod ?: context.getString(R.string.value_none)))
    error.location?.let { appendLine(context.getString(R.string.details_location, it)) }
    appendLine(context.getString(R.string.details_class, error.errorClass.name))
    error.davCondition?.let { appendLine(context.getString(R.string.details_condition, it)) }
    logCause(error.cause)?.let { appendLine(context.getString(R.string.details_cause, it)) }
}.trimEnd()

/**
 * One row of the Test connection matrix: the observable facts first, then the classifier's reading.
 *
 * A redirect adds where it pointed, as scheme, host and path only: a proxy's sign-in address
 * carries a signed token in its query, and this row can be copied out of the app.
 *
 * @param base the URL the request was sent to, which a relative `Location` is resolved against.
 */
internal fun diagnoseRow(context: Context, outcome: ProbeOutcome, base: String? = null): String = buildString {
    appendLine(
        context.getString(
            R.string.diagnose_row_head,
            outcome.evidence.httpStatus?.toString() ?: context.getString(R.string.value_no_response),
            context.getString(if (outcome.evidence.certificateOffered) R.string.value_yes else R.string.value_no),
            outcome.error.requestMethod ?: context.getString(R.string.value_none),
        ),
    )
    val status = outcome.evidence.httpStatus
    val location = outcome.evidence.locationHeader
    if (status != null && status in 300..399 && location != null) {
        appendLine(context.getString(R.string.diagnose_location, loggableUrl(location, base)))
    }
    appendLine(outcome.error.summary)
    outcome.error.firstBodyLine?.let { appendLine(context.getString(R.string.details_body, clip(it, MAX_BODY_LINE))) }
}.trimEnd()

/** One planned step of the Test connection matrix: a request to send, or one already covered. */
internal sealed interface DiagnoseStep {
    val variant: Int

    data class Send(override val variant: Int, val account: DavAccount) : DiagnoseStep

    /** [reason] says why the request would add nothing; nothing is sent for it. */
    data class Skip(override val variant: Int, val reason: Int) : DiagnoseStep
}

/**
 * The four requests Test connection may send, minus the ones that would repeat a request already in
 * the plan.
 *
 * An Account with no Headers has a "without the Headers" request identical to the first one, and
 * sending it twice says nothing new while spending a request against a service token's rate limit.
 * Each skipped step names why, so the matrix still shows four rows and none of them is a mystery.
 * The bound stays at four: there is no step this can add.
 */
internal fun diagnosePlan(loaded: DavAccount): List<DiagnoseStep> {
    val candidates = listOf(
        R.string.diagnose_variant_with_credentials to loaded,
        R.string.diagnose_variant_without_headers to loaded.copy(headers = emptyList()),
        R.string.diagnose_variant_without_certificate to loaded.copy(certificate = null),
        R.string.diagnose_variant_unauthenticated to loaded.copy(
            headers = emptyList(),
            certificate = null,
            username = null,
            password = null,
        ),
    )
    val sent = ArrayList<DavAccount>(candidates.size)
    return candidates.map { (variant, account) ->
        if (account in sent) {
            DiagnoseStep.Skip(variant, diagnoseSkipReason(variant))
        } else {
            sent += account
            DiagnoseStep.Send(variant, account)
        }
    }
}

/**
 * Why a step repeats an earlier one. Leaving out the Headers changes nothing only when there are
 * none, and leaving out the certificate only when there is none; the last step can repeat an
 * earlier one for more than one reason, so it says only that it would.
 */
private fun diagnoseSkipReason(variant: Int): Int = when (variant) {
    R.string.diagnose_variant_without_headers -> R.string.diagnose_skipped_no_headers
    R.string.diagnose_variant_without_certificate -> R.string.diagnose_skipped_no_certificate
    else -> R.string.diagnose_skipped_same
}

/**
 * Shows a field's error where Material 3 shows it, and clears it the same way.
 *
 * `TextInputEditText.setError` is not that. It draws the old compound-drawable icon in the field's
 * own corner and no message at all, so the one line that says what is wrong never appears — the
 * error belongs to the box the field sits in. Every field in this app is inside one, which is why
 * the box is found from the field rather than passed in.
 *
 * A null message clears it, because Material's box does not clear its own error when the user
 * starts typing: without this, a complaint about an empty URL would sit under a field that now has
 * one.
 */
internal fun EditText.fieldError(message: CharSequence?) {
    // Found by walking up, not taken from the immediate parent: a TextInputLayout puts the field
    // inside its own input frame, so the field's parent is that frame and the cast to the layout
    // would quietly fail, leaving the error nowhere.
    var ancestor: ViewParent? = parent
    while (ancestor != null && ancestor !is TextInputLayout) ancestor = ancestor.parent
    (ancestor as? TextInputLayout)?.error = message
}

/**
 * A Collection's colour as a small circle with a hairline outline.
 *
 * The outline is what keeps a white or near-black calendar colour visible on a surface of the same
 * shade; a square of flat colour disappeared on exactly the Collections whose colour was the
 * surface's.
 */
internal fun applyCollectionColor(view: View, color: Int?) {
    val stroke = (view.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
    view.background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color ?: view.context.getColor(android.R.color.darker_gray))
        setStroke(stroke, MaterialColors.getColor(view, com.google.android.material.R.attr.colorOutline))
    }
}

internal fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
}

private fun clip(text: String, max: Int): String = if (text.length <= max) text else text.take(max) + "…"
