package app.davkeep.ui

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import app.davkeep.core.ErrorClass
import app.davkeep.core.HeldReason
import app.davkeep.net.scrubUrls

/**
 * The capped ring buffer of recent runs: newest last, oldest dropped, viewable and shareable.
 *
 * Redaction here is structural rather than a filter that a later edit could forget. There is no
 * parameter a header *value*, a password or a request header could travel in: the signature accepts
 * an account label, a Collection's id and display name, the classifier's summary and §5's
 * status/method/condition fields. Header *names* are a legitimate failure mode and are not secrets,
 * so the caller may phrase them into a summary.
 *
 * Two fields are free text the app did not phrase: [Entry.firstBodyLine], the first line of a
 * response body, kept because it is the only record of what the *server* said; and [Entry.cause],
 * which [logCause] builds from class names and keeps a message only for the exceptions whose message
 * is a host, an address or a parser position. Every address in a summary, a step, a cause or a body
 * line is cut to scheme, host and path on the way in *and* on the way out ([scrubUrls]), so a proxy's
 * signed login query never reaches the screen or a share, including from a line an older build
 * wrote.
 *
 * **The line format** is a version tag followed by `key=value` fields separated by tabs, with tabs,
 * newlines and backslashes escaped so no value can break the line. Keys are self-describing and a
 * reader keeps the ones it knows and ignores the rest, so a later build may add a field without
 * breaking this one. A line written by an earlier build, seven fields two spaces apart, is read as
 * the fields it has, and a line that is neither is kept verbatim as [Kind.UNPARSED] rather than
 * dropped: a log that silently loses the entry someone needed is worse than one with a raw line in
 * it.
 *
 * **Runs fold.** A run whose lines say exactly what the previous run of the same Account and
 * authority said replaces it and counts itself ([Entry.repeats]), see [LogLines.fold]. A schedule
 * that fails the same way every fifteen minutes is one entry that says so, not a screen of copies.
 */
