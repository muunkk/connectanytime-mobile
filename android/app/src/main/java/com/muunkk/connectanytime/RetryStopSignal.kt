package com.muunkk.connectanytime

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class RetryStopSignal(private val uptimeMillis: () -> Long) {
    @Volatile private var latch = CountDownLatch(1)
    @Volatile private var networkWait: ArrayBlockingQueue<Unit>? = null
    val stopping get() = latch.count == 0L

    fun stop() {
        latch.countDown()
        networkWait?.offer(Unit)
    }

    // A new run starts only after the previous worker has finished.
    fun reset() { latch = CountDownLatch(1) }

    fun await(ms: Long) {
        val run = latch
        val end = uptimeMillis() + ms
        var remaining = ms
        while (remaining > 0 && !run.await(remaining, TimeUnit.MILLISECONDS)) {
            remaining = end - uptimeMillis()
        }
    }

    fun remaining(deadline: Long) = (deadline - uptimeMillis()).coerceAtLeast(0)

    // Return the original retry deadline on early wake. Each callback can only
    // wake its own wait, even after a restart. There is just one service worker.
    fun awaitNetwork(
        ms: Long,
        ready: () -> Boolean = { true },
        listen: (wake: () -> Unit) -> AutoCloseable?
    ): Long? {
        val end = uptimeMillis() + ms
        // Coalesce duplicate hints, retaining one that arrives during a stale check.
        val pulse = ArrayBlockingQueue<Unit>(1)
        networkWait = pulse
        try {
            // Publish first so stop either sees this wait or has already set stopping.
            if (stopping) return null
            listen { pulse.offer(Unit) }.use {
                while (!stopping) {
                    val left = remaining(end)
                    if (left == 0L) return null
                    if (pulse.poll(left, TimeUnit.MILLISECONDS) == null) continue
                    if (!stopping && ready()) return end
                }
                return null
            }
        } finally {
            networkWait = null
        }
    }
}
