package app.davkeep.ui

import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import app.davkeep.core.CollectionType
import app.davkeep.core.DavAccount
import app.davkeep.core.DavCollection
import app.davkeep.core.DavHttpClientFactory
import app.davkeep.core.ErrorClass
import app.davkeep.core.SyncError
import app.davkeep.core.SyncErrorClassifier
import app.davkeep.error.certificateUnavailable
import app.davkeep.error.isProxyLoginLocation
import app.davkeep.error.malformedResponse
import app.davkeep.net.ClientCertificateUnavailableException
import app.davkeep.net.CrossOriginRequestRefused
import app.davkeep.net.loggableUrl

/**
 * What one attempt at discovery produced.
 *
 * [completed] distinguishes "the server has no Collections" from "nothing was learned about the
 * server": only a completed walk may be merged. [retiresMissing] is the stricter half of that: a
 * walk can complete with a step that failed along the way (a `503` on one well-known path, a `500`
 * on a principal), and such a walk did not see everything, so it may add what it found but must not
 * retire what it did not see.
 *
 * [notes] are the steps, one sentence each; [summary] is the one sentence the walk came to; and
 * [stopClass] is the class that ended the walk early, when one did.
 */
internal data class DiscoveryOutcome(
    val completed: Boolean,
    val collections: List<DavCollection>,
    val notes: List<String>,
    val retiresMissing: Boolean = completed,
    val summary: String = "",
    val stopClass: ErrorClass? = null,
) {
    /**
     * The level a walk is logged at, the same whoever started it: information only for a walk that
     * ran to the end, saw the whole server and found something. A walk with a failed step says so in
     * its own sentence, and logging it as information would hide it from the Problems filter.
     */
    val logLevel: SyncLog.Level
        get() = if (completed && retiresMissing && collections.isNotEmpty()) SyncLog.Level.INFO else SyncLog.Level.WARN
}

/**
 * The one request §8's walk makes, as a function.
 *
 * The walk's decisions (which fallback it took, and whether what it calls a completed enumeration
 * actually ran to the end) are the part that can mark a live Collection unavailable, so they are
 * exercised against canned responses rather than only against a server.
 */
internal fun interface DiscoveryProbe {
    fun propfind(url: String, depth: Int, body: String, label: String): DavAttempt
}

/**
 * §8's discovery: a user-supplied base URL resolved to a set of Collections, falling back rather
 * than failing, because one server's way of publishing itself must not end the walk.
 *
 * `.well-known/carddav` and `.well-known/caldav`, then `current-user-principal`, then the home sets
 * and a `Depth: 1` enumeration of each; and when none of that resolves, the base URL itself read as
 * a Collection. Every attempt is recorded in [DiscoveryOutcome.notes] as a sentence: what was asked,
 * where it was sent, where a redirect carried it and what came back. Every address in a note is cut
 * to scheme, host and path, because a proxy's login redirect carries a signed token in its query.
 *
 * Some answers end the walk at once, because every later step would meet them too: the proxy
 * sending the request to its sign-in page, a client certificate or Credentials the phone cannot
 * use, and a server that cannot be reached. Asking four more times only repeats the answer, and
 * against a proxy, repeated rejected requests are how a service token gets rate-limited.
 *
 * Blocking, like the rest of the app's network: callers run it off the main thread.
 */
internal object CollectionDiscovery {

    private val WELL_KNOWN_PATHS = listOf("carddav", "caldav")

    /** What a principal request answered without, in the words of a step's sentence. */
    private const val CURRENT_USER_PRINCIPAL = "principal address"

    /** The classes after which no later step can learn anything new. */
    private val STOPPING = setOf(
        ErrorClass.PROXY_REJECTED_CREDENTIALS,
        ErrorClass.CERTIFICATE_UNAVAILABLE,
        ErrorClass.CREDENTIALS_UNREADABLE,
        ErrorClass.TRANSPORT_FAILURE,
    )

    /** Only the resolved id is derived outside; the length fixed here is 128 bits of SHA-256. */
    private const val ID_PREFIX = "dav-"
    private const val ID_BYTES = 16
    private const val HEX = "0123456789abcdef"