internal class SyncLog(private val file: File) {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, FILE_NAME))

    /**
     * What the user has to do with the entry: [ERROR] is a failure, [WARN] is something to notice
     * that is not one, [INFO] is a run or a Collection going as it should, including §5's class 3,
     * where the server answered and the app changed its method.
     */
    enum class Level { INFO, WARN, ERROR }

    /** [SYNC] is a run or a Collection's part of one; [DISCOVERY] is the walk that found them. */
    enum class Kind { SYNC, DISCOVERY, UNPARSED }

    /**
     * How a run ended, under the names the line format stores. Mirrors the engine's `RunEnd` without
     * depending on it, so a line keeps its meaning if that type ever changes shape.
     */
    enum class Ending(val key: String) {
        FINISHED("Finished"),
        CANCELLED("Cancelled"),
        ACCOUNT_GONE("AccountGone"),
        NOTHING_SELECTED("NothingSelected"),
        STOPPED_EARLY("StoppedEarly"),
        ;

        companion object {
            fun of(key: String): Ending? = entries.firstOrNull { it.key == key }
        }
    }

    /**
     * One attempt, as much as the caller could observe about it.
     *
     * [certificateOffered] is the highest-value field: whether a client certificate was presented is
     * what separates "the app never sent a certificate" from "the proxy refused the one it got". It
     * is recorded wherever the classifier observed it and stays unset where nothing said. The stored
     * key keeps its old name, because lines on phones already carry it.
     *
     * On an entry with no [collectionId] (a run line) the counts are the run's totals.
     */
    data class Entry(
        val at: Instant?,
        val level: Level,
        val kind: Kind,
        /** The AccountManager account name, which is the Account's label; null when unreadable. */
        val account: String?,
        val summary: String,
        val collectionId: String? = null,
        val displayName: String? = null,
        val authority: String? = null,
        val errorClass: ErrorClass? = null,
        val httpStatus: Int? = null,
        val method: String? = null,
        val certificateOffered: Boolean? = null,
        val written: Int? = null,
        val deleted: Int? = null,
        /** Resources this run sent to the server, and edits it could not send. */
        val uploaded: Int? = null,
        val pending: Int? = null,
        val unchanged: Boolean? = null,
        val firstBodyLine: String? = null,
        val davCondition: String? = null,
        /** The failure's shape, see [logCause]. Null when the class said all there was. */
        val cause: String? = null,
        /** The run this line belongs to; every line of one run carries the same id. */
        val runId: String? = null,
        /** A discovery walk's steps, one sentence each, under the outcome in [summary]. */
        val steps: List<String> = emptyList(),
        /** How many identical runs this block stands for; null means one. */
        val repeats: Int? = null,
        /** When the first of those identical runs happened. */
        val firstAt: Instant? = null,
        val end: Ending? = null,
        /** Selected Collections a run that stopped early never reached. */
        val skipped: Int? = null,
        /** Edits kept on the phone, by why. */
        val held: Map<HeldReason, Int> = emptyMap(),
        /** Edits undone, with the server's version put back. */
        val undone: Int? = null,
        /** Server copies not applied because the row holds an unsent edit. */
        val heldBack: Int? = null,
        /** Bodies the server sent that could not be read. */
        val unreadable: Int? = null,
        /** Where a redirect pointed, as [app.davkeep.net.loggableUrl] shows it. */
        val location: String? = null,
    )

    /**
     * One run, or one Collection's part of it, without writing it.
     *
     * A run is one of these per Collection plus one of its own, so a reader never has to
     * reconstruct the run from its parts. The caller hands them all to [appendAll] together, because
     * writing here is a rewrite of the file rather than an append to it.
     */
    fun entry(
        account: String,
        collectionId: String?,
        summary: String,
        errorClass: ErrorClass?,
        httpStatus: Int?,
        method: String?,
        level: Level,
        authority: String? = null,
        displayName: String? = null,
        certificateOffered: Boolean? = null,
        written: Int? = null,
        deleted: Int? = null,
        uploaded: Int? = null,
        pending: Int? = null,
        unchanged: Boolean? = null,
        firstBodyLine: String? = null,
        davCondition: String? = null,
        cause: String? = null,
        end: Ending? = null,
        skipped: Int? = null,
        held: Map<HeldReason, Int> = emptyMap(),
        undone: Int? = null,
        heldBack: Int? = null,
        unreadable: Int? = null,
        location: String? = null,
    ): Entry = Entry(
        at = Instant.now(),
        level = level,
        kind = Kind.SYNC,
        account = account,
        summary = summary,
        collectionId = collectionId,
        displayName = displayName,
        authority = authority,
        errorClass = errorClass,
        httpStatus = httpStatus,
        method = method,
        certificateOffered = certificateOffered,
        written = written,
        deleted = deleted,
        uploaded = uploaded,
        pending = pending,
        unchanged = unchanged,
        firstBodyLine = firstBodyLine,
        davCondition = davCondition,
        cause = cause,
        end = end,
        skipped = skipped,
        held = held,
        undone = undone,
        heldBack = heldBack,
        unreadable = unreadable,
        location = location,
    )

    /**
     * Writes one entry, for a caller that has exactly one.
     *
     * A run wants [appendAll]: this is a rewrite of the whole file per call.
     */
    fun append(
        account: String,
        collectionId: String?,
        summary: String,
        errorClass: ErrorClass?,
        httpStatus: Int?,
        method: String?,
        level: Level,
        authority: String? = null,
        displayName: String? = null,
        certificateOffered: Boolean? = null,
        written: Int? = null,
        deleted: Int? = null,
        unchanged: Boolean? = null,
        firstBodyLine: String? = null,
        davCondition: String? = null,
        cause: String? = null,
    ) {
        appendAll(
            listOf(
                entry(
                    account = account,
                    collectionId = collectionId,
                    summary = summary,
                    errorClass = errorClass,
                    httpStatus = httpStatus,
                    method = method,
                    level = level,
                    authority = authority,
                    displayName = displayName,
                    certificateOffered = certificateOffered,
                    written = written,
                    deleted = deleted,
                    unchanged = unchanged,
                    firstBodyLine = firstBodyLine,
                    davCondition = davCondition,
                    cause = cause,
                ),
            ),
        )
    }

    /**
     * Writes a run's entries in one pass, as one block.
     *
     * Every entry gets the same time and [runId], which is what lets the screen show the run as one
     * row: entries stamped one by one used to straddle a second and come apart.
     */
    fun appendAll(entries: List<Entry>, runId: String? = null) {
        if (entries.isEmpty()) return
        val at = Instant.now()
        write(entries.map { LogLines.encode(it.copy(at = at, runId = runId ?: it.runId)) })
    }

    /**
     * One discovery walk, as one entry: [outcome] is what the walk came to, and [steps] are its
     * requests in order, one sentence each.
     *
     * Discovery is the one thing in the app whose answer is a sequence, so the steps travel with the
     * outcome rather than as entries of their own: four lines per walk every fifteen minutes is how
     * the log used to fill with the same redirect. The steps are the walk's own sentences, with every
     * address already cut to scheme, host and path; header values and passwords are added by the
     * HTTP layer and never appear in them.
     *
     * A walk with a [runId] is part of that run and is written without folding: the run's own lines,
     * written next, fold the run as a whole with the walk in it ([LogLines.fold]). A walk on its own
     * folds by itself.
     */
    fun appendDiscovery(
        account: String,
        level: Level,
        outcome: String,
        steps: List<String>,
        runId: String? = null,
        cause: String? = null,
    ) {
        write(
            fold = runId == null,
            lines = listOf(
                LogLines.encode(
                    Entry(
                        at = Instant.now(),
                        level = level,
                        kind = Kind.DISCOVERY,
                        account = account,
                        summary = outcome,
                        runId = runId,
                        steps = steps,
                        cause = cause,
                    ),
                ),
            ),
        )
    }

    /**
     * The shape callers used before a walk had an outcome sentence: a single note is the outcome,
     * and several are steps under the last of them.
     *
     * Kept so a caller can move to the outcome form on its own schedule; it writes one entry either
     * way.
     */
    fun appendDiscovery(account: String, level: Level, notes: List<String>) {
        if (notes.isEmpty()) return
        appendDiscovery(
            account = account,
            level = level,
            outcome = notes.last(),
            steps = if (notes.size == 1) emptyList() else notes,
        )
    }

    fun read(): List<Entry> = synchronized(LOCK) {
        if (!file.exists()) emptyList() else file.readLines().mapNotNull { LogLines.decode(it) }
    }

    fun clear() {
        synchronized(LOCK) { file.delete() }
    }

    /**
     * Removing an Account removes its artifacts; the entries of the others stay.
     *
     * Lines are matched by the account they name and written back as they came, so an entry this
     * build cannot read survives it: an unknown format is no reason to delete someone's log.
     */
    fun forget(account: String) {
        synchronized(LOCK) {
            if (!file.exists()) return
            val kept = file.readLines().filterNot { LogLines.decode(it)?.account == account }
            replaceFile(kept)
        }
    }

    /** [fold] false writes [lines] as they are: a walk with a run id folds with its run, later. */
    private fun write(lines: List<String>, fold: Boolean = true) {
        if (lines.isEmpty()) return
        synchronized(LOCK) {
            val previous = if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()
            val next = if (fold) LogLines.fold(previous, lines) else previous + lines
            replaceFile(next.takeLast(MAX_ENTRIES))
        }
    }

    /**
     * The new contents go to a file beside the log and then take its place in one move, so a process
     * killed mid-write leaves the old log or the new one, never half of either.
     */
    private fun replaceFile(lines: List<String>) {
        val temporary = File(file.parentFile, file.name + TEMPORARY_SUFFIX)
        temporary.writeText(lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n"))
        val moved = try {
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (e: IOException) {
            false
        } catch (e: UnsupportedOperationException) {
            false
        }
        if (!moved && !temporary.renameTo(file)) {
            // The rename refused as well: write in place rather than lose the run.
            file.writeText(temporary.readText())
            temporary.delete()
        }
    }

    private companion object {
        const val FILE_NAME = "sync-log.txt"
        const val TEMPORARY_SUFFIX = ".tmp"
        const val MAX_ENTRIES = 200

        val LOCK = Any()
    }
}

/**
 * The line format, and the fold, with no file in sight: what is pinned by tests is what a line means
 * and how two runs become one block.
 */
internal object LogLines {

    /** §5 shows the first body line verbatim; a body is not always one line long. */
    private const val MAX_BODY_LINE = 200

    /** A cause chain is several class names deep, and the innermost is the one worth reading. */
    private const val MAX_CAUSE_CHARS = 400

    private const val VERSION = "v2"
    private const val TAB = '\t'
    private const val SEPARATOR = "  "
    private const val LEGACY_FIELDS = 7
    private const val DASH = "-"
    private const val ELLIPSIS = "…"
    private const val STEP_SEPARATOR = "\n"

    private const val KEY_AT = "at"
    private const val KEY_LEVEL = "level"
    private const val KEY_KIND = "kind"
    private const val KEY_ACCOUNT = "account"
    private const val KEY_COLLECTION = "collection"
    private const val KEY_NAME = "name"
    private const val KEY_AUTHORITY = "authority"
    private const val KEY_CLASS = "class"
    private const val KEY_STATUS = "status"
    private const val KEY_METHOD = "method"
    private const val KEY_CERTIFICATE = "certificate"
    private const val KEY_WRITTEN = "written"
    private const val KEY_DELETED = "deleted"
    private const val KEY_UPLOADED = "uploaded"
    private const val KEY_PENDING = "pending"
    private const val KEY_UNCHANGED = "unchanged"
    private const val KEY_BODY = "body"
    private const val KEY_CONDITION = "condition"
    private const val KEY_CAUSE = "cause"
    private const val KEY_RUN = "run"
    private const val KEY_STEPS = "steps"
    private const val KEY_REPEATS = "repeats"
    private const val KEY_FIRST = "first"
    private const val KEY_END = "end"
    private const val KEY_SKIPPED = "skipped"
    private const val KEY_HELD = "held"
    private const val KEY_UNDONE = "undone"
    private const val KEY_HELD_BACK = "heldback"
    private const val KEY_UNREADABLE = "unreadable"
    private const val KEY_LOCATION = "location"
    private const val KEY_SUMMARY = "summary"

    fun encode(entry: SyncLog.Entry): String = buildString {
        append(VERSION)
        for ((key, value) in fieldsOf(entry)) {
            if (value == null) continue
            append(TAB).append(key).append('=').append(escape(value))
        }
    }

    /** A run entry and a Collection entry differ only in which of these are set. */
    private fun fieldsOf(entry: SyncLog.Entry): List<Pair<String, String?>> = listOf(
        KEY_AT to entry.at?.toString(),
        KEY_LEVEL to entry.level.name,
        KEY_KIND to entry.kind.name,
        KEY_ACCOUNT to entry.account,
        KEY_RUN to entry.runId,
        KEY_COLLECTION to entry.collectionId,
        KEY_NAME to entry.displayName,
        KEY_AUTHORITY to entry.authority,
        KEY_END to entry.end?.key,
        KEY_CLASS to entry.errorClass?.name,
        KEY_STATUS to entry.httpStatus?.toString(),
        KEY_METHOD to entry.method,
        KEY_CERTIFICATE to entry.certificateOffered?.let { yesNo(it) },
        KEY_WRITTEN to entry.written?.toString(),
        KEY_DELETED to entry.deleted?.toString(),
        // Written only when a run had something to send, so a read-only Collection's line is
        // unchanged from the build before uploads existed.
        KEY_UPLOADED to entry.uploaded?.takeIf { it > 0 || (entry.pending ?: 0) > 0 }?.toString(),
        KEY_PENDING to entry.pending?.takeIf { it > 0 }?.toString(),
        KEY_SKIPPED to entry.skipped?.takeIf { it > 0 }?.toString(),
        KEY_HELD to encodeHeld(entry.held),
        KEY_UNDONE to entry.undone?.takeIf { it > 0 }?.toString(),
        KEY_HELD_BACK to entry.heldBack?.takeIf { it > 0 }?.toString(),
        KEY_UNREADABLE to entry.unreadable?.takeIf { it > 0 }?.toString(),
        KEY_UNCHANGED to entry.unchanged?.let { yesNo(it) },
        KEY_REPEATS to entry.repeats?.takeIf { it > 1 }?.toString(),
        KEY_FIRST to entry.firstAt?.toString(),
        // The one value that comes from the server, and the only one long enough to matter.
        KEY_BODY to entry.firstBodyLine?.let { clip(scrubUrls(it), MAX_BODY_LINE) },
        KEY_CONDITION to entry.davCondition,
        KEY_LOCATION to entry.location?.let { scrubUrls(it) },
        KEY_CAUSE to entry.cause?.let { clip(redactCause(it), MAX_CAUSE_CHARS) },
        KEY_STEPS to entry.steps
            .takeIf { it.isNotEmpty() }
            ?.joinToString(STEP_SEPARATOR) { scrubUrls(it.replace('\n', ' ')) },
        KEY_SUMMARY to scrubUrls(entry.summary),
    )

    fun decode(line: String): SyncLog.Entry? {
        val text = line.removeSuffix("\r")
        if (text.isBlank()) return null
        if (!text.startsWith(VERSION + TAB)) return legacy(text) ?: unparsed(text)

        val fields = HashMap<String, String>(32)
        for (field in text.substring(VERSION.length + 1).split(TAB)) {
            val separator = field.indexOf('=')
            // A field without a key is not one this format wrote; skipping it keeps the rest usable.
            if (separator > 0) fields[field.substring(0, separator)] = unescape(field.substring(separator + 1))
        }
        val summary = fields[KEY_SUMMARY] ?: return unparsed(text)
        return SyncLog.Entry(
            at = fields[KEY_AT]?.let { instantOrNull(it) },
            // An unknown level was written by a later build; INFO is the reading that invents least.
            level = fields[KEY_LEVEL]?.let { name -> SyncLog.Level.entries.firstOrNull { it.name == name } }
                ?: SyncLog.Level.INFO,
            kind = fields[KEY_KIND]?.let { name -> SyncLog.Kind.entries.firstOrNull { it.name == name } }
                ?: SyncLog.Kind.SYNC,
            account = fields[KEY_ACCOUNT],
            // Addresses are cut on the way out as well, so a line an older build wrote with a signed
            // login query in it is shown and shared without one.
            summary = scrubUrls(summary),
            collectionId = fields[KEY_COLLECTION],
            displayName = fields[KEY_NAME],
            authority = fields[KEY_AUTHORITY],
            errorClass = fields[KEY_CLASS]?.let { name -> ErrorClass.entries.firstOrNull { it.name == name } },
            httpStatus = fields[KEY_STATUS]?.toIntOrNull(),
            method = fields[KEY_METHOD],
            certificateOffered = fields[KEY_CERTIFICATE]?.let { yesNoOrNull(it) },
            written = fields[KEY_WRITTEN]?.toIntOrNull(),
            deleted = fields[KEY_DELETED]?.toIntOrNull(),
            uploaded = fields[KEY_UPLOADED]?.toIntOrNull(),
            pending = fields[KEY_PENDING]?.toIntOrNull(),
            unchanged = fields[KEY_UNCHANGED]?.let { yesNoOrNull(it) },
            firstBodyLine = fields[KEY_BODY]?.let { scrubUrls(it) },
            davCondition = fields[KEY_CONDITION],
            // Rebuilt from its shape rather than only scrubbed: a build before 0.8.0 wrote every
            // exception's message, and a library's message can quote the Header value it refused.
            cause = fields[KEY_CAUSE]?.let { redactCause(it) },
            runId = fields[KEY_RUN]?.takeIf { it.isNotEmpty() },
            steps = fields[KEY_STEPS]
                ?.split(STEP_SEPARATOR)
                ?.filter { it.isNotBlank() }
                ?.map { scrubUrls(it) }
                .orEmpty(),
            repeats = fields[KEY_REPEATS]?.toIntOrNull()?.takeIf { it > 1 },
            firstAt = fields[KEY_FIRST]?.let { instantOrNull(it) },
            end = fields[KEY_END]?.let { SyncLog.Ending.of(it) },
            skipped = fields[KEY_SKIPPED]?.toIntOrNull(),
            held = decodeHeld(fields[KEY_HELD]),
            undone = fields[KEY_UNDONE]?.toIntOrNull(),
            heldBack = fields[KEY_HELD_BACK]?.toIntOrNull(),
            unreadable = fields[KEY_UNREADABLE]?.toIntOrNull(),
            location = fields[KEY_LOCATION]?.let { scrubUrls(it) },
        )
    }

    /**
     * The newest run of [previous] for the same Account, authority and kind as [block], replaced by
     * [block]'s run counted once more, when the two say the same thing; otherwise [block] appended.
     *
     * A run folds whole. The lines [previous] already holds under [block]'s run id and Account (the
     * daily walk, which is written before the run's own lines) are part of it, and the previous run
     * is every line that carries its id. Folding the walk and the run apart moved a walk that said
     * the same under a newer run that did not, and took the steps away from the run they explained;
     * the other way round, it left a walk on its own as a row of its own. A run with a walk and one
     * without say different things, so they stay two rows.
     *
     * "The same thing" is [blockFingerprint]: everything a reader would compare, without the time,
     * the run id, counts that are zero and the line numbers of a stack frame. The folded run keeps
     * the time of the first repeat and takes the newest times, so it sorts where the newest run is.
     */
    fun fold(previous: List<String>, block: List<String>): List<String> {
        val fresh = block.mapNotNull { decode(it) }.filter { it.kind != SyncLog.Kind.UNPARSED }
        if (fresh.size != block.size || fresh.isEmpty()) return previous + block
        val head = fresh.first()
        val account = head.account

        val decoded = previous.map { decode(it) }
        fun readable(index: Int): SyncLog.Entry? = decoded[index]?.takeIf { it.kind != SyncLog.Kind.UNPARSED }
        fun inRun(index: Int, runId: String): Boolean =
            readable(index)?.let { it.runId == runId && it.account == account } == true

        val runId = head.runId
        val earlier: Set<Int> = if (runId == null) emptySet() else decoded.indices.filterTo(HashSet()) { inRun(it, runId) }

        val anchor = decoded.indices.lastOrNull { index ->
            index !in earlier && readable(index)?.let {
                it.account == account && it.authority == head.authority && it.kind == head.kind
            } == true
        } ?: return previous + block
        val anchorRun = decoded[anchor]?.runId
        val old: Set<Int> = if (anchorRun != null) {
            decoded.indices.filterTo(HashSet()) { inRun(it, anchorRun) }
        } else {
            blockSpans(decoded).first { anchor in it }.toSet()
        }

        val oldEntries = old.sorted().map { decoded[it]!! }
        val own = earlier.sorted().map { decoded[it]!! } + fresh
        if (blockFingerprint(oldEntries) != blockFingerprint(own)) return previous + block

        val repeats = (oldEntries.firstNotNullOfOrNull { it.repeats } ?: 1) + 1
        val first = oldEntries.firstNotNullOfOrNull { it.firstAt } ?: oldEntries.mapNotNull { it.at }.minOrNull()
        val rewritten = own.map { encode(it.copy(repeats = repeats, firstAt = first)) }
        return previous.filterIndexed { index, _ -> index !in old && index !in earlier } + rewritten
    }

    /**
     * The format this one replaced: timestamp, account, Collection id, error class, status, method
     * and summary, two spaces apart, with `-` for anything unset.
     *
     * Its level is derived the way that build's viewer showed it (an error class that is not the
     * informational one is a failure), and the fields it never had stay unset rather than being
     * filled with a guess.
     */
    private fun legacy(line: String): SyncLog.Entry? {
        val fields = line.split(SEPARATOR)
        if (fields.size < LEGACY_FIELDS) return null
        val errorClass = fields[3].takeIf { it != DASH }?.let { name -> ErrorClass.entries.firstOrNull { it.name == name } }
        return SyncLog.Entry(
            at = instantOrNull(fields[0]),
            level = when {
                errorClass == null || errorClass == ErrorClass.ORIGIN_REFUSED_INFO -> SyncLog.Level.INFO
                else -> SyncLog.Level.ERROR
            },
            kind = SyncLog.Kind.SYNC,
            account = fields[1].takeIf { it != DASH },
            summary = scrubUrls(fields.drop(LEGACY_FIELDS - 1).joinToString(SEPARATOR)),
            collectionId = fields[2].takeIf { it != DASH },
            errorClass = errorClass,
            httpStatus = fields[4].takeIf { it != DASH }?.toIntOrNull(),
            method = fields[5].takeIf { it != DASH },
        )
    }

    /** A line nobody can read is still a line the user wrote a sync to produce. */
    private fun unparsed(line: String) = SyncLog.Entry(
        at = null,
        level = SyncLog.Level.WARN,
        kind = SyncLog.Kind.UNPARSED,
        account = null,
        summary = scrubUrls(line),
    )

    /** `REASON:N,REASON:N`, in the enum's order, so equal maps are equal text. */
    private fun encodeHeld(held: Map<HeldReason, Int>): String? = HeldReason.entries
        .mapNotNull { reason -> held[reason]?.takeIf { it > 0 }?.let { "${reason.name}:$it" } }
        .takeIf { it.isNotEmpty() }
        ?.joinToString(",")

    /** A reason this build does not know was written by a later one, and is left out. */
    private fun decodeHeld(raw: String?): Map<HeldReason, Int> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val held = LinkedHashMap<HeldReason, Int>()
        for (part in raw.split(',')) {
            val reason = HeldReason.entries.firstOrNull { it.name == part.substringBefore(':') } ?: continue
            val count = part.substringAfter(':', "").toIntOrNull()?.takeIf { it > 0 } ?: continue
            held[reason] = count
        }
        return held
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun unescape(value: String): String {
        if ('\\' !in value) return value
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val character = value[index]
            if (character != '\\' || index + 1 == value.length) {
                out.append(character)
                index++
                continue
            }
            index++
            out.append(
                when (value[index]) {
                    't' -> '\t'
                    'n' -> '\n'
                    'r' -> '\r'
                    else -> value[index]
                },
            )
            index++
        }
        return out.toString()
    }

    private fun yesNo(value: Boolean): String = if (value) "yes" else "no"

    private fun yesNoOrNull(value: String): Boolean? = when (value) {
        "yes" -> true
        "no" -> false
        else -> null
    }

    private fun instantOrNull(value: String): Instant? = try {
        Instant.parse(value)
    } catch (e: java.time.format.DateTimeParseException) {
        null
    }

    private fun clip(text: String, max: Int): String = if (text.length <= max) text else text.take(max) + ELLIPSIS
}

