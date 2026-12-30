package com.muunkk.connectanytime

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The extra threads that let a session try a host's next address while an earlier one is still
 * unanswered. Shared by all sessions, and separate from their workers, so hosts with dead
 * addresses can't use up session places. With all of them busy, a session tries its addresses
 * one after another. They end with their attempt.
 */
internal class ConnectStagger(private val timer: ScheduledExecutorService) : AutoCloseable {
    private val extra = ThreadPoolExecutor(0, MAX_EXTRA, 0, TimeUnit.SECONDS, SynchronousQueue()) { Thread(it, "Tether proxy connect") }
    fun later(task: () -> Unit): Future<*>? =
        try { timer.schedule(task, DELAY_MS, TimeUnit.MILLISECONDS) } catch (_: RejectedExecutionException) { null }
    fun start(attempts: () -> Unit): Boolean =
        try { extra.execute(attempts); true } catch (_: RejectedExecutionException) { false }
    override fun close() { extra.shutdownNow() }
    companion object {
        /** RFC 8305's recommended Connection Attempt Delay. */
        const val DELAY_MS = 250L
        const val MAX_EXTRA = 64
        const val MAX_EXTRA_PER_SESSION = 3
    }
}

/**
 * One session's connect to the first of [addresses] that answers, in their order. The session's
 * thread tries them one after another. Whenever the newest attempt has gone unanswered for
 * [ConnectStagger.DELAY_MS], an extra thread starts on the next address too (RFC 8305, section 5).
 * The first to connect wins and every other socket is closed.
 */
internal class ConnectRace(private val network: ProxyNetwork, private val port: Int, private val addresses: List<InetAddress>,
    private val stagger: ConnectStagger?, private val register: (Socket) -> Unit) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val open = mutableSetOf<Socket>()
    private val failures = arrayOfNulls<IOException>(addresses.size)
    /** Ends the list early, as a blocked address does. Attempts already under way may still win. */
    private var stop: Exception? = null
    private var next = 0
    private var extra = 0
    private var timer: Future<*>? = null
    private var winner: Socket? = null
    private var done = false

    fun connect(): Socket {
        try {
            attempts()
            lock.withLock {
                while (winner == null && extra > 0) changed.await()
                return winner ?: throw stop ?: failures.lastOrNull { it != null } ?: ProxyFailure()
            }
        } finally { finish(null) }
    }
    /** Closes every socket but [won]. Attempts still to come find it done. */
    private fun finish(won: Socket?): Boolean {
        val losers = lock.withLock {
            if (done) return false
            done = true; winner = won
            timer?.cancel(false)
            changed.signalAll()
            open.filter { it !== won }
        }
        losers.forEach { runCatching { it.close() } }
        return true
    }
    private fun attempts() {
        while (true) {
            val index = take() ?: return
            try {
                val socket = network.connect(addresses[index], port) { socket ->
                    // Creates its descriptor before anything can close it: a socket closed without one
                    // still gets one when it is bound, and nothing closes that.
                    socket.reuseAddress
                    lock.withLock { if (done) { socket.close(); throw ProxyFailure() }; open.add(socket) }
                    register(socket)
                }
                if (!finish(socket)) socket.close()
                return
            } catch (e: IOException) { lock.withLock { failures[index] = e } }
            catch (e: Exception) { lock.withLock { halt(e) } }
        }
    }
    private fun halt(e: Exception) { if (stop == null) stop = e; next = addresses.size }
    /** The next address to try, once it passes the destination policy. */
    private fun take(): Int? = lock.withLock {
        if (done || next == addresses.size) return null
        val address = addresses[next]
        try { if (!allowedDestination(address, phoneOwnsAddress(address))) throw ProxyFailure(2) }
        catch (e: Exception) { halt(e); return null }
        return next++.also { startNextLater() }
    }
    private fun startNextLater() {
        timer?.cancel(false)
        if (next < addresses.size && extra < ConnectStagger.MAX_EXTRA_PER_SESSION) timer = stagger?.later { startNext() }
    }
    private fun startNext(): Unit = lock.withLock {
        if (done || next == addresses.size || extra == ConnectStagger.MAX_EXTRA_PER_SESSION) return
        if (stagger!!.start(::extraAttempts)) extra++ else startNextLater()
    }
    private fun extraAttempts() {
        try { attempts() } finally { lock.withLock { extra--; changed.signalAll() } }
    }
}
