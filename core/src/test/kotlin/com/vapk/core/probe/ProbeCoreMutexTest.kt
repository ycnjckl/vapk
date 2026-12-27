package com.vapk.core.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ProbeCoreMutexTest {
    @Test
    fun lockSerializesProbeCoresAndReleasesOnException() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val t1 = thread {
            ProbeCoreMutex.withLock {
                order.add("first-in")
                firstEntered.countDown()
                releaseFirst.await(2, TimeUnit.SECONDS)
                order.add("first-out")
            }
        }
        assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
        val t2 = thread {
            ProbeCoreMutex.withLock {
                order.add("second-in")
                order.add("second-out")
            }
        }
        Thread.sleep(80)
        assertEquals(listOf("first-in"), order.toList())
        releaseFirst.countDown()
        t1.join(2000)
        t2.join(2000)
        assertEquals(listOf("first-in", "first-out", "second-in", "second-out"), order.toList())

        // An exception inside the block still releases the lock.
        runCatching { ProbeCoreMutex.withLock { throw IllegalStateException("boom") } }
        val afterError = ProbeCoreMutex.withLock { "ok" }
        assertEquals("ok", afterError)
    }
}