/**
 * The lines of one run, in the order they were written, read as one block.
 *
 * Lines that carry a run id belong to the run that wrote them. Older lines have none, and are held
 * together by what one write gave them: the same Account, authority and kind, and the same second.
 * A line nobody can read is a block of its own.
 */
internal fun blockSpans(entries: List<SyncLog.Entry?>): List<IntRange> {
    val spans = ArrayList<IntRange>()
    var start = 0
    var key: String? = null
    entries.forEachIndexed { index, entry ->
        val next = blockKey(entry, index)
        if (index > 0 && next != key) {
            spans += start until index
            start = index
        }
        key = next
    }
    if (entries.isNotEmpty()) spans += start until entries.size
    return spans
}

private fun blockKey(entry: SyncLog.Entry?, index: Int): String = when {
    entry == null || entry.kind == SyncLog.Kind.UNPARSED -> "line:$index"
    entry.runId != null -> "run:${entry.runId}|${entry.account}|${entry.authority}|${entry.kind}"
    else -> "at:${entry.account}|${entry.authority}|${entry.kind}|${entry.at?.epochSecond}"
}

/**
 * The entries as runs, oldest first like the file.
 *
 * A run id gathers every line that carries it, wherever it sits: the daily walk writes its entry
 * before the run's own lines, and another authority's run may be written in between. Lines without
 * one are grouped the way [blockSpans] reads a write. A run sits where its newest line is.
 */
