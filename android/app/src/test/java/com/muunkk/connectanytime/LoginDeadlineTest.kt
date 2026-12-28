package com.muunkk.connectanytime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LoginDeadlineTest {
    private val lock = Any()
    private var now = 500L
    private var current = true
    private var answered = true
    private var checks = 0
    private var cancels = 0
    private lateinit var callback: Runnable
    private val delays = mutableListOf<Long>()
    private val executor = object : ScheduledThreadPoolExecutor(1) {
        init { removeOnCancelPolicy = true }
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            delays += unit.toMillis(delay)
            callback = command
            // Keep real cancellation semantics but drive delivery ourselves.
            return super.schedule(command, 1, TimeUnit.DAYS)
        }
    }
    private val deadline = LoginDeadline(executor, lock, { now }, { current },
        { checks++; !answered }, { cancels++ })

    @After fun shutdown() { executor.shutdownNow() }

    private fun fire(elapsed: Long) {
        now = 500 + elapsed
        val task = executor.queue.single()
        assertTrue(executor.remove(task))
        task.run()
    }

    @Test fun quickCompletionRemovesTimerBeforeServiceShutdown() {
        assertFalse(deadline.finish())
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(0, checks)
    }

    @Test fun slowCheckUsesRemainingUptimeAndDroppedCancelRetries() {
        fire(60_500)
        assertEquals(listOf(20_000L, 119_500L), delays)
        fire(179_999)
        assertEquals(1L, delays.last())
        assertEquals(0, cancels)
        fire(180_000)
        assertEquals(1_000L, delays.last())
        fire(181_000)
        assertEquals(2, cancels)
        assertTrue(deadline.finish())
        assertTrue(executor.queue.isEmpty())
    }

    @Test fun missedShortTimerStillGivesUnansweredLoginPriority() {
        answered = false
        fire(181_000)
        fire(182_000)
        assertEquals(listOf(20_000L, 1_000L, 1_000L), delays)
        assertEquals(2, checks)
        assertEquals(0, cancels)
        assertFalse(deadline.finish())
    }

    @Test fun firstCallbackAfterBothDeadlinesCancelsImmediatelyIfAnswered() {
        fire(185_000)
        assertEquals(1, cancels)
        assertTrue(deadline.finish())
    }

    @Test fun staleSessionDoesNotTouchNativeOrRearm() {
        current = false
        fire(20_000)
        assertEquals(0, checks)
        assertTrue(executor.queue.isEmpty())
    }

    @Test fun completionDisarmsAlreadyDispatchedLongCallbackOnSameSession() {
        fire(20_000)
        now += 160_000
        val dispatched = CountDownLatch(1)
        val worker = Thread { dispatched.countDown(); callback.run() }
        synchronized(lock) {
            worker.start()
            assertTrue(dispatched.await(5, TimeUnit.SECONDS))
            assertFalse(deadline.finish())
        }
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertEquals(1, checks)
        assertEquals(0, cancels)
        assertTrue(executor.queue.isEmpty())
    }
}
