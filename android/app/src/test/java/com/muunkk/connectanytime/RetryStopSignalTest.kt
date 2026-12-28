package com.muunkk.connectanytime

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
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
}
