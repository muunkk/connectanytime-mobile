package com.muunkk.connectanytime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class RetryStopSignal(private val uptimeMillis: () -> Long) {
    @Volatile private var latch = CountDownLatch(1)
    val stopping get() = latch.count == 0L

    fun stop() = latch.countDown()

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
}
