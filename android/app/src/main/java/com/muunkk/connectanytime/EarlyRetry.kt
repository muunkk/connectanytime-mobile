package com.muunkk.connectanytime

import android.net.Network
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Brings the VPN's next try forward when the network it's on starts working, as after you
 *  sign in to a Wi-Fi network: otherwise the VPN sits out a retry wait of up to a minute.
 *
 *  It only moves a try or adds one, always a rejoin of the saved session, never a login.
 *  A try it moved is still made at its old time if the early one hasn't got through by then.
 *  Everything runs on the service's queue, except [heard] and [starting]. */
internal class EarlyRetry(private val vpn: Vpn) {
    interface Vpn {
        /** Down on a network that's up, and no reconnect for a network change is on its way. */
        val waiting: Boolean
        /** OpenConnect is retrying by itself. Otherwise the app waits for its own [rejoinAt]. */
        val running: Boolean
        val rejoinAt: Long?
        fun now(): Long
        fun later(ms: Long, run: () -> Unit): Future<*>
        /** Calls back on the queue once the server's name resolves, or never. */
        fun lookUp(answered: () -> Unit)
        fun reconnect(early: Boolean)
        fun rejoin()
    }
    private enum class Phase { Idle, Trying, Sleeping }

    // What OpenConnect's own retry loop is doing.
    private var phase = Phase.Idle
    private var triedAt = 0L
    private var sleepEnds = 0L
    /** The current try has a TCP connection to the server. Written on OpenConnect's thread. A
     *  reconnect inside its run may then have replaced the session's key, so it isn't cut off. */
    @Volatile var reached = false; private set

    /** When the network started working, until a later try starts. */
    private var workedAt: Long? = null
    private var answered = false
    private var asked = 0
    private var timer: Future<*>? = null
    private var used = 0
    private var last: Long? = null
    /** When OpenConnect would have tried again had an early try not replaced its wait. */
    private var owedAt: Long? = null
    private var owedTimer: Future<*>? = null

    /** The network in use went from not working to working, or back. */
    fun network(works: Boolean) {
        forget()
        if (!works || !vpn.waiting) return
        workedAt = vpn.now()
        // Nothing can interrupt a DNS lookup that stalls inside OpenConnect, and it would hold
        // up the scheduled try too. So look the name up elsewhere first: no answer, no early
        // try. An answer is then in Android's DNS cache for OpenConnect.
        val id = asked
        vpn.lookUp { if (id == asked) { answered = true; check() } }
    }

    /** On the thread making the try, as it starts. */
    fun starting() { reached = false }
    /** On OpenConnect's thread: a log line. Returns the wait it announces, in ms. */
    fun heard(line: String): Long? {
        if (line.startsWith("Connected to ")) reached = true
        return SLEEP.find(line)?.run { groupValues[1].toLong() * 1_000 }
    }
    /** A try started, so it already has whatever the network can do now. */
    fun trying() { phase = Phase.Trying; triedAt = vpn.now(); forget() }
    fun sleeping(ms: Long) {
        phase = Phase.Sleeping; sleepEnds = vpn.now() + ms
        // A try cut off by a reconnect also says this, just before the next one starts.
        check(SETTLE_MS)
        // The early try failed after its replacement was due.
        owedAt?.let { if (it <= vpn.now() + SETTLE_MS) owe(SETTLE_MS) }
    }
    fun rejoining() = forget()
    /** The VPN is back. */
    fun connected() { ended(); forget(); used = 0 }
    /** Another network, or a new run: a network change brings its own reconnect. */
    fun changed() { connected(); last = null }
    /** OpenConnect's run is over. */
    fun ended() { phase = Phase.Idle; owedAt = null; owedTimer?.cancel(false); owedTimer = null }

    private fun forget() { workedAt = null; answered = false; asked++; timer?.cancel(false); timer = null }

    /** Try now if that's due, or look again when it may be. */
    fun check(delay: Long = 0) {
        timer?.cancel(false); timer = null
        val worked = workedAt ?: return
        if (!answered) return
        if (delay > 0) { timer = vpn.later(delay) { check() }; return }
        if (!vpn.waiting || used >= MOST) return forget()
        val now = vpn.now()
        var at = last?.plus(APART_MS) ?: now
        val due = when {
            !vpn.running -> vpn.rejoinAt ?: return
            phase == Phase.Sleeping -> sleepEnds
            phase == Phase.Idle -> return // one is about to start
            // It got through to the server: let it finish. If it fails, try again then.
            reached -> return
            // Still waiting for an answer to a packet sent before the network worked, and the
            // next may be half a minute off. Young tries resend within seconds by themselves.
            else -> { at = maxOf(at, worked + ANSWER_MS, triedAt + YOUNG_MS); null }
        }
        if (due != null && due - now <= SOON_MS) return forget()
        if (at > now) { timer = vpn.later(at - now) { check() }; return }
        forget()
        used++; last = now
        if (!vpn.running) return vpn.rejoin()
        phase = Phase.Idle
        vpn.reconnect(early = true)
        if (due != null) { owedAt = due; owe(due - now) }
    }

    private fun owe(delay: Long) {
        owedTimer?.cancel(false)
        owedTimer = vpn.later(delay, ::repay)
    }
    /** The try an early one replaced is due. */
    private fun repay() {
        if (owedAt == null || (phase == Phase.Trying && reached)) return // still with the server
        owedAt = null
        val now = vpn.now()
        val again = vpn.waiting && when (phase) {
            Phase.Sleeping -> sleepEnds - now > SOON_MS
            Phase.Trying -> now - triedAt >= SOON_MS
            Phase.Idle -> false
        }
        if (again) { phase = Phase.Idle; vpn.reconnect(early = false) }
    }

    private companion object {
        val SLEEP = Regex("^sleep (\\d+)s")
        const val SETTLE_MS = 100L
        const val SOON_MS = 1_000L
        const val ANSWER_MS = 1_000L
        const val YOUNG_MS = 5_000L
        /** A network whose sign-in state flaps gets few extra tries, and never close together. */
        const val APART_MS = 30_000L
        const val MOST = 5
    }
}

/** Looks a name up on its own thread, one at a time. A lookup that stalls holds up nothing. */
internal class NameLookup {
    private val busy = AtomicBoolean()
    fun start(network: Network, name: String, answered: () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        Thread({
            val found = try { network.getAllByName(name).isNotEmpty() } catch (_: Exception) { false } finally { busy.set(false) }
            if (found) answered()
        }, "connectanytime.lookup").apply { isDaemon = true }.start()
    }
}
