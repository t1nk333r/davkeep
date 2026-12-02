package app.davkeep.ui

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import app.davkeep.R
import app.davkeep.core.HeldReason

/**
 * The words the log is shown in, behind an interface so that what a row and a shared log say can be
 * tested without a device: the app reads them from its resources, a test from a table of ids.
 */
internal interface LogWords {
    fun text(id: Int, vararg args: Any): String

    fun quantity(id: Int, count: Int, vararg args: Any): String
}

internal class ResourceLogWords(private val context: Context) : LogWords {
    override fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    override fun quantity(id: Int, count: Int, vararg args: Any): String =
        context.resources.getQuantityString(id, count, *args)
}

/** One row of the list: a day's heading, or a run. */
internal sealed interface LogItem {
    data class Day(val label: String) : LogItem

    data class Run(val run: LogRun, val expanded: Boolean, val showAccount: Boolean) : LogItem
}

/**
 * The runs as rows, under a heading for each day.
 *
 * A row is a run, not a line of the file: what a reader wants first is when, which sync and how it
 * went, in one line, and the evidence one tap away. A failed run opens on its own, because its
 * evidence is what the reader came for.
 */
internal class LogsAdapter(
    private val onToggle: (LogRun) -> Unit,
) : ListAdapter<LogItem, RecyclerView.ViewHolder>(DIFFERENCE) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is LogItem.Day -> TYPE_DAY
        is LogItem.Run -> TYPE_RUN
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_DAY) {
            DayRow(inflater.inflate(R.layout.item_log_day, parent, false))
        } else {
            RunRow(inflater.inflate(R.layout.item_log, parent, false), onToggle)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is LogItem.Day -> (holder as DayRow).bind(item)
            is LogItem.Run -> (holder as RunRow).bind(item)
        }
    }

    internal class DayRow(view: View) : RecyclerView.ViewHolder(view) {
        private val label: TextView = view.findViewById(R.id.log_day)

        init {
            ViewCompat.setAccessibilityHeading(label, true)
        }

        fun bind(item: LogItem.Day) {
            label.text = item.label
        }
    }

    internal class RunRow(view: View, private val onToggle: (LogRun) -> Unit) : RecyclerView.ViewHolder(view) {
        private val time: TextView = view.findViewById(R.id.log_time)
        private val label: TextView = view.findViewById(R.id.log_label)
        private val outcome: TextView = view.findViewById(R.id.log_outcome)
        private val headline: TextView = view.findViewById(R.id.log_headline)
        private val repeated: TextView = view.findViewById(R.id.log_repeated)
        private val account: TextView = view.findViewById(R.id.log_account)
        private val details: TextView = view.findViewById(R.id.log_details)
        private val evidence: TextView = view.findViewById(R.id.log_evidence)
        private val steps: TextView = view.findViewById(R.id.log_steps)

        private var bound: LogRun? = null

        init {
            view.setOnClickListener { bound?.let(onToggle) }
        }

        fun bind(item: LogItem.Run) {
            val context = itemView.context
            val words = ResourceLogWords(context)
            val run = item.run
            val zone = ZoneId.systemDefault()
            bound = run

            time.text = run.at?.let { ROW_TIME.format(it.atZone(zone)) }.orEmpty()
            label.text = runLabel(words, run)
            val word = outcomeWord(run)
            outcome.visibility = if (word == null) View.GONE else View.VISIBLE
            if (word != null) {
                outcome.setText(word)
                outcome.setTextColor(outcomeColor(context, run))
            }
            headline.show(shownHeadline(words, run))

            repeated.show(repeatedLine(words, run, zone, Locale.getDefault()))
            account.show(
                run.account?.takeIf { item.showAccount }?.let { words.text(R.string.log_account_line, it) },
            )

            val opened = if (item.expanded) runDetails(words, run) else null
            details.show(opened?.prose?.takeIf { it.isNotEmpty() }?.joinToString("\n"))
            evidence.show(opened?.evidence?.takeIf { it.isNotEmpty() }?.joinToString("\n"))
            steps.show(opened?.steps?.takeIf { it.isNotEmpty() }?.joinToString("\n"))

            // The row opens and closes on a tap, and TalkBack says which it will do and which it is.
            ViewCompat.replaceAccessibilityAction(
                itemView,
                AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                context.getString(if (item.expanded) R.string.details_hide else R.string.details),
                null,
            )
            ViewCompat.setStateDescription(
                itemView,
                context.getString(if (item.expanded) R.string.log_row_expanded else R.string.log_row_collapsed),
            )
        }

        private fun TextView.show(value: String?) {
            visibility = if (value == null) View.GONE else View.VISIBLE
            text = value.orEmpty()
        }
    }

    private companion object {
        const val TYPE_DAY = 0
        const val TYPE_RUN = 1

        /**
         * A run keeps its identity across a re-filter by its key, so opening one row or narrowing the
         * list repaints the rows that changed and leaves the others where they are.
         */
        val DIFFERENCE = object : DiffUtil.ItemCallback<LogItem>() {
            override fun areItemsTheSame(oldItem: LogItem, newItem: LogItem): Boolean = when {
                oldItem is LogItem.Day && newItem is LogItem.Day -> oldItem.label == newItem.label
                oldItem is LogItem.Run && newItem is LogItem.Run -> oldItem.run.key == newItem.run.key
                else -> false
            }

            override fun areContentsTheSame(oldItem: LogItem, newItem: LogItem): Boolean = oldItem == newItem
        }
    }
}

