package app.davkeep.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How an upsert cuts its resources into transactions, and what it does with one that does not fit.
 *
 * Both are quiet when they go wrong: a run that writes fewer resources than it was given, or counts
 * them wrongly, fails no request and shows nothing on the phone until the user looks for an event.
 */
class BatchesTest {

    @Test
    fun `nothing to group is no group at all`() {
        assertEquals(emptyList<List<Int>>(), budgetGroups(emptyList<Int>(), maxBytes = 10, maxItems = 5) { it.toLong() })
    }

    @Test
    fun `a group is closed before the item that would pass the byte budget`() {
        val groups = budgetGroups(listOf(4, 4, 4, 2), maxBytes = 10, maxItems = 100) { it.toLong() }

        assertEquals(listOf(listOf(4, 4), listOf(4, 2)), groups)
    }

    @Test
    fun `an item that fills the budget exactly stays in its group`() {
        assertEquals(listOf(listOf(6, 4), listOf(1)), budgetGroups(listOf(6, 4, 1), maxBytes = 10, maxItems = 100) { it.toLong() })
    }

    /** Whether it fits is the transaction's to say, so an oversize item is tried on its own. */
    @Test
    fun `an item larger than the budget alone is a group of one`() {
        val groups = budgetGroups(listOf(1, 50, 1), maxBytes = 10, maxItems = 100) { it.toLong() }

        assertEquals(listOf(listOf(1), listOf(50), listOf(1)), groups)
    }

    @Test
    fun `a group is closed at the item count whatever its size`() {
        val groups = budgetGroups(List(5) { 0 }, maxBytes = 10, maxItems = 2) { it.toLong() }

        assertEquals(listOf(2, 2, 1), groups.map { it.size })
    }

    @Test
    fun `a group that fits is written once and never split`() {
        val calls = ArrayList<Pair<List<Int>, Boolean>>()

        val total = writeHalving<Int, Int>(
            listOf(1, 2, 3),
            write = { part, split -> calls += part to split; part.size },
            alone = { error("nothing is written alone") },
            plus = Int::plus,
        )

        assertEquals(3, total)
        assertEquals(listOf(listOf(1, 2, 3) to false), calls)
    }

    /**
     * Each part says it is one, because a group that did not fit may still have been committed and
     * a part has to read the rows again. The counts of the parts add up to the group's.
     */
    @Test
    fun `a group that does not fit is halved until its parts do`() {
        val calls = ArrayList<Pair<List<Int>, Boolean>>()

        val total = writeHalving<Int, Int>(
            listOf(1, 2, 3, 4, 5),
            write = { part, split ->
                calls += part to split
                if (part.size > 2) null else part.size
            },
            alone = { error("every part of two fits") },
            plus = Int::plus,
        )

        assertEquals(5, total)
        assertEquals(
            listOf(
                listOf(1, 2, 3, 4, 5) to false,
                listOf(1, 2) to true,
                listOf(3, 4, 5) to true,
                listOf(3) to true,
                listOf(4, 5) to true,
            ),
            calls,
        )
    }

    @Test
    fun `an item that does not fit even alone goes to its own handling and costs no neighbour`() {
        val handledAlone = ArrayList<Int>()

        val written = writeHalving<Int, Int>(
            listOf(1, 99, 2),
            write = { part, _ -> if (99 in part) null else part.size },
            alone = { item ->
                handledAlone += item
                0
            },
            plus = Int::plus,
        )

        assertEquals(listOf(99), handledAlone)
        assertEquals(2, written)
    }

    @Test
    fun `a single item that does not fit goes straight to its own handling`() {
        var handled = false

        writeHalving<Int, Int>(
            listOf(7),
            write = { _, _ -> null },
            alone = { handled = true; 0 },
            plus = Int::plus,
        )

        assertTrue(handled)
    }

    @Test
    fun `a single item that fits is never handled alone`() {
        var handled = false

        writeHalving<Int, Int>(
            listOf(7),
            write = { _, _ -> 1 },
            alone = { handled = true; 0 },
            plus = Int::plus,
        )

        assertFalse(handled)
    }
}
