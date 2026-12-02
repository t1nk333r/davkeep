package app.davkeep.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.core.CollectionType
import app.davkeep.core.DavCollection

/**
 * Whether the card's "waiting for Wi-Fi" still holds.
 *
 * Only a run clears a recorded deferral, and an Account with nothing left to sync has no schedule,
 * so no run comes. Without this rule the card kept waiting for Wi-Fi over an Account whose detail
 * line said nothing was turned on.
 */
class DeferralStandsTest {

    private fun collection(selected: Boolean, available: Boolean = true) = DavCollection(
        id = "a-collection",
        url = "https://dav.invalid/cal/",
        type = CollectionType.CALENDAR,
        displayName = "Calendar",
        color = null,
        selected = selected,
        available = available,
    )

    @Test
    fun `a deferral stands while a Collection is left to sync`() {
        assertTrue(deferralStands(recorded = true, collections = listOf(collection(selected = true))))
    }

    @Test
    fun `a deferral is dropped once nothing is selected`() {
        assertFalse(deferralStands(recorded = true, collections = listOf(collection(selected = false))))
        assertFalse(deferralStands(recorded = true, collections = emptyList()))
    }

    @Test
    fun `a deferral is dropped once the only selected Collection is gone from the server`() {
        assertFalse(
            deferralStands(recorded = true, collections = listOf(collection(selected = true, available = false))),
        )
    }

    @Test
    fun `no recorded deferral never reads as one`() {
        assertFalse(deferralStands(recorded = false, collections = listOf(collection(selected = true))))
    }
}