/** The authorities as the platform names them; the constants are inlined, so this is plain JVM. */
private const val CONTACTS_AUTHORITY = android.provider.ContactsContract.AUTHORITY
private const val CALENDAR_AUTHORITY = android.provider.CalendarContract.AUTHORITY

/** "08:02": the day is the heading above the row. */
private val ROW_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

/** Times in a shared log, which is read somewhere else and maybe in another zone. */
private val SHARE_SECOND: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx", Locale.US)
private val SHARE_MINUTE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm xxx", Locale.US)

/** Two spaces between the parts of a shared run's first line. */
private const val COLUMN = "  "
private const val INDENT = "  "
private const val DEEP_INDENT = "    "

/** What ran: "Contacts sync", "Calendar sync", "Discovery". */
internal fun runLabel(words: LogWords, run: LogRun): String = when (run.kind) {
    SyncLog.Kind.DISCOVERY -> words.text(R.string.log_kind_discovery)
    SyncLog.Kind.UNPARSED -> words.text(R.string.log_kind_unparsed)
    SyncLog.Kind.SYNC -> when (run.authority) {
        CONTACTS_AUTHORITY -> words.text(R.string.log_authority_contacts)
        CALENDAR_AUTHORITY -> words.text(R.string.log_authority_calendar)
        else -> words.text(R.string.log_kind_sync)
    }
}

/**
 * How it went, as a word: the colour beside it is never the only signal. A cancelled run stopped
 * rather than failed, and a line nobody can read has no outcome to claim.
 */
internal fun outcomeWord(run: LogRun): Int? = when {
    run.kind == SyncLog.Kind.UNPARSED -> null
    run.end == SyncLog.Ending.CANCELLED -> R.string.log_outcome_stopped
    run.level == SyncLog.Level.ERROR -> R.string.log_outcome_error
    run.level == SyncLog.Level.WARN -> R.string.log_outcome_warn
    // "Synced" only for a sync that ran: a run with nothing selected synced nothing, and a walk on
    // its own lists Collections without syncing any.
    run.end == SyncLog.Ending.NOTHING_SELECTED -> R.string.log_outcome_nothing
    run.kind == SyncLog.Kind.DISCOVERY -> R.string.log_outcome_checked
    else -> R.string.log_outcome_ok
}

/**
 * The headline as a row shows it, or null when it would only repeat the outcome word: a clean run
 * with nothing more to say has the line "Synced." under the word "Synced".
 */
internal fun shownHeadline(words: LogWords, run: LogRun): String? {
    val headline = run.headline
    val word = outcomeWord(run)?.let { words.text(it) } ?: return headline
    return headline.takeUnless { it == "$word." || it == word }
}