internal fun groupRuns(entries: List<SyncLog.Entry>): List<LogRun> {
    val members = LinkedHashMap<String, MutableList<SyncLog.Entry>>()
    val newest = HashMap<String, Int>()
    var sequence = 0
    var previous: String? = null
    entries.forEachIndexed { index, entry ->
        val group = if (entry.runId != null && entry.kind != SyncLog.Kind.UNPARSED) {
            previous = null
            "run:${entry.runId}|${entry.account}"
        } else {
            val key = blockKey(entry, index)
            if (key != previous) sequence++
            previous = key
            "block:$sequence"
        }
        members.getOrPut(group) { ArrayList() } += entry
        newest[group] = index
    }
    return members.entries.sortedBy { newest[it.key] }.map { LogRun(it.value) }
}

/**
 * One run as the screen and Share show it: its run line, its Collections' lines, or a discovery
 * walk, with what a reader asks of the whole first.
 */
internal data class LogRun(val entries: List<SyncLog.Entry>) {

    init {
        require(entries.isNotEmpty()) { "a run has at least one line" }
    }

    /** A sync run that walked discovery on the way is a sync run; a walk on its own is discovery. */
    val kind: SyncLog.Kind
        get() = if (entries.any { it.kind == SyncLog.Kind.SYNC }) SyncLog.Kind.SYNC else entries.first().kind