    private val PRINCIPAL_BODY = """
        <?xml version="1.0" encoding="utf-8"?>
        <d:propfind xmlns:d="DAV:">
          <d:prop>
            <d:current-user-principal/>
          </d:prop>
        </d:propfind>
    """.trimIndent()

    /**
     * Both home sets in one request: a property a server does not implement comes back as an empty
     * `propstat` inside the same `207`, so asking for the two together cannot fail on the one the
     * server does not have.
     */
    private val HOME_SET_BODY = """
        <?xml version="1.0" encoding="utf-8"?>
        <d:propfind xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav" xmlns:cal="urn:ietf:params:xml:ns:caldav">
          <d:prop>
            <card:addressbook-home-set/>
            <cal:calendar-home-set/>
          </d:prop>
        </d:propfind>
    """.trimIndent()

    /**
     * Everything one Collection has to say about itself: what it is, what to call it, and its
     * colour. The colour is asked for under the name the calendar world settled on; a server that
     * answers with the address book's own spelling is read just as well.
     */
    private val COLLECTION_BODY = """
        <?xml version="1.0" encoding="utf-8"?>
        <d:propfind xmlns:d="DAV:" xmlns:i="http://apple.com/ns/ical/">
          <d:prop>
            <d:resourcetype/>
            <d:displayname/>
            <i:calendar-color/>
            <i:addressbook-color/>
          </d:prop>
        </d:propfind>
    """.trimIndent()

    /**
     * The real walk, over the Account's own client and the §5 classifier.
     *
     * One client for the whole walk: every step shares its connection pool and its KeyChain lookup.
     * An Account whose client certificate the phone no longer has cannot make a single request, and
     * the walk says so instead of trying.
     */
    fun discover(
        factory: DavHttpClientFactory,
        classifier: SyncErrorClassifier,
        davAccount: DavAccount,
    ): DiscoveryOutcome {
        val client = try {
            factory.create(davAccount)
        } catch (e: ClientCertificateUnavailableException) {
            val error = certificateUnavailable(e)
            return DiscoveryOutcome(
                completed = false,
                collections = emptyList(),
                notes = emptyList(),
                retiresMissing = false,
                summary = error.summary,
                stopClass = error.errorClass,
            )
        }
        return walk(davAccount.baseUrl, davAccount.headers.map { it.name }) { url, depth, body, label ->
            DavProbe.propfindFollowingRedirects(client, classifier, url, depth, body, label)
        }
    }

    /** The walk over an injected probe, for an Account that sends no Headers. */
    fun walk(baseUrl: String, probe: DiscoveryProbe): DiscoveryOutcome = walk(baseUrl, emptyList(), probe)