/**
 * A walk's outcome as a line under a sync run. The label goes in front only when the sentence does
 * not already start with it, so the line never reads "Discovery: Discovery finished."
 */
internal fun discoveryLine(words: LogWords, summary: String): String =
    if (summary.startsWith(words.text(R.string.log_kind_discovery))) summary else words.text(R.string.log_share_discovery, summary)

/**
 * The colour that goes with [outcomeWord]: the three level colours, and the theme's dim text for a
 * run that stopped or a line nobody can read, which are neither a failure nor a success.
 */
internal fun outcomeColor(context: Context, run: LogRun): Int = when {
    run.kind == SyncLog.Kind.UNPARSED || run.end == SyncLog.Ending.CANCELLED -> dimTextColor(context)
    run.level == SyncLog.Level.INFO && run.end == SyncLog.Ending.NOTHING_SELECTED -> dimTextColor(context)
    run.level == SyncLog.Level.ERROR -> ContextCompat.getColor(context, R.color.level_error)
    run.level == SyncLog.Level.WARN -> ContextCompat.getColor(context, R.color.level_warn)
    else -> ContextCompat.getColor(context, R.color.level_info)
}

/**
 * The screen's second-rank text colour, as the theme resolves it. The fallback is unreachable under
 * this app's theme, and grey rather than transparent so that a line would still be visible.
 */
private fun dimTextColor(context: Context): Int =
    MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY)

/**
 * "Repeated 14 times since 03:08.", "since Mon 03:08." when the first repeat was on another day of
 * the last week, and "since 24 Nov 03:08." when it was longer ago than that, where a weekday alone
 * could be any of several. The year joins it only when it is not the newest repeat's. Null for a
 * run that happened once.
 */
internal fun repeatedLine(words: LogWords, run: LogRun, zone: ZoneId, locale: Locale): String? {
    if (run.repeats <= 1) return null
    val first = (run.firstAt ?: run.at)?.atZone(zone) ?: return null
    val newest = run.at?.atZone(zone)
    val days = newest?.let { ChronoUnit.DAYS.between(first.toLocalDate(), it.toLocalDate()) } ?: 0L
    val pattern = when {
        days <= 0 -> "HH:mm"
        // A weekday names one day only within the six days before the newest repeat.
        days < 7 -> "EEE HH:mm"
        newest != null && newest.year != first.year -> "d MMM yyyy HH:mm"
        else -> "d MMM HH:mm"
    }
    val since = DateTimeFormatter.ofPattern(pattern, locale).format(first)
    return words.quantity(R.plurals.log_repeated, run.repeats, run.repeats, since)
}

/** "Today", "Yesterday", or the day written out in the reader's own locale. */
internal fun dayLabel(words: LogWords, day: LocalDate, today: LocalDate, locale: Locale): String = when (day) {
    today -> words.text(R.string.log_day_today)
    today.minusDays(1) -> words.text(R.string.log_day_yesterday)
    else -> DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale).format(day)
}

/**
 * The counts a line carries, as sentences to be: only the ones that are not zero, and a field an
 * older build never wrote counts as zero. Each pair is a plural and its arguments, the first of
 * which is the quantity.
 *
 * Unsent edits are counted here only on a run line. A Collection's line says why each of its edits
 * stayed on the phone ([noteLines]), and a bare count under that would say it twice. A sentence that
 * the summary above it already says is dropped by the renderer, which is how "Sent 3 edits" is not
 * printed under a run whose summary is exactly that.
 */
internal fun countLines(entry: SyncLog.Entry): List<Pair<Int, IntArray>> = buildList {
    val written = entry.written ?: 0
    val deleted = entry.deleted ?: 0
    when {
        written > 0 && deleted > 0 -> add(R.plurals.log_wrote_and_deleted to intArrayOf(written, deleted))
        written > 0 -> add(R.plurals.log_wrote to intArrayOf(written))
        deleted > 0 -> add(R.plurals.log_deleted to intArrayOf(deleted))
    }
    val sent = entry.uploaded ?: 0
    if (sent > 0) add(R.plurals.log_sent to intArrayOf(sent))
    val waiting = entry.pending ?: 0
    if (waiting > 0 && entry.collectionId == null) add(R.plurals.log_waiting to intArrayOf(waiting))
}

