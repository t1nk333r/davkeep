package app.davkeep.ui

import app.davkeep.core.DavHeader
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The setup screen's rules about what was typed, kept apart from the screen so they are testable
 * without a device.
 */

/**
 * The server address as typed, made into a URL, or null when it cannot be one.
 *
 * An address typed without a scheme gets `https://`: "dav.example.com" is what people type, and
 * refusing it for want of a scheme was a complaint about something the screen could fill in.
 * `http://` is kept when it is typed, and warned about elsewhere. Any other scheme is refused,
 * because nothing else reaches a DAV server.
 */
internal fun normalizeBaseUrl(text: String): HttpUrl? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
    val parsed = withScheme.toHttpUrlOrNull() ?: return null
    return parsed.takeIf { it.scheme == "http" || it.scheme == "https" }
}

/** A URL with its user information taken out, and what the setup fields hold after the move. */
internal data class UserInfoMove(
    val url: HttpUrl,
    val username: String,
    val password: String,
    /** Whether the URL carried a username or a password, so the screen can say where they went. */
    val moved: Boolean,
)

/**
 * Moves a username and password typed into the address (`https://user:secret@host/`) into the
 * fields that hold them.
 *
 * The address is stored as the Account's base URL and logged as evidence, and neither is a place for
 * a password. The URL always loses its user information. A field the user already filled keeps what
 * they typed there: the field is the deliberate answer, and the address is the accident.
 */
internal fun moveUserInfo(url: HttpUrl, typedUsername: String, typedPassword: String): UserInfoMove {
    val username = url.username
    val password = url.password
    if (username.isEmpty() && password.isEmpty()) {
        return UserInfoMove(url, typedUsername, typedPassword, moved = false)
    }
    return UserInfoMove(
        url = url.newBuilder().username("").password("").build(),
        username = typedUsername.ifEmpty { username },
        password = typedPassword.ifEmpty { password },
        moved = true,
    )
}

/**
 * Whether two URLs share scheme, host and port: the rule every credential in this app is released
 * under. A redirect that fails it goes to a host that would receive the Account's Headers.
 */
internal fun isSameOrigin(first: String, second: String): Boolean {
    val a = first.toHttpUrlOrNull() ?: return false
    val b = second.toHttpUrlOrNull() ?: return false
    return a.scheme == b.scheme && a.host == b.host && a.port == b.port
}

/**
 * One Header row as the screen held it when Save was tapped, read on the main thread so that the
 * save never touches a view.
 *
 * [storedIndex] is the position in the stored record of the Header this row was filled from, or
 * null for a row the user added. A value is stored by position, so this is what tells two rows
 * that share a name apart.
 */
internal data class HeaderRowInput(val name: String, val value: String, val storedIndex: Int?)

/**
 * The Headers a save writes, from the rows on screen and the values already stored.
 *
 * Blank names are dropped. Names and values are trimmed: a space pasted with a token is not part of
 * it, and a proxy compares the whole string. A typed value replaces the stored one. A row left empty
 * keeps the value stored at its own position when that Header still has the row's name, so two
 * Headers that share a name keep two values, and removing one of them keeps the other's. An empty
 * row with no position of its own (a row added under a name that is already stored, or a saved row
 * renamed to it) takes the first stored value of that name no other row has kept.
 */
internal fun headersToSave(rows: List<HeaderRowInput>, stored: List<DavHeader>): List<DavHeader> {
    val positions = storedPositions(rows, stored.map { it.name })
    return rows.indices.mapNotNull { index ->
        val name = rows[index].name.trim()
        if (name.isEmpty()) return@mapNotNull null
        val value = rows[index].value.trim()
        DavHeader(name, if (value.isNotEmpty()) value else positions[index]?.let { stored[it].value }.orEmpty())
    }
}

/**
 * For each row, the position in the stored record whose value an empty row keeps, by the rules of
 * [headersToSave]; null for a row with a blank name, a typed value, or no stored value left to
 * keep. [storedNames] are the stored Headers' names in order, which is all the screen holds: a row
 * that comes back null here with an empty value would be saved as a Header with nothing in it.
 */
internal fun storedPositions(rows: List<HeaderRowInput>, storedNames: List<String>): List<Int?> {
    val trimmed = rows.map { row -> HeaderRowInput(row.name.trim(), row.value.trim(), row.storedIndex) }
    fun keeps(row: HeaderRowInput) = row.name.isNotEmpty() && row.value.isEmpty()
    fun ownIndex(row: HeaderRowInput): Int? =
        row.storedIndex?.takeIf { keeps(row) && storedNames.getOrNull(it) == row.name }
    val claimed = HashSet<Int>()
    trimmed.forEach { row -> ownIndex(row)?.let { claimed += it } }
    return trimmed.map { row ->
        if (!keeps(row)) {
            null
        } else {
            ownIndex(row)
                ?: storedNames.indices.firstOrNull { it !in claimed && storedNames[it] == row.name }
                    ?.also { claimed += it }
        }
    }
}
