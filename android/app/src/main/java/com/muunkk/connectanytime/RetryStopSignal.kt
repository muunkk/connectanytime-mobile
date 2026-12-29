package com.muunkk.connectanytime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class RetryStopSignal(private val uptimeMillis: () -> Long) {
    @Volatile private var latch = CountDownLatch(1)
    @Volatile private var networkWait: CountDownLatch? = null
    val stopping get() = latch.count == 0L

    fun stop() {
        latch.countDown()
        networkWait?.countDown()
    }

    // A new run starts only after the previous worker has finished.
    fun reset() { latch = CountDownLatch(1) }

    fun await(ms: Long) { awaitUntil(latch, uptimeMillis() + ms, ms) }

    fun remaining(deadline: Long) = (deadline - uptimeMillis()).coerceAtLeast(0)

    // Return the original retry deadline on early wake. Each callback can only
    // wake its own wait, even after a restart. There is just one service worker.
    fun awaitNetwork(ms: Long, listen: (wake: () -> Unit) -> AutoCloseable?): Long? {
        val end = uptimeMillis() + ms
        val pulse = CountDownLatch(1)
        networkWait = pulse
        try {
            // Publish first so stop either sees this wait or has already set stopping.
            if (stopping) return null
            listen(pulse::countDown).use { awaitUntil(pulse, end, remaining(end)) }
            return end.takeIf { !stopping && remaining(end) > 0 }
        } finally {
            networkWait = null
        }
    }

    private fun awaitUntil(run: CountDownLatch, end: Long, ms: Long) {
        var remaining = ms
        while (remaining > 0 && !run.await(remaining, TimeUnit.MILLISECONDS)) {
            remaining = end - uptimeMillis()
        }
    }
}