    val account: String? get() = entries.first().account
    val authority: String? get() = entries.firstNotNullOfOrNull { it.authority }

    /** The line with the run's own verdict; a discovery walk or an older run may have none. */
    val runLine: SyncLog.Entry? get() = entries.lastOrNull { it.kind == SyncLog.Kind.SYNC && it.collectionId == null }

    val collections: List<SyncLog.Entry> get() = entries.filter { it.collectionId != null }

    val discoveries: List<SyncLog.Entry> get() = entries.filter { it.kind == SyncLog.Kind.DISCOVERY }

    /** The newest time in the block, which is the time of the newest repeat. */
    val at: Instant? get() = entries.mapNotNull { it.at }.maxOrNull()

    /** The worst level of any line. */
    val level: SyncLog.Level get() = entries.maxOf { it.level }

    /**
     * The sync lines' count when there are any. A run folds whole, its walk with it, so the two
     * agree; a walk on its own folds on its own.
     */
    val repeats: Int get() = ownLines.firstNotNullOfOrNull { it.repeats } ?: 1
    val firstAt: Instant? get() = ownLines.firstNotNullOfOrNull { it.firstAt }
    val end: SyncLog.Ending? get() = entries.firstNotNullOfOrNull { it.end }

    /** True when the run ended on a failure, which is why such a row opens on its own. */
    val failed: Boolean get() = level == SyncLog.Level.ERROR && end != SyncLog.Ending.CANCELLED

