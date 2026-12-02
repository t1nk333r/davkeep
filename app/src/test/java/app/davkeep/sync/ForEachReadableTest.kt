package app.davkeep.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The schedule migration's walk over the Accounts: one record that will not read must cost only its
 * own Account. Read as one list, it stopped the rewrite for every Account on every start.
 */
class ForEachReadableTest {

    private fun read(account: String): String? = when (account) {
        "corrupt" -> throw IllegalStateException("record does not parse")
        "unfinished" -> null
        else -> "record of $account"
    }

    @Test
    fun `every readable Account is applied, past one that throws and one with no record`() {
        val applied = mutableListOf<Pair<String, String>>()

        forEachReadable(listOf("first", "corrupt", "unfinished", "last"), this::read) { account, record ->
            applied += account to record
        }

        assertEquals(
            listOf("first" to "record of first", "last" to "record of last"),
            applied,
        )
    }

    @Test
    fun `a failure to apply is not skipped`() {
        // A schedule that could not be written may work on the next start, so the migration must
        // see it and stay unmarked.
        assertThrows(IllegalStateException::class.java) {
            forEachReadable(listOf("first"), this@ForEachReadableTest::read) { _, _ -> throw IllegalStateException("write failed") }
        }
    }
}
