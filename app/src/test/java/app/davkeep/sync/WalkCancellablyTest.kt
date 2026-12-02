package app.davkeep.sync

import java.io.InterruptedIOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The daily walk under the framework's cancel.
 *
 * The cancel reaches a run as a cancel of its job, never as an interrupt of the run's thread, and the
 * walk blocks in OkHttp instead of suspending. Without the walk on a thread the cancel interrupts, a
 * cancelled run waited out every probe's timeouts before it noticed. These tests block where a real
 * walk would block and would hit their own timeout if the cancel did not reach it.
 */
class WalkCancellablyTest {

    @Test(timeout = 10_000)
    fun `a cancel interrupts a blocked walk and comes back as a cancel`() = runBlocking {
        val started = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val stamped = CopyOnWriteArrayList<String>()
        val thrown = AtomicReference<Throwable?>()

        val run = launch(Dispatchers.Default) {
            try {
                walkCancellably<String>(onFinished = { stamped += it }) {
                    started.countDown()
                    try {
                        Thread.sleep(60_000)
                        "walked"
                    } catch (e: InterruptedException) {
                        interrupted.set(true)
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                thrown.set(e)
                throw e
            }
        }
        started.await()
        run.cancel()
        run.join()

        assertTrue("the walk was never interrupted", interrupted.get())
        assertTrue("expected a cancel, got ${thrown.get()}", thrown.get() is CancellationException)
        assertTrue("a walk that did not finish was stamped", stamped.isEmpty())
    }

    @Test(timeout = 10_000)
    fun `a walk that turns the interrupt into a null still ends the run as a cancel`() = runBlocking {
        // What DailyEnumeration does: the probe's InterruptedIOException is caught, the interrupt
        // set again, and null returned. The run must still see a cancel, not a failed walk.
        val started = CountDownLatch(1)
        val thrown = AtomicReference<Throwable?>()
        val stamped = CopyOnWriteArrayList<String>()

        val run = launch(Dispatchers.Default) {
            try {
                walkCancellably<String>(onFinished = { stamped += it }) {
                    started.countDown()
                    try {
                        // okio's own check: a pending interrupt fails the next read or write.
                        while (!Thread.interrupted()) Thread.yield()
                        throw InterruptedIOException("interrupted")
                    } catch (e: InterruptedIOException) {
                        Thread.currentThread().interrupt()
                        null
                    }
                }
            } catch (e: CancellationException) {
                thrown.set(e)
                throw e
            }
        }
        started.await()
        run.cancel()
        run.join()

        assertTrue("expected a cancel, got ${thrown.get()}", thrown.get() is CancellationException)
        assertTrue(stamped.isEmpty())
    }

    @Test(timeout = 10_000)
    fun `a walk that stored its result before the cancel landed is stamped all the same`() = runBlocking {
        val stamped = CopyOnWriteArrayList<String>()
        val thrown = AtomicReference<Throwable?>()

        val run = launch(Dispatchers.Default) {
            val self = coroutineContext.job
            try {
                walkCancellably<String>(onFinished = { stamped += it }) {
                    // The cancel arrives as the walk returns: its result is already stored.
                    self.cancel()
                    "stored"
                }
            } catch (e: CancellationException) {
                thrown.set(e)
                throw e
            }
        }
        run.join()

        assertTrue("expected a cancel, got ${thrown.get()}", thrown.get() is CancellationException)
        assertEquals(listOf("stored"), stamped)
    }

    @Test(timeout = 10_000)
    fun `a walk with no cancel returns its result and is stamped once`() = runBlocking {
        val stamped = CopyOnWriteArrayList<String>()

        val result = walkCancellably<String>(onFinished = { stamped += it }) { "walked" }

        assertEquals("walked", result)
        assertEquals(listOf("walked"), stamped)
    }

    @Test(timeout = 10_000)
    fun `a walk that stored nothing is not stamped`() = runBlocking {
        val stamped = CopyOnWriteArrayList<String>()

        val result = walkCancellably<String>(onFinished = { stamped += it }) { null }

        assertNull(result)
        assertTrue(stamped.isEmpty())
    }

    @Test(timeout = 10_000)
    fun `the walk does not run on the caller's thread`() = runBlocking {
        val caller = Thread.currentThread()
        val walker = AtomicReference<Thread?>()

        walkCancellably<String>(onFinished = {}) {
            walker.set(Thread.currentThread())
            "walked"
        }

        // The run's own thread sits in runBlocking, and an interrupt there is what lost the
        // Cancelled report and left the HTTP session open.
        assertTrue("the walk ran on the caller's thread", walker.get() !== caller)
    }
}