    /**
     * The one sentence a collapsed row shows: the worst thing the run has to say, from the worst
     * Collection that failed or has something to notice first, then the run line, then a walk. A
     * Collection's words beat the run line's at the same level, because they name the cause rather
     * than the count: a run that only undid an edit has a run line that says what it wrote, and
     * "Synced." under "Needs attention" would hide the reason.
     */
    val headline: String
        get() = headlineEntry.summary

    private val headlineEntry: SyncLog.Entry
        get() = (
            listOfNotNull(collections.maxByOrNull { it.level }?.takeIf { it.level >= SyncLog.Level.WARN }, runLine) +
                discoveries + entries.first()
            ).maxBy { it.level }

    private val ownLines: List<SyncLog.Entry>
        get() = entries.filter { it.kind == kind }

    /**
     * What the run line says beyond [headline], such as the Collections a stopped run never reached
     * or how many failed. Empty when it says nothing more.
     */
    val runRemark: String
        get() {
            val line = runLine ?: return ""
            val own = line.summary
            val headline = headline
            // Every Collection failed and the run reached them all: each one's own sentence already
            // says it failed, so "All 3 Collections failed." would only say it again.
            if (collections.isNotEmpty() && collections.all { it.level == SyncLog.Level.ERROR } &&
                (line.skipped ?: 0) == 0 && line.end != SyncLog.Ending.STOPPED_EARLY
            ) {
                return ""
            }
            return when {
                own == headline -> ""
                own.startsWith(headline) -> own.removePrefix(headline).trim()
                else -> own
            }
        }