    /**
     * The walk itself, over an injected probe.
     *
     * `completed` is true only when an enumeration ran to the end (a `Depth: 1` listing of a home
     * set, or the base URL read as a Collection) and every enumeration that was attempted did. A
     * partial walk returns no Collections at all rather than some, so that a listing which stopped
     * half way can never be merged as though the rest had disappeared.
     *
     * @param headerNames the Account's Header names, never their values, so an outcome about the
     *   proxy can name the Headers it did not accept.
     */
    fun walk(baseUrl: String, headerNames: List<String>, probe: DiscoveryProbe): DiscoveryOutcome {
        val walk = Walk(probe)
        val found = ArrayList<DiscoveredCollection>(4)
        val seen = HashSet<String>(4)
        var enumerated = 0
        var failed = 0

        val origin = baseUrl.toHttpUrlOrNull()
            ?: return DiscoveryOutcome(
                completed = false,
                collections = emptyList(),
                notes = listOf("The base URL ${loggableUrl(baseUrl)} is not a valid address, so DAVKeep sent no request."),
                retiresMissing = false,
                summary = DID_NOT_FINISH,
            )

        // 1. Both well-known paths, at the origin as RFC 6764 puts them, so a base URL that is a
        //    sub-path does not move them. The second is asked even when the first answered, because a
        //    server may publish CardDAV and CalDAV at two different roots with a principal each, and
        //    the second principal is where the other half of the Collections is.
        val principals = LinkedHashSet<String>(2)
        for (protocol in WELL_KNOWN_PATHS) {
            walk.step(
                label = "/.well-known/$protocol",
                target = "",
                asking = "for the principal address",
                url = origin.newBuilder().encodedPath("/.well-known/$protocol").build().toString(),
                depth = 0,
                body = PRINCIPAL_BODY,
                missing = CURRENT_USER_PRINCIPAL,
                parse = WebDavXml::currentUserPrincipal,
                describe = ::describePrincipal,
            )?.let { principals += it }
            walk.stop?.let { return stopped(walk, it, headerNames) }
        }

        // 2. The base URL may be the principal itself: a server that serves DAV at its root has no
        //    well-known path to redirect from.
        if (principals.isEmpty()) {
            walk.step(
                label = "Base URL as the principal",
                target = "the base URL ",
                asking = "for the principal address",
                url = baseUrl,
                depth = 0,
                body = PRINCIPAL_BODY,
                missing = CURRENT_USER_PRINCIPAL,
                parse = WebDavXml::currentUserPrincipal,
                describe = ::describePrincipal,
            )?.let { principals += it }
            walk.stop?.let { return stopped(walk, it, headerNames) }
        }

        // 3. The home sets, which name the Collections to enumerate. Keyed by the home set's URL, so
        //    one named by both principals is enumerated once.
        val homeSteps = LinkedHashMap<String, String>(2)
        for (principal in principals) {
            val homes = walk.step(
                label = "Principal",
                target = "the principal ",
                asking = "for its home sets",
                url = principal,
                depth = 0,
                body = HOME_SET_BODY,
                missing = "home set",
                parse = WebDavXml::homeSets,
                describe = ::describeHomeSets,
            )
            walk.stop?.let { return stopped(walk, it, headerNames) }
            if (homes == null) continue
            homes.addressBook?.let { homeSteps.putIfAbsent(it, ADDRESS_BOOK_HOME) }
            homes.calendar?.let { homeSteps.putIfAbsent(it, CALENDAR_HOME) }
        }

        if (homeSteps.isEmpty()) {
            // The last fallback in §8's list: nothing named a home set, so the base URL is read as
            // one Collection, which is how an Account on a server that publishes no principal at all
            // is still discoverable.
            val itself = walk.step(
                label = "Base URL as a Collection",
                target = "the base URL ",
                asking = "whether it is an address book or a calendar",
                url = baseUrl,
                depth = 0,
                body = COLLECTION_BODY,
                missing = "address book or calendar",
                parse = WebDavXml::collections,
                describe = ::describeChildren,
            )
            walk.stop?.let { return stopped(walk, it, headerNames) }
            val single = itself?.firstOrNull()
            if (single == null) {
                failed++
            } else {
                enumerated++
                if (seen.add(single.url)) found += single
            }
        } else {
            // The enumeration: one `Depth: 1` listing per home set, in the order the principals named
            // them. Each is listed separately because a server may publish them at unrelated paths.
            for ((home, label) in homeSteps) {
                val children = walk.step(
                    label = label,
                    target = if (label == ADDRESS_BOOK_HOME) "the address book home set " else "the calendar home set ",
                    asking = "for its Collections",
                    url = home,
                    depth = 1,
                    body = COLLECTION_BODY,
                    missing = "address book or calendar",
                    parse = WebDavXml::collections,
                    describe = ::describeChildren,
                )
                walk.stop?.let { return stopped(walk, it, headerNames) }
                if (children == null) {
                    failed++
                } else {
                    enumerated++
                    for (child in children) if (seen.add(child.url)) found += child
                }
            }
        }

        val completed = enumerated > 0 && failed == 0
        val summary = when {
            // The listing is still merged: listed Collections take the server's name and colour, and
            // new ones are added. Only a stored Collection the server did not list is left alone.
            completed && walk.stepFailed -> STEP_FAILED
            completed && found.isEmpty() -> "Discovery found no Collections."
            completed -> "Discovery finished. The server lists ${countCollections(found)}."
            walk.stepFailed -> DID_NOT_FINISH
            else -> "Discovery found no Collections."
        }
        return DiscoveryOutcome(
            completed = completed,
            collections = if (completed) found.map { it.asCollection() } else emptyList(),
            notes = walk.notes,
            retiresMissing = completed && !walk.stepFailed,
            summary = summary,
        )
    }

