package com.muunkk.connectanytime

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** One blocking connect. The service keeps the deadline executor alive until connect returns. */
internal class LoginDeadline(
    private val executor: ScheduledExecutorService,
    private val sessionLock: Any,
    private val uptime: () -> Long,
    private val current: () -> Boolean,
    private val abortBeforePassword: () -> Boolean,
    private val cancelLogin: () -> Unit,
) {
    private val start = uptime()
    private var timer: ScheduledFuture<*>? = null
    private var timedOut = false

    init {
        synchronized(sessionLock) { schedule(20_000) }
    }

    private fun schedule(delay: Long) {
        timer = executor.schedule({ checkDeadline() }, delay, TimeUnit.MILLISECONDS)
    }

    private fun checkDeadline() = synchronized(sessionLock) {
        if (timer == null || !current()) return@synchronized
        val aborted = abortBeforePassword()
        val remaining = 180_000 - (uptime() - start)
        // Once answered or stopped, native login can't become idle again. A late
        // first callback must still check the short deadline before the long one.
        if (!aborted && remaining > 0) {
            schedule(remaining)
        } else {
            if (!aborted) {
                timedOut = true
                cancelLogin()
            }
            schedule(1_000)
        }
    }

    // Serialize with rearming, including a callback already waiting for the lock.
    fun finish(): Boolean = synchronized(sessionLock) {
        timer?.cancel(false)
        timer = null
        timedOut
    }
}