/**
 * Why a Collection's edits stayed on the phone, and what the run left alone, as sentences to be.
 *
 * An edit held for a reason the next run clears (or for none, after a failed request) is one
 * "will try again" sentence; a reason that does not clear on its own is its own sentence, because
 * the next sync will not fix it and the reader needs to know why.
 */
internal fun noteLines(entry: SyncLog.Entry): List<Pair<Int, IntArray>> = buildList {
    val stuck = entry.held.filterKeys { !it.clearsOnRetry }.filterValues { it > 0 }
    val retrying = (entry.pending ?: 0) - stuck.values.sum()
    if (entry.collectionId != null && retrying > 0) add(R.plurals.log_collection_pending to intArrayOf(retrying))
    stuck.entries.sortedBy { it.key.ordinal }.forEach { (reason, count) -> add(heldPlural(reason) to intArrayOf(count)) }
    entry.undone?.takeIf { it > 0 }?.let { add(R.plurals.log_undone_meeting to intArrayOf(it)) }
    entry.heldBack?.takeIf { it > 0 }?.let { add(R.plurals.log_held_back to intArrayOf(it)) }
    entry.unreadable?.takeIf { it > 0 }?.let { add(R.plurals.log_unreadable to intArrayOf(it)) }
}

private fun heldPlural(reason: HeldReason): Int = when (reason) {
    HeldReason.NO_STORED_COPY -> R.plurals.log_collection_pending
    HeldReason.OVERSIZE -> R.plurals.log_held_oversize
    HeldReason.UNREADABLE_COPY -> R.plurals.log_held_unreadable
    HeldReason.SHARED_FILE -> R.plurals.log_held_shared_file
    HeldReason.NO_ITEM -> R.plurals.log_held_no_item
    HeldReason.NO_START -> R.plurals.log_held_no_start
    HeldReason.NEW_WITHOUT_START -> R.plurals.log_held_new_without_start
    HeldReason.MEETING_NOT_ON_SERVER -> R.plurals.log_held_meeting_gone
}

internal fun sentence(words: LogWords, counted: Pair<Int, IntArray>): String =
    words.quantity(counted.first, counted.second[0], *counted.second.toTypedArray())

/**
 * The evidence the classifier read, one "Label: value" line each, in the order the Details expander
 * uses. A field nothing observed is left out rather than shown as empty.
 */
internal fun evidenceLines(words: LogWords, entry: SyncLog.Entry): List<String> = buildList {
    val method = entry.method
    val status = entry.httpStatus
    when {
        method != null && status != null ->
            add(words.text(R.string.details_request_status, method, status.toString()))
        method != null -> add(words.text(R.string.details_method, method))
        status != null -> add(words.text(R.string.details_status, status.toString()))
    }
    entry.firstBodyLine?.let { add(words.text(R.string.details_body, it)) }
    entry.certificateOffered?.let { sent ->
        add(words.text(R.string.details_certificate, words.text(if (sent) R.string.value_yes else R.string.value_no)))
    }
    entry.location?.let { add(words.text(R.string.details_location, it)) }
    entry.davCondition?.let { add(words.text(R.string.details_condition, it)) }
    entry.errorClass?.let { add(words.text(R.string.details_class, it.name)) }
    entry.cause?.let { add(words.text(R.string.details_cause, it)) }
}

/** What an opened row shows under its headline. */
internal data class RunDetails(val prose: List<String>, val evidence: List<String>, val steps: List<String>)

/**
 * An opened row: a sentence per Collection with what else it has to say, what the run line adds,
 * then the evidence, then the walk.
 */
