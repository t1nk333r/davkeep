package app.davkeep.provider.contacts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What an upload does with the server's `PHOTO`, from the photo row, the baseline and the bytes.
 *
 * Both wrong answers are silent. A photo dropped that the user never saw — a link off the Origin, one
 * nobody fetched, one that did not decode — deletes it on the server with the next edit to anything
 * else; a photo kept that the user did delete comes back on every other client.
 */
class PhotoDecisionTest {

    private val bytes = ByteArray(16) { it.toByte() }

    @Test
    fun `a photo row that is gone after the phone held a photo is a deletion`() {
        assertSame(PhotoEdit.Dropped, photoDecision(rowPresent = false, baseline = photoDigest(bytes), bytes = null))
    }

    @Test
    fun `no photo row where the phone never held a photo keeps the server's`() {
        assertSame(PhotoEdit.Kept, photoDecision(rowPresent = false, baseline = NO_PHOTO, bytes = null))
        // A contact synced before baselines existed, which adoption has not reached yet.
        assertSame(PhotoEdit.Kept, photoDecision(rowPresent = false, baseline = null, bytes = null))
    }

    @Test
    fun `a photo whose bytes hash to the baseline is unchanged`() {
        assertSame(PhotoEdit.Kept, photoDecision(rowPresent = true, baseline = photoDigest(bytes), bytes = bytes))
    }

    @Test
    fun `a photo whose bytes cannot be read is not a reason to delete one`() {
        assertSame(PhotoEdit.Kept, photoDecision(rowPresent = true, baseline = photoDigest(bytes), bytes = null))
    }

    @Test
    fun `a photo that changed, or that has no baseline, is rebuilt from its bytes`() {
        val changed = photoDecision(rowPresent = true, baseline = photoDigest(ByteArray(4)), bytes = bytes)
        assertTrue(changed is PhotoEdit.Rebuilt)
        assertArrayEquals(bytes, (changed as PhotoEdit.Rebuilt).bytes)

        // A photo the user added to a contact the server sent without one.
        assertTrue(photoDecision(rowPresent = true, baseline = NO_PHOTO, bytes = bytes) is PhotoEdit.Rebuilt)
        assertTrue(photoDecision(rowPresent = true, baseline = null, bytes = bytes) is PhotoEdit.Rebuilt)
    }

    @Test
    fun `a digest is sixty-four lowercase hex characters, which the no-photo marker is not`() {
        assertTrue(Regex("[0-9a-f]{64}").matches(photoDigest(bytes)))
        assertTrue(!Regex("[0-9a-f]{64}").matches(NO_PHOTO))
    }
}
