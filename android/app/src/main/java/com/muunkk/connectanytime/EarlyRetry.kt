package com.muunkk.connectanytime

import android.net.Network
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Brings the VPN's next try forward when the network it's on starts working, as after you
 *  sign in to a Wi-Fi network: otherwise the VPN sits out a retry wait of up to a minute.
 *
 *  An early try is always a rejoin of the saved session by the app, never a login and never a
 *  reconnect inside OpenConnect's run. That one would send the server a new session key, and if
 *  the server went silent then, nobody could tell which key it holds. A rejoin presents the key
 *  the server has, so it can be cut off at any point: it gives way when the next try is due.
 *  If OpenConnect is retrying by itself, the rejoin starts beside it, and OpenConnect's schedule
 *  isn't touched until the server has shown its certificate. Only then, before the rejoin sends
 *  anything of the session, does OpenConnect's run end ([claim]). If the server then doesn't let
 *  the rejoin in after all, the app keeps to OpenConnect's schedule from there ([waitAfter]).
 *  Everything runs on the service's queue, except [heard], [starting], [settled] and [claim]. */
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
        /** Rejoin now, and again at [due]. */
        fun rejoinEarly(due: Long)
        /** Rejoin beside OpenConnect's run, which goes on unless the server answers before [due]. */
        fun rejoinBeside(due: Long)
    }
    private enum class Phase { Idle, Trying, Sleeping }

    // What OpenConnect's own retry loop is doing.
    private var phase = Phase.Idle
    private var triedAt = 0L
    private var sleepEnds = 0L
    private var nextSleep = STEP_MS
    /** The current try has a TCP connection to the server. Written on OpenConnect's thread. */
    @Volatile private var reached = false
    /** A try got through TLS, so it may have sent a new key that no answer has settled. A rejoin
     *  would present the old one, and OpenConnect the new one: leave it to OpenConnect. */
    @Volatile private var keySent = false

    /** Counts OpenConnect's tries. Written on its thread. */
    @Volatile private var attempt = 0
    /** The try that was the latest when a rejoin started beside it. */
    @Volatile private var besides = 0
    private var paceAfter = STEP_MS

    /** When the network started working, until a later try starts. */
    private var worked = false
    private var answered = false
    private var asked = 0
    private var timer: Future<*>? = null
    private var used = 0
    private var last: Long? = null
    /** The wait after the app's next failed rejoin, once it has taken over from OpenConnect. */
    private var pace: Long? = null
    val tookOver get() = pace != null
    val isSleeping get() = phase == Phase.Sleeping

    /** The network in use went from not working to working, or back. */
    fun network(works: Boolean) {
        forget()
        if (!works || !vpn.waiting) return
        worked = true
        // Nothing can interrupt a DNS lookup that stalls inside OpenConnect, and it would hold
        // up the scheduled try too. So look the name up elsewhere first: no answer, no early
        // try. An answer is then in Android's DNS cache for OpenConnect.
        val id = asked
        vpn.lookUp { if (id == asked) { answered = true; check() } }
    }

    /** On the thread making the try, as it starts. */
    fun starting() { attempt++; reached = false }
    /** On OpenConnect's thread: a log line. Returns the wait it announces, in ms. */
    fun heard(line: String): Long? {
        if (line.startsWith("Connected to HTTPS on ")) keySent = true
        else if (line.startsWith("Connected to ")) reached = true
        return SLEEP.find(line)?.run { groupValues[1].toLong() * 1_000 }
    }
    /** A try started, so it already has whatever the network can do now. */
    fun trying() { phase = Phase.Trying; triedAt = vpn.now(); forget() }
    fun sleeping(ms: Long) {
        phase = Phase.Sleeping; sleepEnds = vpn.now() + ms; nextSleep = minOf(ms + STEP_MS, LONGEST_MS)
        // A try cut off by a reconnect also says this, just before the next one starts.
        check(SETTLE_MS)
    }
    fun rejoining() = forget()
    /** The VPN is back. */
    fun connected() { ended(); forget(); used = 0; pace = null }
    /** Another network: its own reconnect is on its way, and OpenConnect would start afresh. */
    fun changed() { val took = tookOver; connected(); last = null; if (took) pace = STEP_MS }
    /** OpenConnect's run is over, or connected. */
    fun ended() { phase = Phase.Idle }
    /** On the thread that got it: the server's 200, so both sides hold the same key. */
    fun settled() { keySent = false }

    /** On the rejoin's thread, once the server has shown its certificate: whether it may replace
     *  OpenConnect's run. Not if that has moved on: it may be about to succeed, or to send a key. */
    fun claim() = attempt == besides && !reached && !keySent
    /** The run that a rejoin replaced is over. */
    fun takeOver() { pace = paceAfter }
    /** How long to wait after a rejoin that failed, if OpenConnect would still be retrying had an
     *  early try not ended its run: as long as it would have. [hung]: it was cut off where
     *  OpenConnect would have been told to start afresh. */
    fun waitAfter(hung: Boolean): Long? = pace?.let {
        if (hung) { pace = STEP_MS; 0 } else { pace = minOf(it + STEP_MS, LONGEST_MS); it }
    }

    private fun forget() { worked = false; answered = false; asked++; timer?.cancel(false); timer = null }

    /** Try now if that's due, or look again when it may be. */
    fun check(delay: Long = 0) {
        timer?.cancel(false); timer = null
        if (!worked || !answered) return
        if (delay > 0) { timer = vpn.later(delay) { check() }; return }
        if (!vpn.waiting || used >= MOST) return forget()
        val now = vpn.now()
        // When the next try is due without this one.
        val due = when {
            !vpn.running -> vpn.rejoinAt ?: return
            phase == Phase.Idle -> return // one is about to start
            // It got through to the server: let it finish. If it fails, try again then.
            phase == Phase.Trying && reached -> return
            keySent -> return forget()
            phase == Phase.Sleeping -> sleepEnds
            // Still waiting for an answer to a packet sent before the network worked. This is
            // when it's sent again.
            else -> triedAt + (RESENT_MS.firstOrNull { triedAt + it > now } ?: return forget())
        }
        if (due - now <= SOON_MS) return forget()
        val at = last?.plus(APART_MS) ?: now
        if (at > now) { timer = vpn.later(at - now) { check() }; return }
        forget()
        used++; last = now
        if (!vpn.running) return vpn.rejoinEarly(due)
        paceAfter = if (isSleeping) nextSleep else STEP_MS
        besides = attempt
        vpn.rejoinBeside(due)
    }

    private companion object {
        val SLEEP = Regex("^sleep (\\d+)s")
        const val SETTLE_MS = 100L
        const val SOON_MS = 1_000L
        /** A network whose sign-in state flaps gets few extra tries, and never close together. */
        const val APART_MS = 30_000L
        const val MOST = 5
        /** OpenConnect waits this much longer after each failed try, up to a minute. */
        const val STEP_MS = 10_000L
        const val LONGEST_MS = 60_000L
        /** After how long the phone sends an unanswered connection request again. The service
         *  starts a new try after a minute. */
        val RESENT_MS = longArrayOf(1_000, 3_000, 7_000, 15_000, 31_000, 60_000)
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