internal fun runDetails(words: LogWords, run: LogRun): RunDetails {
    val prose = ArrayList<String>()
    val evidence = ArrayList<String>()
    for (entry in run.collections) {
        prose += collectionSentence(words, entry, run.authority)
        prose += extraSentences(words, entry)
        appendEvidence(evidence, evidenceLines(words, entry))
    }
    shownRemark(words, run)?.let { prose += it }
    run.runLine?.let { line ->
        if (run.collections.isEmpty()) prose += extraSentences(words, line).filter { it != run.headline }
        val own = evidenceLines(words, line)
        // A run that stopped on a Collection's failure carries the same evidence; once is enough.
        if (run.collections.none { evidenceLines(words, it) == own }) appendEvidence(evidence, own)
    }
    val steps = ArrayList<String>()
    val walkOnly = run.kind == SyncLog.Kind.DISCOVERY
    run.discoveries.forEachIndexed { index, walk ->
        when {
            !walkOnly -> steps += discoveryLine(words, walk.summary)
            // An older build wrote a walk as one line per step, so every line after the first is one.
            index > 0 -> steps += walk.summary
        }
        steps += walk.steps
    }
    return RunDetails(prose, evidence, steps)
}

/**
 * What the run line adds under the headline, or null when it adds nothing. A bare "Synced." adds
 * nothing to Collection sentences that already say they synced: it is what a run line says when a
 * Collection's note took the headline.
 */
internal fun shownRemark(words: LogWords, run: LogRun): String? =
    run.runRemark.takeUnless { it.isEmpty() || isPlainOk(words, it) }

private fun appendEvidence(into: MutableList<String>, lines: List<String>) {
    if (lines.isEmpty()) return
    if (into.isNotEmpty()) into += ""
    into += lines
}

/** A line's held, undone and count sentences, without the ones its summary already says. */
private fun extraSentences(words: LogWords, entry: SyncLog.Entry): List<String> =
    (noteLines(entry) + countLines(entry))
        .map { sentence(words, it) }
        .filterNot { entry.summary.contains(it) }

/**
 * "The address book "Contacts" failed. <summary>", or "synced" with whatever else it has to say. A
 * summary that is only the plain "ok" adds nothing to "synced", and is left out.
 */
internal fun collectionSentence(words: LogWords, entry: SyncLog.Entry, authority: String?): String {
    val name = entry.displayName ?: entry.collectionId.orEmpty()
    val failed = entry.level == SyncLog.Level.ERROR
    val lead = when (authority) {
        CALENDAR_AUTHORITY ->
            words.text(if (failed) R.string.log_collection_failed_calendar else R.string.log_collection_synced_calendar, name)
        CONTACTS_AUTHORITY ->
            words.text(if (failed) R.string.log_collection_failed_addressbook else R.string.log_collection_synced_addressbook, name)
        // A line from before authorities were recorded: the name is all there is to go on.
        else -> return words.text(R.string.log_share_collection_other, name, entry.summary)
    }
    val summary = entry.summary.takeUnless { isPlainOk(words, it) }
    return listOfNotNull(lead, summary).joinToString(" ")
}

private fun isPlainOk(words: LogWords, summary: String): Boolean =
    summary == words.text(R.string.log_collection_ok) || summary.equals("ok", ignoreCase = true)

/**
 * The text Share hands over: a header that says which build wrote it and when, what the reader had
 * narrowed to, and then one block per run in the order the screen shows them.
 *
 * Every run the filter matched travels, written the way the expanded row reads, with the evidence
 * indented under the line it belongs to. Times carry their offset, because a shared log is read
 * somewhere else.
 *
 * @param runs the runs to share, in display order.
 * @param total how many runs the log holds, unfiltered.
 * @param filterParts what the reader narrowed to, already phrased; empty when nothing is narrowed.
 */
