package com.muunkk.connectanytime

import android.content.Intent
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowSystemClock

/** The real service on networks that carry nothing until someone signs in, in virtual time: its
 *  queues run on this thread, and OpenConnect, DNS and the networks are models. Nothing leaves
 *  the machine. With [World.main] Android never says that a network works, so the service only
 *  has its schedule, as before it listened for that: the reference here. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35], shadows = [EarlyRetryTest.Bridge::class, EarlyRetryTest.Sessions::class,
    EarlyRetryTest.Tun::class, EarlyRetryTest.Networks::class, EarlyRetryTest.Lookup::class, EarlyRetryTest.Trust::class])
class EarlyRetryTest {
    enum class Portal { Refuses, Drops }
    enum class Step { Connected, Lookup, Dialing, Reached, Sleeping }
    /** A try to get the session back: a reconnect inside OpenConnect's run, or a rejoin by the app. */
    data class Try(val at: Long, val kind: String)

    class World(val main: Boolean = false, val portal: Portal = Portal.Refuses) {
        private class Item(val at: Long, val order: Long, val queued: Boolean, val run: () -> Unit)
        private val items = ArrayList<Item>()
        private var order = 0L
        private val driver = Thread.currentThread()
        private val reported = Semaphore(0)
        val started = Semaphore(0)
        var starting = false
        var launching = false
        val driving get() = Thread.currentThread() === driver
        val now get() = SystemClock.uptimeMillis()

        // What happened.
        val tries = ArrayList<Try>()
        val commands = ArrayList<Long>()
        /** What each reconnect command interrupted. */
        val cuts = ArrayList<Pair<Long, Step>>()
        /** What an early try ended. */
        val ended = ArrayList<Step>()
        val states = ArrayList<Pair<Long, String>>()
        var logins = 0; var lookups = 0; var refused = 0; var down = 0L
        private var downSince: Long? = null

        // The world.
        var net: Network? = WIFI
        /** The network carries traffic; Android's opinion of that is [report]ed separately. */
        var works = true
        var serverUp = true
        var dnsStalls = false
        var handshake = 200L
        /** Until then the server accepts connections and says nothing, or with [silentAfterTls]
         *  finishes TLS and never handles the request. */
        var silentUntil = 0L
        var silentAfterTls = false
        /** The server ends the session when it refuses a key. */
        var strict = false
        /** Whether the certificate that a rejoin beside OpenConnect sees is good. */
        var trusted = true
        /** The server closes that many of its connections right after TLS. OpenConnect connects
         *  once more by itself, and asks about the certificate again. */
        var drops = 0
        /** The key each request beside OpenConnect's run presented, and good certificates refused. */
        val presented = ArrayList<Int>()
        var rejected = 0
        private var gone = false
        /** OpenConnect sent a new key that the server never handled, and will present it again. */
        private var unresolved = false
        private var said = true
        var callback: NetworkCallback? = null
        /** The server's current key for the session. A reconnect inside OpenConnect's run replaces
         *  it; a rejoin presents the saved one (Vendor/tests/strap-cookie-test.c). */
        var key = 0
        var savedKey = 0

        @Synchronized fun add(delay: Long, queued: Boolean, run: () -> Unit) {
            items.add(Item(now + delay, order++, queued, run))
            if (Thread.currentThread() !== driver) reported.release()
        }
        @Synchronized private fun next(until: Long, queued: Boolean): Item? =
            items.filter { it.at <= until && (queued || !it.queued) }.minWithOrNull(compareBy({ it.at }, { it.order }))?.also(items::remove)
        /** Runs what's due in the next [ms]. While the service's queue is busy, only everything else. */
        fun advance(ms: Long, queued: Boolean = true, until: () -> Boolean = { false }) {
            val end = now + ms
            while (!until()) {
                val item = next(end, queued)
                if (item == null) { if (end > now) ShadowSystemClock.advanceBy(Duration.ofMillis(end - now)); return }
                if (item.at > now) ShadowSystemClock.advanceBy(Duration.ofMillis(item.at - now))
                item.run()
                if (launching) { launching = false; check(launched.tryAcquire(10, TimeUnit.SECONDS)) { "no rejoin" } }
                if (starting && queued) { starting = false; check(started.tryAcquire(10, TimeUnit.SECONDS)) { "no run" } }
                if (queued) shadowOf(Looper.getMainLooper()).idle()
                note()
            }
        }
        private fun note() {
            val s = ConnectApp.state.value
            val text = "${s.status}/${s.error}"
            if (states.lastOrNull()?.second != text) states.add(now to text)
            if (s.connected) { downSince?.let { down += now - it }; downSince = null } else if (downSince == null) downSince = now
        }
        fun settle() { downSince?.let { down += now - it }; downSince = now }

        /** Android reports whether the network in use works. */
        fun report(valid: Boolean = works) { said = valid; net?.let { callback?.onCapabilitiesChanged(it, caps(valid && !main)) } }
        fun join(n: Network?, works: Boolean, valid: Boolean = works) {
            val old = net
            net = n; this.works = works && n != null; said = valid
            if (old != n && step == Step.Connected && running) lose()
            if (n == null) { if (old != null) callback?.onLost(old) } else announce(n)
        }
        fun announce(n: Network) { callback?.run { onAvailable(n); onCapabilitiesChanged(n, caps(said && !main)); onLinkPropertiesChanged(n, LinkProperties()) } }
        fun signIn(after: Long = 0) { works = true; if (after == 0L) report() else add(after, false) { report() } }

        // OpenConnect's retry loop, as ssl_reconnect and openconnect_mainloop run it.
        var link: NativeBridge.Callbacks? = null
        val endRun = LinkedBlockingQueue<Int>()
        @Volatile var running = false
        var step = Step.Connected
        private var turn = 0
        private var interval = 10L
        private var left = 1_800L
        private var paused = false
        private fun soon(ms: Long, run: () -> Unit) { val t = ++turn; add(ms, false) { if (t == turn && running) run() } }
        fun begin() { unresolved = false; step = Step.Connected; turn++; running = true; paused = false }
        /** The connection is dead; OpenConnect notices after its peer has been quiet a while. */
        fun lose() = soon(20_000) { if (!works || !serverUp || step == Step.Connected) { link!!.onEvent(NativeBridge.RECONNECTING, null); restart() } }
        private fun restart() { interval = 10; left = 1_800; attempt() }
        private fun attempt() {
            tries.add(Try(now, "reconnect")); link!!.onEvent(NativeBridge.ATTEMPT, null)
            step = Step.Lookup
            soon(if (dnsStalls) 25_000 else 10) { if (paused) { paused = false; failed(); restart() } else { step = Step.Dialing; dial(now, 0) } }
        }
        private fun dial(from: Long, i: Int) {
            if (net == null || (!works && portal == Portal.Refuses)) return soon(5, ::sleep)
            if (works && serverUp) return soon(RTT) {
                step = Step.Reached; link!!.onLog("Connected to 192.0.2.1:443".toByteArray())
                if (now < silentUntil) {
                    if (silentAfterTls) { unresolved = true; link!!.onLog("Connected to HTTPS on example.invalid with ciphersuite X".toByteArray()) }
                    return@soon soon(3_600_000, ::sleep) // OpenConnect has no limit
                }
                if (!link!!.verify(arrayOf(), "example.invalid") && trusted) { rejected++; return@soon soon(5, ::sleep) }
                link!!.onLog("Connected to HTTPS on example.invalid with ciphersuite X".toByteArray())
                soon(handshake) { if (works && serverUp && (gone || unresolved)) { refused++; if (strict) gone = true; endRun(-1) } else if (works && serverUp) { key++; step = Step.Connected; link!!.onEvent(NativeBridge.RECONNECTED, CONFIG) } else soon(20_000, ::sleep) }
            }
            if (i == SYN.size) return soon(5, ::sleep)
            soon(from + SYN[i] - now) { dial(from, i + 1) }
        }
        private fun failed() { step = Step.Sleeping; link!!.onEvent(NativeBridge.RECONNECTING, null); link!!.onLog("sleep ${interval}s, remaining timeout ${left}s".toByteArray()) }
        private fun sleep() {
            failed()
            soon(interval * 1_000) { left -= interval; interval = minOf(interval + 10, 60); if (left <= 0) endRun(-110) else attempt() }
        }
        fun pause() {
            commands.add(now); cuts.add(now to step)
            if (step == Step.Lookup && dnsStalls) { paused = true; return } // nothing reads the command yet
            soon(0) { if (step != Step.Connected && step != Step.Sleeping) failed(); restart() }
        }
        /** OpenConnect's run ends, on its thread, and reports to the queue. */
        fun endRun(result: Int) {
            if (!running) return
            running = false; turn++
            endRun.put(result)
            check(reported.tryAcquire(10, TimeUnit.SECONDS))
        }

        // A rejoin beside OpenConnect's run, on its own thread.
        private inner class Side(val handle: Long, val link: NativeBridge.Callbacks) {
            val end = LinkedBlockingQueue<Int>()
            private var over = false
            private var again = false
            private fun soon(ms: Long, run: () -> Unit) = add(ms, false) { if (!over) run() }
            fun finish(result: Int) {
                if (over) return
                over = true; if (side === this) side = null
                end.put(result); check(reported.tryAcquire(10, TimeUnit.SECONDS))
            }
            fun dial(from: Long, i: Int, cookie: Int) {
                if (net == null || (!works && portal == Portal.Refuses)) return soon(5) { finish(-1) }
                if (works && serverUp) return soon(RTT) {
                    link.onLog("Connected to 192.0.2.1:443".toByteArray())
                    if (now < silentUntil && !silentAfterTls) return@soon
                    if (!link.verify(arrayOf(), "example.invalid")) { if (again) rejected++; return@soon finish(-1) }
                    link.onLog("Connected to HTTPS on example.invalid with ciphersuite X".toByteArray())
                    if (drops > 0) {
                        drops--
                        if (again) return@soon finish(-1)
                        again = true
                        return@soon soon(RTT) { dial(now, 0, cookie) }
                    }
                    sent++; presented.add(cookie)
                    if (now < silentUntil) return@soon
                    soon(handshake) {
                        if (!works || !serverUp) return@soon soon(20_000) { finish(-1) }
                        if (cookie != key || gone) { refused++; if (strict) gone = true; finish(NativeBridge.SESSION_ENDED) } else finish(0)
                    }
                }
                if (i < SYN.size) soon(from + SYN[i] - now) { dial(from, i + 1, cookie) } else soon(0) { finish(-1) }
            }
        }
        private var side: Side? = null
        val launched = Semaphore(0)
        /** Rejoins beside a run that got as far as sending the session. */
        var sent = 0
        fun resumeBeside(handle: Long, link: NativeBridge.Callbacks, cookie: Int): Int {
            val s = Side(handle, link)
            side = s
            tries.add(Try(now, "beside"))
            add(0, false) { s.dial(now, 0, cookie) }
            check(reported.tryAcquire()) // that wasn't a report to the queue
            launched.release()
            return s.end.take()
        }
        fun stopSide(handle: Long) = side?.takeIf { it.handle == handle }?.also { s -> add(0, false) { s.finish(-1) } } != null

        // One rejoin by the app, on its queue's thread.
        var stop = false
        fun resume(cookie: Int): Int {
            tries.add(Try(now, "rejoin")); stop = false
            fun wait(ms: Long): Boolean { advance(ms, queued = false) { stop }; return stop }
            if (dnsStalls) { advance(25_000, queued = false); if (stop) return -1 }
            val from = now; var i = 0
            while (true) {
                if (net == null || (!works && portal == Portal.Refuses)) { wait(5); return -1 }
                if (works && serverUp) break
                if (i == SYN.size || wait(from + SYN[i++] - now)) return -1
            }
            if (wait(RTT)) return -1
            link!!.onLog("Connected to 192.0.2.1:443".toByteArray())
            if (now < silentUntil) { wait(3_600_000); return -1 }
            val cut = wait(handshake)
            if (!works || !serverUp) { if (!cut) wait(20_000); return -1 }
            if (cookie != key || gone) { refused++; if (strict) gone = true; return NativeBridge.SESSION_ENDED }
            if (cut) return -1
            return 0
        }
    }

    /** One of the service's queues, run by [World.advance]. */
    class VirtualQueue(private val world: World, private val queued: Boolean) : ScheduledThreadPoolExecutor(1) {
        private var shut = false
        inner class Job<T>(call: Callable<T>, var at: Long, val every: Long?) : FutureTask<T>(call), ScheduledFuture<T> {
            fun go() {
                if (every == null) return run()
                if (runAndReset() && !shut) { at = world.now + every; world.add(every, queued, ::go) }
            }
            override fun getDelay(unit: TimeUnit) = unit.convert(at - world.now, TimeUnit.MILLISECONDS)
            override fun compareTo(other: Delayed) = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
        }
        private fun <T> add(call: Callable<T>, delay: Long, every: Long?) =
            Job(call, world.now + delay, every).also { world.add(delay, queued, it::go) }
        override fun execute(command: Runnable) { world.add(0, queued, command::run) }
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit) = add({ command.run() }, unit.toMillis(delay), null)
        override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit) = add(callable, unit.toMillis(delay), null)
        override fun scheduleWithFixedDelay(command: Runnable, initial: Long, delay: Long, unit: TimeUnit) =
            add({ command.run() }, unit.toMillis(initial), unit.toMillis(delay))
        override fun scheduleAtFixedRate(command: Runnable, initial: Long, period: Long, unit: TimeUnit) =
            scheduleWithFixedDelay(command, initial, period, unit)
        override fun shutdown() { shut = true }
        override fun shutdownNow() = ArrayList<Runnable>().also { shut = true }
        override fun isShutdown() = shut
        override fun isTerminated() = shut
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = shut
    }

    @Implements(NativeBridge::class, isInAndroidSdk = false)
    class Bridge {
        companion object { @JvmStatic @Implementation fun __staticInitializer__() {}; var handles = 0L; val links = java.util.concurrent.ConcurrentHashMap<Long, NativeBridge.Callbacks>() }
        @Implementation fun setNetwork(handle: Long) {}
        @Implementation fun create(s: ByteArray, u: ByteArray, p: ByteArray, cb: NativeBridge.Callbacks): Long { val h = ++handles; links[h] = cb; if (cb.javaClass.declaredFields.any { it.type.simpleName == "Beside" && it.apply { isAccessible = true }.get(cb) != null }) world.launching = true else world.link = cb; return h }
        @Implementation fun connect(handle: Long): Int { world.logins++; return -1 }
        @Implementation fun resume(handle: Long, saved: Array<String>): Int =
            if (world.driving) world.resume(saved[1].toInt()) else world.resumeBeside(handle, links[handle]!!, saved[1].toInt())
        @Implementation fun abortBeforePassword(handle: Long) = false
        @Implementation fun error(handle: Long) = "unreachable"
        @Implementation fun saved(handle: Long) = arrayOf("https://example.invalid/", "${world.key}", "example.invalid", "", "")
        /** The service asks for this just before each run. */
        @Implementation fun config(handle: Long): Array<String> { world.starting = true; return CONFIG }
        @Implementation fun run(handle: Long, fd: Int): Int { world.link = links[handle]; world.begin(); world.started.release(); return world.endRun.take() }
        @Implementation fun command(handle: Long, command: Int) {
            val w = world
            if (w.stopSide(handle)) return
            if (command == NativeBridge.RECONNECT) w.pause() else { w.stop = true; if (w.running && Throwable().stackTrace.any { it.methodName == "claim" }) w.ended.add(w.step); w.add(0, false) { w.endRun(-4) } }
        }
        @Implementation fun free(handle: Long) {}
    }

    @Implements(Store::class, isInAndroidSdk = false)
    class Sessions {
        @RealObject lateinit var store: Store
        @Implementation fun session() = if (store.hasSession) SavedSession("example.invalid", "demo", "test", "${world.savedKey}", "example.invalid", "") else null
        @Implementation fun saveSession(s: SavedSession, loginAt: Long?) {
            world.savedKey = s.cookie.toInt(); store.prefs.edit().putString("session", "stub").commit()
        }
    }

    @Implements(VpnService.Builder::class)
    class Tun {
        @RealObject lateinit var self: VpnService.Builder
        @Implementation fun addRoute(a: InetAddress, n: Int) = self
        @Implementation fun addRoute(a: String, n: Int) = self
        @Implementation fun addAddress(a: InetAddress, n: Int) = self
        @Implementation fun addAddress(a: String, n: Int) = self
        @Implementation fun addDnsServer(a: String) = self
        @Implementation fun establish(): ParcelFileDescriptor? =
            ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_WRITE)
    }

    @Implements(className = "com.muunkk.connectanytime.NameLookup", isInAndroidSdk = false)
    class Lookup {
        @Implementation fun start(network: Network, name: String, answered: () -> Unit) {
            val w = world
            assertEquals("example.invalid", name)
            w.lookups++
            if (!w.dnsStalls) w.add(20, false) { if (w.works && w.net == network) answered() }
        }
    }

    @Implements(PlatformTrust::class, isInAndroidSdk = false)
    class Trust { @Implementation fun verify(chain: Array<ByteArray>, hostname: String) = world.trusted }

    @Implements(ConnectivityManager::class)
    class Networks : ShadowConnectivityManager() {
        private fun listen(callback: NetworkCallback) { world.callback = callback; world.net?.let(world::announce) }
        @Implementation(minSdk = 31) override fun registerBestMatchingNetworkCallback(request: NetworkRequest, callback: NetworkCallback, handler: Handler) = listen(callback)
        @Implementation override fun requestNetwork(request: NetworkRequest, callback: NetworkCallback) = listen(callback)
        @Implementation override fun unregisterNetworkCallback(callback: NetworkCallback) { if (world.callback === callback) world.callback = null }
        @Implementation override fun getActiveNetwork(): Network? = world.net
        @Implementation override fun getAllNetworks(): Array<Network> = listOfNotNull(world.net).toTypedArray()
        @Implementation override fun getNetworkCapabilities(network: Network?): NetworkCapabilities? = if (network == null) null else caps(false)
    }

    private val app = ApplicationProvider.getApplicationContext<ConnectApp>()

    /** Connects by rejoining the saved session, plays [script], and stops the service. */
    private fun play(w: World, script: World.(ConnectVpnService) -> Unit): World {
        world = w
        app.log.clear()
        app.store.prefs.edit().clear().putString("user", "demo").putString("server", "example.invalid")
            .putString("session", "stub").commit()
        val controller = Robolectric.buildService(ConnectVpnService::class.java).create()
        val service = controller.get()
        for (name in listOf("queue", "deadlines")) ConnectVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }.run {
            (get(service) as ExecutorService).shutdownNow()
            set(service, VirtualQueue(w, queued = name == "queue"))
        }
        service.onStartCommand(Intent(ConnectVpnService.AUTOMATIC), 0, 1)
        w.advance(5_000)
        check(w.running && ConnectApp.state.value.connected) { "not connected: ${log()}" }
        w.tries.clear(); w.commands.clear(); w.cuts.clear(); w.down = 0
        w.script(service)
        w.settle()
        controller.destroy()
        w.advance(1); w.advance(1)
        assertFalse(w.running)
        assertEquals(0, w.logins)
        return w
    }
    private fun log() = app.log.state.value
    private fun early() = log().count { "The network works now" in it }
    private fun World.untilConnected(limit: Long = 100_000): Long {
        val from = now
        advance(limit) { ConnectApp.state.value.connected }
        assertTrue("${log()}", ConnectApp.state.value.connected)
        return now - from
    }
    /** Joins a network with a sign-in page and lets the join's own reconnect go out. */
    private fun World.joinPortal() { join(CAFE, works = false); advance(2_100) }
    /** The app is waiting to rejoin: OpenConnect's own run ended. */
    private fun World.endRunNow() { endRun(-110); advance(100) }

    @Test fun signingInReconnectsAtOnceInsteadOfAfterTheWait() {
        val waits = ArrayList<Pair<Long, Long>>()
        for (portal in Portal.entries) for (at in listOf(18_000L, 43_000L, 73_000L, 103_000L)) {
            val (before, after) = listOf(true, false).map { main ->
                var took = 0L
                val w = play(World(main, portal)) { joinPortal(); advance(at); signIn(); took = untilConnected() }
                assertEquals("$portal $at", if (main) 0 else 1, early())
                took to w
            }
            waits += before.first to after.first
            println("$portal, signed in after ${(at + 2_100) / 1000} s: ${before.first} → ${after.first} ms, " +
                "tries ${before.second.tries.size} → ${after.second.tries.size}")
            assertTrue("$portal $at ${after.first}", after.first <= 400)
            assertTrue(after.second.tries.size <= before.second.tries.size + 1)
        }
        assertTrue("$waits", waits.maxOf { it.first } > 40_000)
    }

    @Test fun signingInRejoinsAtOnceWhenTheAppIsWaiting() {
        for (at in listOf(8_000L, 20_000L, 45_000L)) {
            val (before, after) = listOf(true, false).map { main ->
                var took = 0L
                play(World(main)) { joinPortal(); endRunNow(); advance(at); signIn(); took = untilConnected() }.let { took to it }
            }
            println("Waiting to rejoin, signed in after ${at / 1000} s: ${before.first} → ${after.first} ms")
            assertTrue("$at ${after.first}", after.first <= 400)
            assertTrue(after.second.tries.size <= before.second.tries.size + 1)
            assertEquals(0, after.second.refused)
        }
    }

    @Test fun joiningAWorkingNetworkReconnectsOnce() {
        for (validAfter in listOf(0L, 300L, 700L, 1_900L, 2_005L, 2_100L, 2_500L, 9_000L)) for (slow in listOf(200L, 4_000L)) for (main in listOf(true, false)) {
            val w = play(World(main)) {
                handshake = slow
                val from = now
                join(CAFE, works = true, valid = validAfter == 0L)
                if (validAfter > 0) { advance(validAfter); report() }
                advance(60_000)
                assertTrue(ConnectApp.state.value.connected)
                commands.replaceAll { it - from }
            }
            assertEquals("$validAfter $slow $main", listOf(2_000L), w.commands)
            assertEquals(1, w.tries.size)
        }
    }

    @Test fun aHealthyConnectionIsLeftAlone() {
        val w = play(World()) { repeat(50) { report(false); advance(500); report(true); advance(7_000) } }
        assertTrue(w.commands.isEmpty() && w.tries.isEmpty() && w.ended.isEmpty())
        assertEquals(0, w.lookups)
    }

    /** One that worked from the start, or that Android repeats, isn't news. */
    @Test fun onlyAChangeCounts() {
        val w = play(World()) {
            serverUp = false; join(CAFE, works = true); advance(15_000)
            commands.clear()
            repeat(30) { report(true); advance(1_000) }
        }
        assertTrue(w.commands.isEmpty() && w.ended.isEmpty())
        assertEquals(0, w.lookups)
    }

    @Test fun aTryThatReachedTheServerIsNeverCutOff() {
        // Ten seconds of TLS, and Android notices the sign-in in the middle.
        val w = play(World(portal = Portal.Drops)) {
            handshake = 10_000; joinPortal(); advance(4_800)
            signIn(after = 6_000); untilConnected()
        }
        assertEquals("${w.cuts}", 1, w.commands.size) // the join's own
        assertEquals(1, w.tries.size)
        assertTrue(w.ended.isEmpty())
        // It fails after all: then the next one doesn't wait.
        val failing = play(World(portal = Portal.Drops)) {
            handshake = 10_000; joinPortal(); advance(4_800)
            signIn(after = 6_000); advance(8_000)
            works = false; advance(3_000); works = true; handshake = 200
            assertTrue(untilConnected() < 21_000)
        }
        assertTrue(failing.cuts.none { it.second == Step.Reached })
    }

    /** An early rejoin that gets nowhere gives way to the scheduled one, on its original time. */
    @Test fun theScheduledTryIsStillMadeOnTime() {
        for (portal in Portal.entries) {
            val (before, after) = listOf(true, false).map { main ->
                play(World(main, portal)) {
                    joinPortal(); endRunNow(); advance(if (portal == Portal.Refuses) 36_000 else 77_000)
                    val from = now
                    works = true; serverUp = false; report(); advance(100)
                    if (portal == Portal.Refuses) works = false // it was a false alarm
                    advance(75_000)
                    tries.removeAll { it.at < from }; tries.replaceAll { it.copy(at = it.at - from) }
                }.tries
            }
            println("$portal: $before → $after")
            assertEquals("$portal", before.first().at, after[1].at)
            assertTrue(after[0].at <= 1_000)
        }
        // The same inside OpenConnect's run, in its fourth wait.
        val (before, after) = listOf(true, false).map { main ->
            play(World(main)) {
                joinPortal(); advance(63_000)
                val from = now
                works = true; serverUp = false; report(); advance(100); works = false
                advance(40_000)
                tries.removeAll { it.at < from }; tries.replaceAll { it.copy(at = it.at - from) }
            }.tries
        }
        println("In the run: $before → $after")
        assertTrue(after.any { it.at in before.first().at - 1_000..before.first().at + 100 })
    }

    @Test fun anotherNetworkDoesNotWaitForAnEarlyRejoin() {
        for (main in listOf(true, false)) play(World(main, Portal.Drops)) {
            joinPortal(); endRunNow(); advance(77_000)
            var changed = 0L
            add(1_000, false) { changed = now; serverUp = true; join(WIFI, works = true) }
            serverUp = false; signIn(); advance(100) // would hang until the scheduled try, 18 s off
            val hung = tries.last()
            untilConnected()
            assertEquals(!main, hung.at > changed - 1_100)
            assertTrue("$main ${now - changed}", now - changed in 2_000..2_300)
            assertEquals(0, refused)
        }
    }

    /** An early try that reaches a server which is slow to answer, or never does, gives way to
     *  the scheduled one: the VPN is back no later than with the schedule alone. And it never
     *  leaves the server's key in doubt, which would need a login if the server ends the session
     *  over a wrong one. */
    @Test fun aSlowOrSilentServerDoesNotHoldUpTheSchedule() {
        for (ended in listOf(true, false)) for (server in listOf("1000", "3000", "8000", "9500", "12000", "20000", "silent", "silent after TLS")) {
            val back = longArrayOf(0, 0); val tried = intArrayOf(0, 0); var worst = Long.MIN_VALUE; var gaveWay = 0; var refusals = 0
            for (portal in Portal.entries) for (signedIn in 1_000L..74_000L step 3_650) {
                val (before, after) = listOf(true, false).mapIndexed { i, main ->
                    var took = 0L
                    val w = play(World(main, portal)) {
                        strict = true
                        joinPortal(); if (ended) endRunNow(); advance(signedIn)
                        val answer = server.toLongOrNull()
                        if (answer == null) { silentUntil = now + 1_000; silentAfterTls = server != "silent" } else handshake = answer
                        val from = now
                        signIn()
                        // A try of main's that's under way may send a key just as the server goes silent.
                        advance(200_000) { ConnectApp.state.value.connected }
                        took = now - from
                        tries.removeAll { it.at < from }
                    }
                    // Nothing changed, and nothing was sent, before the server showed its certificate.
                    if (!ended && server == "silent") assertTrue("$portal $signedIn", w.ended.isEmpty() && w.sent == 0)
                    if (main) refusals = w.refused else assertTrue("$ended $server $portal $signedIn", w.refused <= refusals)
                    back[i] += took; tried[i] += w.tries.size
                    took to w.tries.size
                }
                worst = maxOf(worst, after.first - before.first)
                if (after.second > before.second) gaveWay++
                assertTrue("$ended $server $portal $signedIn $before $after", after.first <= before.first + 100 && after.second <= before.second + 2)
            }
            println("${if (ended) "Waiting to rejoin" else "In the run"}, server $server: ms to VPN back ${back.map { it / 42 }}, tries ${tried.toList()}, gave way $gaveWay, worst $worst ms later")
            if (server.toLongOrNull() != null) assertTrue(back[1] < back[0]) else assertTrue(gaveWay > 0)
        }
    }

    /** The server is away for a while after the sign-in, so the early try fails and the app has
     *  taken over from OpenConnect: it's back about as soon as OpenConnect would have been. */
    @Test fun anOutageAfterTheEarlyTryKeepsTheSchedule() {
        for (kind in listOf("down", "silent", "silent after TLS")) {
            val late = ArrayList<Long>(); val tried = intArrayOf(0, 0)
            for (portal in Portal.entries) for (signedIn in listOf(3_000L, 21_000L, 43_000L, 75_000L)) for (away in 2_000L..200_000L step 9_000) {
                val (before, after) = listOf(true, false).mapIndexed { i, main ->
                    var took = 0L
                    val w = play(World(main, portal)) {
                        joinPortal(); advance(signedIn)
                        if (kind == "down") { serverUp = false; add(away, false) { serverUp = true } }
                        else { silentUntil = now + away; silentAfterTls = kind != "silent" }
                        val from = now
                        signIn(); took = untilConnected(400_000)
                        tries.removeAll { it.at < from }
                    }
                    tried[i] += w.tries.size
                    took
                }
                late += after - before
                assertTrue("$kind $portal $signedIn $away: $before $after", after <= before + 100)
            }
            late.sort()
            println("Server $kind for a while: later than main by ${late.first()} to ${late.last()} ms, median ${late[late.size / 2]}, average ${late.average().toLong()}, over 5 s later ${late.count { it > 5_000 }} of ${late.size}, tries ${tried.toList()}")
        }
    }

    /** A sign-in page that answers in the server's place gets nothing, and changes nothing. */
    @Test fun aWrongCertificateChangesNothing() {
        for (portal in Portal.entries) {
            val (before, after) = listOf(true, false).map { main ->
                play(World(main, portal)) { trusted = false; joinPortal(); advance(43_000); signIn(); untilConnected() }
            }
            assertEquals(1, after.tries.count { it.kind == "beside" })
            assertTrue(after.sent == 0 && after.ended.isEmpty())
            assertEquals(before.tries.map { it.kind }, after.tries.map { it.kind } - "beside")
            assertTrue("$portal ${before.down} ${after.down}", after.down in before.down - 100..before.down + 100)
        }
    }

    /** The server closes the early rejoin's first connection after TLS. OpenConnect's run is over
     *  by the time the second one asks about the certificate. */
    @Test fun aRejoinThatHasToConnectAgainStillGetsIn() {
        for (portal in Portal.entries) {
            val w = play(World(portal = portal)) {
                joinPortal(); advance(43_000)
                drops = 1; signIn()
                assertTrue(untilConnected() <= 600)
                assertEquals(0, drops)
                assertEquals(listOf(savedKey), presented)
            }
            assertEquals(0, w.rejected + w.refused)
            assertEquals(1, w.ended.size)
            assertEquals(1, w.tries.count { it.kind == "beside" })
            // Twice: then the scheduled try is still made.
            val failing = play(World(portal = portal)) {
                joinPortal(); advance(43_000)
                drops = 2; signIn(); untilConnected()
            }
            assertEquals(0, failing.rejected + failing.refused)
        }
    }

    /** Once an early rejoin has taken over, its run reconnects like any other. */
    @Test fun aRunThatStartedAsAnEarlyRejoinCanReconnect() {
        for (portal in Portal.entries) {
            val w = play(World(portal = portal)) {
                joinPortal(); advance(43_000); signIn(); untilConnected()
                assertEquals(1, ended.size)
                advance(5_000)
                val rejoins = tries.count { it.kind == "rejoin" }
                repeat(3) {
                    join(if (net == WIFI) CAFE else WIFI, works = true)
                    advance(3_000)
                    assertTrue("${log()}", ConnectApp.state.value.connected)
                }
                assertEquals(rejoins, tries.count { it.kind == "rejoin" })
            }
            assertEquals(0, w.rejected + w.refused)
        }
    }

    @Test fun aStalledLookupHoldsUpNothing() {
        val (before, after) = listOf(true, false).map { main ->
            play(World(main)) { joinPortal(); endRunNow(); advance(20_000); val from = now; dnsStalls = true; signIn(); advance(90_000); tries.replaceAll { it.copy(at = it.at - from) } }
        }
        assertEquals(before.tries, after.tries)
        assertEquals(1, after.lookups)
        assertEquals(0, early())
        val (inRun, inRunAfter) = listOf(true, false).map { main ->
            play(World(main)) { joinPortal(); advance(20_000); val from = now; dnsStalls = true; signIn(); advance(90_000); tries.replaceAll { it.copy(at = it.at - from) } }
        }
        assertEquals(inRun.tries, inRunAfter.tries)
    }

    @Test fun flappingAddsFewTriesAndGivesUpAtTheSameTime() {
        for (ended in listOf(false, true)) for (every in listOf(1_000L, 7_000L, 45_000L, 90_000L)) {
            val (before, after) = listOf(true, false).map { main ->
                play(World(main)) {
                    serverUp = false; join(CAFE, works = true, valid = false); advance(2_100)
                    if (ended) endRunNow()
                    val from = now
                    while (now - from < 1_900_000) { report(true); advance(every / 2); report(false); advance(every / 2) }
                    states.replaceAll { it.first - from to it.second }
                } to early()
            }
            println("Flapping every ${every / 1000} s, run ended $ended: tries ${before.first.tries.size} → ${after.first.tries.size}, early ${after.second}")
            // A network that never works for a whole second earns none if a try is under way.
            assertTrue("$every ${after.second}", after.second in (if (every > 1_000) 1 else 0)..5)
            assertTrue(after.first.tries.size <= before.first.tries.size + 4 * after.second)
            val (gaveUp, gaveUpAfter) = listOf(before, after).map { (w, _) -> w.states.last { "/null" !in it.second } }
            assertEquals(gaveUp.second, gaveUpAfter.second)
            assertTrue("$gaveUp $gaveUpAfter", kotlin.math.abs(gaveUp.first - gaveUpAfter.first) <= 60_000)
        }
    }

    @Test fun stoppingEndsEverything() {
        for (ended in listOf(false, true)) for (wait in listOf(0L, 10L, 25L, 150L)) for (action in listOf(ConnectVpnService.DISCONNECT, "revoke")) {
            val w = play(World()) { service ->
                joinPortal(); if (ended) endRunNow(); advance(20_000)
                handshake = 5_000
                signIn(); advance(wait)
                val from = tries.size
                if (action == "revoke") service.onRevoke() else service.onStartCommand(Intent(action), 0, 2)
                advance(10)
                assertEquals("Not connected", ConnectApp.state.value.status)
                report(false); report(true); advance(120_000)
                assertEquals("$ended $wait $action", from, tries.size)
                assertEquals(action == "revoke", app.store.hasSession)
            }
            assertNull(w.callback)
        }
    }

    /** Random networks, sign-ins, outages, flaps, sleep and ended runs, with and without the news
     *  that a network works. */
    @Test fun randomSequencesAgainstTheSchedule() = compareRandom(SEEDS, slow = false)
    /** The same with a server that's often slow to answer, or silent for a while. */
    @Test fun randomSequencesWithASlowServer() = compareRandom(SEEDS / 3, slow = true)

    private fun compareRandom(seeds: Int, slow: Boolean) {
        val sum = LinkedHashMap<String, LongArray>()
        fun add(what: String, before: Number, after: Number) { sum.getOrPut(what) { LongArray(2) }.let { it[0] += before.toLong(); it[1] += after.toLong() } }
        val dump = System.getenv("EARLY_RETRY_TRACE").takeIf { !slow }?.let { File("$it.${android.os.Build.VERSION.SDK_INT}").apply { delete() } }
        var worst = 0L; var most = 0
        for (seed in 0 until seeds) {
            val (before, after) = listOf(true, false).map { main ->
                val portal = Portal.entries[seed % 2]
                val start: Long
                val w = World(main, portal).also { start = it.now }
                play(w) { if (slow) { slowServer(Random(seed + 1_000)); silentAfterTls = seed % 4 < 2 }; random(Random(seed)) }
                if (main) dump?.appendText("$seed ${w.tries.map { it.copy(at = it.at - start) }} ${w.commands.map { it - start }} ${w.states.map { it.first - start to it.second }}\n")
                w to log().toList()
            }
            val (a, b) = before.first to after.first
            if (b.down - a.down > 2_000) System.getenv("EARLY_RETRY_LATE")?.let { f ->
                println("LATE slow $slow seed $seed ${b.down - a.down}")
                for ((n, x) in listOf("main" to before, "new" to after)) File("$f-${android.os.Build.VERSION.SDK_INT}-$slow-$seed-$n").writeText((x.first.tries.map { it.at to "try ${it.kind}" } + x.first.commands.map { it to "RECONNECT" } + x.first.states.map { it.first to it.second }).sortedBy { it.first }.joinToString("\n") { "${it.first} ${it.second}" } + "\n\n" + x.second.joinToString("\n"))
            }
            val extra = after.second.count { "The network works now" in it }
            assertEquals("seed $seed", a.states.last().second, b.states.last().second)
            assertTrue("seed $seed", slow || b.refused <= a.refused)
            // Never a connection that's up, or a try that has reached the server.
            assertTrue("seed $seed ${b.ended}", Step.Connected !in b.ended && Step.Reached !in b.ended)
            assertTrue("seed $seed ${b.tries.size} ${a.tries.size} $extra", b.tries.size <= a.tries.size + 4 * extra)
            worst = maxOf(worst, b.down - a.down); most = maxOf(most, b.tries.size - a.tries.size)
            add("reconnect commands", a.commands.size, b.commands.size)
            add("tries inside OpenConnect", a.tries.count { it.kind == "reconnect" }, b.tries.count { it.kind == "reconnect" })
            add("rejoins by the app", a.tries.count { it.kind == "rejoin" }, b.tries.count { it.kind == "rejoin" })
            add("logins", a.logins, b.logins)
            add("sessions refused", a.refused, b.refused)
            add("cut off after reaching the server", a.cuts.count { it.second == Step.Reached }, b.cuts.count { it.second == Step.Reached })
            add("early tries", 0, extra)
            add("runs ended for an early try", a.ended.size, b.ended.size)
            add("connected, then cut", a.cuts.count { it.second == Step.Connected }, b.cuts.count { it.second == Step.Connected })
            add("seconds down", a.down / 1000, b.down / 1000)
        }
        println("$seeds random sequences${if (slow) ", slow server" else ""}, API ${android.os.Build.VERSION.SDK_INT}: " + sum.entries.joinToString { "${it.key} ${it.value[0]} → ${it.value[1]}" } +
            "; most extra tries $most, most extra time down $worst ms")
        assertTrue(sum.getValue("early tries")[1] > seeds)
        assertTrue("$worst ms later", worst <= 1_000)
        assertTrue(sum.getValue("seconds down").let { it[1] < it[0] })
        assertTrue(sum.getValue("sessions refused").let { it[1] <= it[0] })
        assertTrue(sum.getValue("cut off after reaching the server").let { it[1] <= it[0] })
    }
    private fun World.slowServer(r: Random) {
        var at = 0L
        repeat(60) {
            at += r.nextLong(60_000)
            val silence = r.nextLong(1_000, 40_000); val answer = longArrayOf(200, 1_000, 3_000, 8_000, 20_000)[r.nextInt(5)]
            if (r.nextInt(3) == 0) add(at, false) { silentUntil = now + silence } else add(at, false) { handshake = answer }
        }
    }
    /** Each event has its own time, fixed in advance: however long the service is busy, both runs
     *  live through exactly the same one. */
    private fun World.random(r: Random) {
        var n = 100
        var at = 0L
        fun then(after: Long = 0, run: () -> Unit) = add(at + after, false, run)
        repeat(25) {
            val kind = r.nextInt(14)
            val next = ShadowNetwork.newInstance(++n)
            when (kind) {
                0, 1 -> then { join(next, works = false) }
                2 -> { then { join(next, works = true, valid = false) }; then(r.nextLong(100, 6_000)) { if (net == next) report() } }
                3 -> then { join(next, works = true) }
                4, 5, 6, 7 -> { then { if (net != null) works = true }; then(r.nextLong(3_000)) { report() } }
                8 -> then { works = false; report(); if (step == Step.Connected && running) lose() }
                9 -> repeat(r.nextInt(1, 8)) {
                    then { report(false) }; at += r.nextLong(3_000)
                    then { report(true) }; at += r.nextLong(20_000)
                }
                10 -> then { serverUp = !serverUp; if (!serverUp && step == Step.Connected && running) lose() }
                11 -> then { endRun(-110) }
                12 -> then { join(null, works = false) }
                13 -> {
                    val slept = r.nextLong(4 * 3_600_000); val slow = if (r.nextBoolean()) r.nextLong(100, 6_000) else null
                    then { ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(slept)); slow?.let { handshake = it } }
                }
            }
            at += if (r.nextInt(4) == 0) r.nextLong(400_000) else r.nextLong(40_000)
        }
        val last = ShadowNetwork.newInstance(++n)
        then { serverUp = true; handshake = 200; join(last, works = true) }
        val end = now + at + 200_000
        while (now < end) advance(end - now)
    }

    companion object {
        private const val SEEDS = 150
        private const val RTT = 40L
        /** When a SYN is sent again, after the first. */
        private val SYN = longArrayOf(1_000, 3_000, 7_000, 15_000, 31_000, 63_000, 127_000)
        private val CONFIG get() = arrayOf("192.0.2.9", "255.255.255.0", "", "192.0.2.1", "", "", "", "192.0.2.1", "", "", "", "1300")
        private val WIFI: Network by lazy { ShadowNetwork.newInstance(42) }
        private val CAFE: Network by lazy { ShadowNetwork.newInstance(43) }
        private fun caps(valid: Boolean) = ShadowNetworkCapabilities.newInstance().apply {
            shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            for (c in listOfNotNull(NetworkCapabilities.NET_CAPABILITY_NOT_VPN, NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED.takeIf { valid })) shadowOf(this).addCapability(c)
        }
        private lateinit var world: World
    }
}