    /** What keeps a row's open or closed state across a re-filter: the run, not its position. */
    val key: String
        get() = entries.first().runId?.let { "run:$it|$account|$authority|$kind" }
            ?: "at:$account|$authority|$kind|${at?.toEpochMilli()}|${entries.first().summary.hashCode()}"
}

/**
 * What two runs must share to be one block: who and what ran, and for each line what a reader would
 * compare. Times, run ids, counts that are zero and the line numbers in a stack frame are left out,
 * because two runs that differ only there failed the same way.
 */
internal fun blockFingerprint(entries: List<SyncLog.Entry>): String = buildString {
    val head = entries.firstOrNull() ?: return@buildString
    append(head.account).append('|').append(head.authority).append('|').append(head.kind)
    for (entry in entries) {
        append('\u0001')
        listOf(
            entry.level.name,
            entry.collectionId,
            entry.summary,
            entry.steps.joinToString("\n"),
            entry.errorClass?.name,
            entry.httpStatus?.toString(),
            entry.method,
            entry.davCondition,
            entry.firstBodyLine,
            entry.location,
            entry.certificateOffered?.toString(),
            causeShape(entry.cause),
            entry.end?.key,
            entry.unchanged?.toString(),
            nonZero(entry.written),
            nonZero(entry.deleted),
            nonZero(entry.uploaded),
            nonZero(entry.pending),
            nonZero(entry.skipped),
            nonZero(entry.undone),
            nonZero(entry.heldBack),
            nonZero(entry.unreadable),
            entry.held.filterValues { it > 0 }.entries.sortedBy { it.key.ordinal }.joinToString(",") { "${it.key}:${it.value}" },
        ).forEach { append(it.orEmpty()).append('\u0002') }
    }
}

private fun nonZero(count: Int?): String? = count?.takeIf { it != 0 }?.toString()

private val FRAME = Regex(""" at ([\w$.]+):\d+$""")

/** The class names in a [logCause] string, and the frame's class without its line number. */
internal fun causeShape(cause: String?): String? {
    if (cause == null) return null
    val frame = FRAME.find(cause)
    val chain = if (frame == null) cause else cause.substring(0, frame.range.first)
    val classes = splitCauseChain(chain).map { it.substringBefore(':').trim() }
    return (classes + listOfNotNull(frame?.groupValues?.get(1))).joinToString(",")
}

/** A cause chain's parts, joined by this build's [CAUSE_LINK] or by the arrow older builds used. */
private fun splitCauseChain(chain: String): List<String> = chain.split(CAUSE_LINK, LEGACY_CAUSE_LINK)