internal fun logShareText(
    words: LogWords,
    versionName: String,
    versionCode: Int,
    sharedAt: ZonedDateTime,
    runs: List<LogRun>,
    total: Int,
    filterParts: List<String>,
    newestFirst: Boolean,
): String = buildString {
    val zone = sharedAt.zone
    append(words.text(R.string.log_share_header, versionName, versionCode, SHARE_MINUTE.format(sharedAt)))
    append('\n')
    if (filterParts.isEmpty()) {
        append(words.quantity(if (newestFirst) R.plurals.log_share_all else R.plurals.log_share_all_oldest, total, total))
    } else {
        append(words.quantity(R.plurals.log_share_filtered, total, runs.size, total, joinParts(filterParts)))
    }
    append('\n')
    for (run in runs) {
        append('\n')
        appendShareBlock(words, run, zone)
    }
}

private fun StringBuilder.appendShareBlock(words: LogWords, run: LogRun, zone: ZoneId) {
    val head = listOfNotNull(
        run.at?.let { SHARE_SECOND.format(it.atZone(zone)) },
        runLabel(words, run),
        outcomeWord(run)?.let { words.text(it) },
        run.account?.let { "(${words.text(R.string.log_account_line, it)})" },
    )
    append(head.joinToString(COLUMN)).append('\n')
    shownHeadline(words, run)?.let { line(INDENT, it) }
    if (run.repeats > 1) {
        val first = (run.firstAt ?: run.at)?.atZone(zone)
        if (first != null) line(INDENT, words.quantity(R.plurals.log_repeated, run.repeats, run.repeats, SHARE_MINUTE.format(first)))
    }
    for (entry in run.collections) {
        line(INDENT, shareCollection(words, entry, run.authority))
        extraSentences(words, entry).forEach { line(DEEP_INDENT, it) }
        evidenceLines(words, entry).forEach { line(DEEP_INDENT, it) }
    }
    shownRemark(words, run)?.let { line(INDENT, it) }
    run.runLine?.let { own ->
        if (run.collections.isEmpty()) extraSentences(words, own).filter { it != run.headline }.forEach { line(DEEP_INDENT, it) }
        val evidence = evidenceLines(words, own)
        if (run.collections.none { evidenceLines(words, it) == evidence }) evidence.forEach { line(DEEP_INDENT, it) }
    }
    val walkOnly = run.kind == SyncLog.Kind.DISCOVERY
    run.discoveries.forEachIndexed { index, walk ->
        when {
            !walkOnly -> line(INDENT, discoveryLine(words, walk.summary))
            index > 0 -> line(DEEP_INDENT, walk.summary)
        }
        walk.steps.forEach { line(DEEP_INDENT, it) }
    }
}

private fun StringBuilder.line(indent: String, text: String) {
    append(indent).append(text).append('\n')
}

private fun shareCollection(words: LogWords, entry: SyncLog.Entry, authority: String?): String {
    val name = entry.displayName ?: entry.collectionId.orEmpty()
    return when (authority) {
        CALENDAR_AUTHORITY -> words.text(R.string.log_share_collection_calendar, name, entry.summary)
        CONTACTS_AUTHORITY -> words.text(R.string.log_share_collection_addressbook, name, entry.summary)
        else -> words.text(R.string.log_share_collection_other, name, entry.summary)
    }
}

/** "a", "a and b", "a, b and c". */
internal fun joinParts(parts: List<String>): String = when (parts.size) {
    0 -> ""
    1 -> parts.single()
    else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last()
}

/** The local day a run belongs under, or null for a line with no time. */
internal fun runDay(run: LogRun, zone: ZoneId): LocalDate? = run.at?.atZone(zone)?.toLocalDate()

/** The rows for [runs], in the order given, with a day heading wherever the day changes. */
internal fun logItems(
    words: LogWords,
    runs: List<LogRun>,
    expanded: (LogRun) -> Boolean,
    showAccount: Boolean,
    now: Instant,
    zone: ZoneId,
    locale: Locale,
): List<LogItem> {
    val today = now.atZone(zone).toLocalDate()
    val items = ArrayList<LogItem>(runs.size + 8)
    var day: LocalDate? = null
    for (run in runs) {
        val date = runDay(run, zone)
        if (date != null && date != day) {
            items += LogItem.Day(dayLabel(words, date, today, locale))
            day = date
        }
        items += LogItem.Run(run, expanded(run), showAccount)
    }
    return items
}
