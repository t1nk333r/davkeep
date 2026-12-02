package app.davkeep.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a run does to the shade, without a device: the remembered signatures are kept per Account and
 * authority, so one authority's clean run cannot dismiss the other's failure, and a failure that
 * stays the same is said once.
 */
class SyncNotificationStateTest {

    private val contacts = NotifyKey("Personal", "com.android.contacts")
    private val calendar = NotifyKey("Personal", "com.android.calendar")
    private val rejected = notificationSignature(
        listOf("dav-1:PROXY_REJECTED_CREDENTIALS"),
        "The proxy sent the request to its sign-in page.",
    )

    @Test
    fun `a failing contacts run is said once, whatever the calendar does in between`() {
        val (afterContacts, first) = notificationStep(emptyMap(), contacts, rejected, canPost = true)
        val (afterCalendar, second) = notificationStep(afterContacts, calendar, null, canPost = true)
        val (_, third) = notificationStep(afterCalendar, contacts, rejected, canPost = true)

        assertEquals(NotifyAction.Post("The proxy sent the request to its sign-in page.", alert = true), first)
        // The calendar was never failing, so its clean run neither dismisses nor repeats anything.
        assertEquals(NotifyAction.None, second)
        assertEquals(NotifyAction.None, third)
    }

    @Test
    fun `a clean run forgets only its own authority`() {
        val calendarFailure = notificationSignature(listOf("dav-2:CERTIFICATE_UNAVAILABLE"), "The certificate is gone.")
        val state = mapOf(contacts to rejected, calendar to calendarFailure)

        val (next, action) = notificationStep(state, calendar, null, canPost = true)

        assertEquals(mapOf(contacts to rejected), next)
        // Still failing on contacts: the notification stays, rewritten quietly to what remains.
        assertEquals(NotifyAction.Post("The proxy sent the request to its sign-in page.", alert = false), action)
    }

    @Test
    fun `the notification goes when no authority is left failing`() {
        val (next, action) = notificationStep(mapOf(contacts to rejected), contacts, null, canPost = true)

        assertTrue(next.isEmpty())
        assertEquals(NotifyAction.Cancel, action)
    }

    @Test
    fun `a failure that cannot be shown is not remembered`() {
        val (next, action) = notificationStep(emptyMap(), contacts, rejected, canPost = false)

        assertTrue(next.isEmpty())
        assertEquals(NotifyAction.None, action)
    }

    @Test
    fun `a different failure on the same authority alerts again`() {
        val other = notificationSignature(listOf("dav-1:ORIGIN_WANTS_CREDENTIALS"), "The server asked for a username and password.")

        val (_, action) = notificationStep(mapOf(contacts to rejected), contacts, other, canPost = true)

        assertEquals(NotifyAction.Post("The server asked for a username and password.", alert = true), action)
    }

    /** One signature per Account, from the build before authorities: read as nothing, gone on the next write. */
    @Test
    fun `a two-column line from an older build is dropped`() {
        val state = decodeNotificationState(
            listOf(
                "Personal\tdav-1:PROXY_REJECTED_CREDENTIALS",
                "Personal\tcom.android.contacts\t$rejected",
            ),
        )

        assertEquals(mapOf(contacts to rejected), state)
        assertEquals("Personal\tcom.android.contacts\t$rejected", encodeNotificationState(state))
    }
}