    /** The home set steps' labels, which the probe is told and the sentence is chosen by. */
    private const val ADDRESS_BOOK_HOME = "Address book home set"
    private const val CALENDAR_HOME = "Calendar home set"

    private const val DID_NOT_FINISH = "Discovery did not finish, so DAVKeep kept every stored Collection as it was."

    internal const val STEP_FAILED =
        "Discovery finished, but a step failed, so DAVKeep kept every stored Collection, including any the server did not list."

    /** A walk that one step ended: nothing found is trusted, and the outcome names the cause. */
    private fun stopped(walk: Walk, error: SyncError, headerNames: List<String>) = DiscoveryOutcome(
        completed = false,
        collections = emptyList(),
        notes = walk.notes,
        retiresMissing = false,
        summary = stopSummary(error, headerNames),
        stopClass = error.errorClass,
    )

    /**
     * What a walk that stopped early tells the reader to do. A rejection by the proxy names the
     * Headers the Account sends, by name only, because a misspelled or missing name is the commonest
     * reason and the names are not secret.
     */
    private fun stopSummary(error: SyncError, headerNames: List<String>): String = when (error.errorClass) {
        ErrorClass.PROXY_REJECTED_CREDENTIALS -> when (headerNames.size) {
            // The redirect shows the proxy wanted a sign-in, not which part it was missing: an Access
            // app can be gated by a client certificate alone.
            0 -> "The proxy sent the request to its sign-in page. If it expects a service token, add its " +
                "Headers with Edit account. If it expects a client certificate, check the certificate."
            1 -> "The proxy sent the request to its sign-in page, so it did not accept the Header " +
                "${headerNames.single()}. Check that its value is current."
            else -> "The proxy sent the request to its sign-in page, so it did not accept the Headers " +
                "${joinParts(headerNames)}. Check that their values are current."
        }
        ErrorClass.TRANSPORT_FAILURE ->
            "DAVKeep could not reach the server, so discovery stopped. DAVKeep will try again later."
        else -> asSentence(error.summary)
    }

    /**
     * The id a Collection keeps for the whole life of the Account.
     *
     * It lands in `RawContacts.SYNC3` and is what ties a synced row to its Collection, so it is
     * derived from the Collection's URL path — what names one Collection on one server — and never
     * from the display name, which the user can change at the server, nor from anything random,
     * which would orphan every row of a Collection the next time it was enumerated. A trailing slash
     * is not a different Collection, so a URL typed with one and enumerated without one is the same
     * Collection and keeps the same rows.
     */
    fun collectionId(url: String): String {
        val parsed = url.toHttpUrlOrNull()
        // A URL that is not one cannot name a Collection; hashing it whole still keeps two of them
        // apart instead of handing both the same id.
        val key = parsed?.encodedPath?.trimEnd('/')?.ifEmpty { "/" } ?: url
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val id = StringBuilder(ID_PREFIX.length + ID_BYTES * 2)
        id.append(ID_PREFIX)
        for (index in 0 until ID_BYTES) {
            val byte = digest[index].toInt() and 0xFF
            id.append(HEX[byte shr 4]).append(HEX[byte and 0x0F])
        }
        return id.toString()
    }

    /**
     * The walk's running state: its notes, whether a step failed in a way that hid part of the
     * server, and the error that ended it, if one did.
     */
    private class Walk(private val probe: DiscoveryProbe) {
        val notes = ArrayList<String>(6)

        /** A step that failed for a reason that may pass (a `5xx`, a body that would not parse). */
        var stepFailed = false
            private set

        /** The error after which no later step can learn anything new. */
        var stop: SyncError? = null
            private set