/** What a class name in a cause chain looks like; anything else is a fragment of a message. */
private val CAUSE_CLASS = Regex("""[A-Z][A-Za-z0-9_$]*""")

/**
 * A stored cause, rebuilt from its shape the way [logCause] writes one: each class name, a message
 * only for the classes in [MESSAGE_KEPT], and the app frame.
 *
 * A build before 0.8.0 appended every exception's message, and OkHttp's refusal of a Header value
 * quotes the value ("Unexpected char 0xa0 at 3 in X-Token value: ..."). Scrubbing addresses alone
 * left those secrets on the screen, in search and in Share. A part that does not start with a class
 * name is a piece of a message that happened to contain the separator, and is dropped.
 */
internal fun redactCause(cause: String): String {
    val frame = FRAME.find(cause)
    val chain = if (frame == null) cause else cause.substring(0, frame.range.first)
    val parts = splitCauseChain(chain).mapNotNull { part ->
        val name = part.substringBefore(':').trim()
        if (!CAUSE_CLASS.matches(name)) return@mapNotNull null
        val message = part.substringAfter(':', "").trim()
        if (name in MESSAGE_KEPT && message.isNotEmpty()) {
            "$name: ${scrubUrls(message).take(MAX_CAUSE_MESSAGE)}"
        } else {
            name
        }
    }
    val text = parts.joinToString(CAUSE_LINK)
    return if (frame == null) text else "$text${frame.value}"
}

/** How deep a cause chain is worth reading before it stops saying anything new. */
private const val MAX_CAUSE_DEPTH = 5

/** What joins the classes of a chain, outermost first: words, so the line reads as one. */
private const val CAUSE_LINK = ", caused by "

/** What builds before 0.8.0 joined them with, still read in lines they wrote. */
private const val LEGACY_CAUSE_LINK = " <- "

/** A kept message is a host or a parser position; past this it is something else. */
private const val MAX_CAUSE_MESSAGE = 120

/**
 * This app's own classes, which is what a stack frame is looked for by: a frame inside a library
 * says which library was running, not which call the app made.
 */
private const val APP_PACKAGE = "app.davkeep"

/**
 * The exceptions whose message is worth a line and cannot carry a secret: a host name, an address,
 * a timeout, a TLS or certificate-path verdict, or a parser's position.
 */
private val MESSAGE_KEPT = setOf(
    "UnknownHostException",
    "ConnectException",
    "NoRouteToHostException",
    "SocketTimeoutException",
    "SSLHandshakeException",
    "SSLPeerUnverifiedException",
    "CertPathValidatorException",
    "XmlPullParserException",
    "EOFException",
    // Its message is this app's own: the Header's name and a position, never the value.
    "IllegalHeaderValueException",
    // Its message is this app's own: the part of the name before the bad character, and a position.
    "IllegalHeaderNameException",
    // Its message is this app's own and names the host alone, never the path or the query.
    "CrossOriginRequestRefused",
)

/**
 * A thrown failure in the log's own words: the exception classes from the outside in, and the frame
 * in this app where the innermost was thrown.
 *
 * The chain is the point, not the outermost class. What class a failure gets is decided by reading
 * that chain ([app.davkeep.sync.ErrorMapping] tells a body that could not be parsed from a
 * connection that went away by which exceptions are in it), so an entry that recorded the outer
 * class alone left those two looking identical.
 *
 * Messages are left out, except for the classes in [MESSAGE_KEPT]. Any other message is free text
 * from a library, and a library's message can quote the value it choked on: OkHttp names the
 * header *value* it refused, and a cancelled call repeats the message of whatever cancelled it.
 * A class name and a frame cannot carry a secret, and they are what makes the line actionable.
 *
 * Null when there is no cause, so the field is absent rather than empty on the entries that have
 * nothing to add.
 */
internal fun logCause(cause: Throwable?): String? {
    if (cause == null) return null
    var deepest: Throwable? = null
    val text = buildString {
        var level: Throwable? = cause
        var depth = 0
        while (level != null && depth < MAX_CAUSE_DEPTH) {
            if (depth > 0) append(CAUSE_LINK)
            val name = level.javaClass.simpleName.ifEmpty { level.javaClass.name.substringAfterLast('.') }
            append(name)
            if (name in MESSAGE_KEPT) {
                val message = level.message?.trim()?.replace('\n', ' ')
                if (!message.isNullOrEmpty()) {
                    append(": ").append(scrubUrls(message).take(MAX_CAUSE_MESSAGE))
                }
            }
            deepest = level
            val next = level.cause
            level = if (next === level) null else next
            depth++
        }
    }
    // Where it happened, for the failures that were not supposed to happen at all. An exception this
    // code did not anticipate is a bug in the app, and the frame is what turns "could not be
    // understood" into a line someone can act on.
    val origin = deepest?.stackTrace?.firstOrNull { it.className.startsWith(APP_PACKAGE) }
    return (if (origin == null) text else "$text at ${origin.className.substringAfterLast('.')}:${origin.lineNumber}")
        .ifEmpty { null }
}
