package com.muunkk.connectanytime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryStopSignalTest {
    private fun uptime() = System.nanoTime() / 1_000_000
    private val signal = RetryStopSignal(::uptime)

    @Test(timeout = 2000) fun stopBeforeWaitIsRemembered() {
        signal.stop()
        signal.await(30_000)
        assertTrue(signal.stopping)
    }

    @Test fun stopWakesBlockedWorker() {
        val task = FutureTask {
            signal.await(30_000)
            signal.stopping
        }
        val worker = Thread(task)
        worker.start()
        try {
            val deadline = uptime() + 2000
            while (worker.state != Thread.State.TIMED_WAITING && uptime() < deadline) Thread.sleep(1)
            assertTrue(worker.state == Thread.State.TIMED_WAITING)
            signal.stop()
            assertTrue(task.get(2, TimeUnit.SECONDS))
        } finally {
            worker.interrupt()
            worker.join(2000)
        }
    }

    @Test fun uninterruptedWaitUsesUptimeDeadline() {
        val ticks = listOf(100L, 101L, 105L).iterator()
        val slowClock = RetryStopSignal(ticks::next)
        slowClock.await(5)
        assertFalse(ticks.hasNext())
        assertFalse(slowClock.stopping)
    }

    @Test fun sameInstanceRestartWaitsAgain() {
        signal.stop()
        signal.reset()
        val start = uptime()
        signal.await(25)
        assertTrue(uptime() - start >= 25)
        assertFalse(signal.stopping)
    }

    @Test fun immediateReturnAndSlowResumeShareTheOriginalDeadline() {
        var now = 100L
        val clock = RetryStopSignal { now }
        var closed = 0
        val deadline = clock.awaitNetwork(5000) { wake ->
            now += 1000
            repeat(10) { wake() }
            AutoCloseable { closed++ }
        }
        assertEquals(1, closed)
        now += 2000
        assertEquals(2000L, clock.remaining(checkNotNull(deadline)))
        now += 3000
        assertEquals(0L, clock.remaining(deadline))
    }

    @Test(timeout = 2000) fun recoveryDuringAStaleCheckKeepsTheSameDeadline() {
        var now = 0L
        val clock = RetryStopSignal { now }
        lateinit var notify: () -> Unit
        var checks = 0
        val end = clock.awaitNetwork(5000, ready = {
            checks++
            if (checks == 1) {
                now += 4000
                repeat(20) { notify() }
                false
            } else true
        }) { wake ->
            notify = wake
            wake()
            null
        }
        assertEquals(2, checks)
        assertEquals(5000L, end)
    }

    @Test(timeout = 2000) fun stopBeforeOrDuringRegistrationDoesNotWait() {
        signal.stop()
        assertNull(signal.awaitNetwork(30_000) { error("already stopped") })
        signal.reset()
        var closed = false
        assertNull(signal.awaitNetwork(30_000) {
            signal.stop()
            AutoCloseable { closed = true }
        })
        assertTrue(closed)
    }

    @Test fun missingCallbacksAndLateDeliveryUseTheTimer() {
        lateinit var stale: () -> Unit
        var closed = false
        assertNull(signal.awaitNetwork(25) { wake ->
            stale = wake
            AutoCloseable { closed = true }
        })
        assertTrue(closed)
        signal.stop()
        signal.reset()
        val start = uptime()
        assertNull(signal.awaitNetwork(25) { stale(); null })
        assertTrue(uptime() - start >= 25)
    }

    @Test fun interruptionReleasesRegistrationAndPropagates() {
        val registered = CountDownLatch(1)
        var closed = false
        val task = FutureTask {
            signal.awaitNetwork(30_000) {
                registered.countDown()
                AutoCloseable { closed = true }
            }
        }
        val worker = Thread(task)
        worker.start()
        try {
            assertTrue(registered.await(2, TimeUnit.SECONDS))
            worker.interrupt()
            val error = assertThrows(ExecutionException::class.java) { task.get(2, TimeUnit.SECONDS) }
            assertTrue(error.cause is InterruptedException)
            assertTrue(closed)
        } finally {
            signal.stop()
            worker.join(2000)
        }
    }
}