        /**
         * One step: the request, what it read, and its sentence in the notes.
         *
         * The note is written here rather than at each call site because every step reports the
         * same facts (where it was sent, where a redirect carried it, and what came back), and §8
         * wants all of it, including for the steps that failed.
         *
         * @param missing what the server answered without, for a reply that named nothing.
         * @return the parsed value, or null when the step did not produce one.
         */
        fun <T> step(
            label: String,
            target: String,
            asking: String,
            url: String,
            depth: Int,
            body: String,
            missing: String,
            parse: (String, String) -> ReadResult<T?>,
            describe: (T) -> String,
        ): T? {
            val attempt = probe.propfind(url, depth, body, label)
            val evidence = attempt.outcome.evidence
            val status = evidence.httpStatus
            // Only a response that arrived and answered can be a multistatus; anything else is
            // reported by its class, which is what makes an HTML login page read as what it is.
            val read = if (status != null && status in 200..299) {
                parse(evidence.body.orEmpty(), attempt.url)
            } else {
                null
            }
            val value = (read as? ReadResult.Read)?.value
            val error = attempt.outcome.error
            // A URL on another server (an href RFC 6764 allows) was never asked, because the
            // Account's client sends nothing outside its origin, so the note does not say it was.
            val offOrigin = status == null && attempt.hops.isEmpty() && error.cause is CrossOriginRequestRefused
            notes += buildString {
                append(if (offOrigin) "DAVKeep did not ask " else "DAVKeep asked ").append(target).append(loggableUrl(url)).append(' ').append(asking)
                append(" (PROPFIND, depth ").append(depth).append(").")
                attempt.hops.forEach { hop -> append(' ').append(redirected(hop.location, null, hop.status)) }
                append(' ')
                append(
                    when {
                        value != null -> describe(value)
                        status == null -> asSentence(error.summary)
                        status in 300..399 && evidence.locationHeader != null -> refusedHop(attempt)
                        status in 200..299 -> refusal(attempt, read, missing)
                        else -> "The server answered with status $status. ${refusal(attempt, read, missing)}"
                    },
                )
            }
            if (value == null) {
                // What an off-origin URL holds, asked first or reached by a redirect, is unknown, so
                // it counts as a failed step and every stored Collection stays.
                val unknown = error.cause is CrossOriginRequestRefused
                if (error.errorClass.retryable || read is ReadResult.Unreadable || unknown) stepFailed = true
                if (error.errorClass in STOPPING) stop = error
            }
            return value
        }
    }

    /** "The server redirected the request to https://host/path with status 302.", the address cut to its path. */
    private fun redirected(location: String, base: String?, status: Int): String =
        "The server redirected the request to ${loggableUrl(location, base)} with status $status."

    /**
     * A redirect the walk was not carried by, and why: the proxy's sign-in page, another host, or
     * (past the hop limit) neither, in which case the redirect is simply where the walk ended.
     */
    private fun refusedHop(attempt: DavAttempt): String {
        val evidence = attempt.outcome.evidence
        val location = evidence.locationHeader.orEmpty()
        val status = evidence.httpStatus ?: 0
        val target = resolveUrl(attempt.url, location)
        val reason = when {
            attempt.outcome.error.errorClass == ErrorClass.PROXY_REJECTED_CREDENTIALS || isProxyLoginLocation(location) ->
                " DAVKeep did not follow it, because it is the proxy's sign-in page."
            // The full origin is compared, scheme and port as well as host, so the sentence says
            // what was compared rather than naming the host.
            target == null || !sameOrigin(attempt.url, target) ->
                " DAVKeep did not follow it, because it is outside this Account's address."
            else -> ""
        }
        return redirected(location, attempt.url, status) + reason
    }

    /**
     * Why a step that got an answer did not get what it asked for.
     *
     * The classifier's reading comes first: it is what reports an HTML body or a `401` as the class
     * that describes it. Where it reports no error at all, which is what it says about the `2xx` a
     * DAV server answers a `PROPFIND` with, the useful fact is either that the body could not be read
     * or that it named nothing.
     */
    private fun refusal(attempt: DavAttempt, read: ReadResult<*>?, missing: String): String {
        val error = attempt.outcome.error
        val signalled = error.errorClass != ErrorClass.ORIGIN_REFUSED_INFO || error.davCondition != null
        return when {
            signalled -> asSentence(error.summary)
            read is ReadResult.Unreadable -> asSentence(malformedResponse(attempt.outcome.evidence).summary)
            else -> "The server answered but named no $missing."
        }
    }

    private fun describePrincipal(principal: String): String =
        "The server named the principal ${loggableUrl(principal)}."

    private fun describeHomeSets(homes: HomeSets): String {
        val book = homes.addressBook?.let { "the address book home set ${loggableUrl(it)}" }
        val calendar = homes.calendar?.let { "the calendar home set ${loggableUrl(it)}" }
        val named = listOfNotNull(book, calendar)
        return if (named.isEmpty()) "The server answered but named no home set." else "The server named ${named.joinToString(" and ")}."
    }

    private fun describeChildren(children: List<DiscoveredCollection>): String =
        "It lists ${countCollections(children)}."

    /** "2 address books and 1 calendar", "1 calendar", or "no address book or calendar". */
    private fun countCollections(children: List<DiscoveredCollection>): String {
        val parts = listOfNotNull(
            children.count { it.type == CollectionType.ADDRESS_BOOK }
                .takeIf { it > 0 }?.let { count(it, "address book") },
            children.count { it.type == CollectionType.CALENDAR }
                .takeIf { it > 0 }?.let { count(it, "calendar") },
        )
        return if (parts.isEmpty()) "no address book or calendar" else parts.joinToString(" and ")
    }

    private fun count(amount: Int, noun: String): String = if (amount == 1) "1 $noun" else "$amount ${noun}s"

    /** A classifier summary as a sentence of a note: whatever its wording, it ends with a full stop. */
    private fun asSentence(text: String): String {
        val trimmed = text.trim()
        return if (trimmed.isEmpty() || trimmed.last() in ".!?") trimmed else "$trimmed."
    }

    private fun DiscoveredCollection.asCollection() = DavCollection(
        id = collectionId(url),
        url = url,
        type = type,
        displayName = displayName,
        color = color,
        // §8: a Collection that has just appeared on the server does not start writing into the
        // phone; the caller's merge keeps the selection of one that was already there.
        selected = false,
        available = true,
    )

    /**
     * Folds a completed enumeration into the stored selection.
     *
     * Every stored Collection survives — one the server no longer lists becomes unavailable rather
     * than deleted, because a listing that failed and a Collection that vanished are not the same
     * observation. A newly discovered Collection arrives **unselected**, so a calendar that appeared
     * on the server does not silently start writing into the phone.
     *
     * A **pinned** Collection is exempt from the retiring half. The user named it by URL precisely
     * because the walk does not reach it — it is in no home set — so its absence from a listing is
     * the expected result rather than news about the server. Retiring it would take the Collection
     * out of the sync, and with it the Account's schedule if it was the only one selected. Only the
     * sync's own answer for that URL may retire it.
     *
     * The user's own settings survive the fold: what a walk learns is what the *server* says about a
     * Collection — its name, its colour, whether it is still listed — and never what the user
     * decided about it here. [DavCollection.selected], [DavCollection.pinned] and
     * [DavCollection.writable] are carried over from the stored Collection for that reason; a walk
     * that reset `writable` would quietly stop sending a Collection's edits while the screen still
     * showed the switch on.
     *
     * [retire] is false for a walk in which a step failed ([DiscoveryOutcome.retiresMissing]): it
     * did not see the whole server, so a stored Collection it did not list is kept as it was rather
     * than retired. A `503` on the CardDAV well-known path must not take every address book out of
     * the sync because the CalDAV half of the walk went well.
     *
     * Only ever called with [DiscoveryOutcome.completed].
     */
    fun merge(
        existing: List<DavCollection>,
        discovered: List<DavCollection>,
        retire: Boolean = true,
    ): List<DavCollection> {
        val fresh = discovered.associateBy { it.id }
        val kept = existing.map { prior ->
            fresh[prior.id]?.copy(
                id = prior.id,
                selected = prior.selected,
                pinned = prior.pinned,
                writable = prior.writable,
            ) ?: if (prior.pinned || !retire) prior else prior.copy(available = false)
        }
        val added = discovered
            .filter { entry -> existing.none { it.id == entry.id } }
            .map { it.copy(selected = false, writable = false) }
        return kept + added
    }
}
