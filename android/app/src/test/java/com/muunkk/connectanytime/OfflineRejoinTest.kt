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
import java.util.PriorityQueue
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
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

/** The real service through hours without a network, in virtual time: its queue runs on this
 *  thread, and JNI, the tunnel and the network list are stubs. Nothing leaves the machine.
 *  With [World.hideOffline] Android also lists a network it can't describe, so the service
 *  never treats the phone as offline and retries on its full schedule: the reference here. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [35], shadows = [OfflineRejoinTest.Bridge::class,
    OfflineRejoinTest.Sessions::class, OfflineRejoinTest.Tun::class, OfflineRejoinTest.Networks::class])
class OfflineRejoinTest {
    enum class Kind { Internet, Unvalidated, NoInternet, Unreadable }
    enum class Server { Up, Silent, Refuses }
    /** A try at rejoining. [network]: one was up, so only these could have worked. */
    data class Try(val at: Long, val network: Boolean, val result: Int)

    class World(val hideOffline: Boolean = false, val offlineTryMs: Long = 0) {
        private class Item(val at: Long, val order: Long, val queued: Boolean, val run: () -> Unit)
        private val items = PriorityQueue<Item>(compareBy({ it.at }, { it.order }))
        private var order = 0L
        val now get() = SystemClock.uptimeMillis()
        val tries = ArrayList<Try>()
        val states = ArrayList<Pair<Long, String>>()
        var logins = 0
        var created = 0
        var network: Kind? = Kind.Internet
        var server = Server.Up
        var session = true
        var callback: NetworkCallback? = null
        var link: NativeBridge.Callbacks? = null
        val endRun = LinkedBlockingQueue<Int>()
        @Volatile var running = false
        /** A rejoin worked, so the task that made it starts OpenConnect's thread. */
        var starting = false
        val started = Semaphore(0)
        private val reported = Semaphore(0)
        private val driver = Thread.currentThread()
        private var runEnd = 0

        @Synchronized fun add(delay: Long, queued: Boolean, run: () -> Unit) {
            items.add(Item(now + delay, order++, queued, run))
            if (Thread.currentThread() !== driver) reported.release()
        }
        @Synchronized private fun next(until: Long, queued: Boolean): Item? {
            val item = items.filter { it.at <= until && (queued || !it.queued) }.minWithOrNull(compareBy({ it.at }, { it.order }))
            return item?.also(items::remove)
        }
        /** Runs what's due in the next [ms]; only the outside world while the queue is busy. */
        fun advance(ms: Long, queued: Boolean = true) {
            val end = now + ms
            while (true) {
                val item = next(end, queued) ?: break
                if (item.at > now) ShadowSystemClock.advanceBy(Duration.ofMillis(item.at - now))
                item.run()
                if (starting && queued) { starting = false; check(started.tryAcquire(10, TimeUnit.SECONDS)) { "no run" } }
                if (queued) shadowOf(Looper.getMainLooper()).idle()
                val state = ConnectApp.state.value.run { "$status/$connected/$error" }
                if (states.lastOrNull()?.second != state) states.add(now to state)
            }
            if (end > now) ShadowSystemClock.advanceBy(Duration.ofMillis(end - now))
        }
        val canConnect get() = network == Kind.Internet && server == Server.Up
        /** OpenConnect's own run ends, on its thread, and reports to the queue. */
        fun endRun(result: Int) {
            if (!running) return
            running = false; runEnd++
            endRun.put(result)
            check(reported.tryAcquire(10, TimeUnit.SECONDS))
        }
        fun endRunIn(ms: Long) { val id = runEnd; add(ms, false) { if (id == runEnd) endRun(-110) } }

        fun callbackSees(kind: Kind?) {
            // Android only reports networks with internet to this callback.
            if (kind == Kind.Internet || kind == Kind.Unvalidated) {
                callback?.onAvailable(NET); callback?.onLinkPropertiesChanged(NET, LinkProperties())
            } else callback?.onLost(NET)
        }
        /** The network changes now; the callback comes [after] ms later, or never. */
        fun change(kind: Kind?, after: Long?) {
            network = kind
            if (after != null) add(after, false) { callbackSees(kind) }
            if (kind == null && running) endRunIn(EARLY_END)
        }
    }

    /** The service's queue, run by [World.advance]. */
    class VirtualQueue(private val world: World) : AbstractExecutorService(), ScheduledExecutorService {
        private var shut = false
        inner class Job<T>(call: Callable<T>, var at: Long, val every: Long?) : FutureTask<T>(call), ScheduledFuture<T> {
            fun go() {
                if (every == null) return run()
                if (runAndReset() && !shut) { at = world.now + every; world.add(every, true, ::go) }
            }
            override fun getDelay(unit: TimeUnit) = unit.convert(at - world.now, TimeUnit.MILLISECONDS)
            override fun compareTo(other: Delayed) = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
        }
        private fun <T> add(call: Callable<T>, delay: Long, every: Long?) =
            Job(call, world.now + delay, every).also { world.add(delay, true, it::go) }
        override fun execute(command: Runnable) { world.add(0, true, command::run) }
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit) = add({ command.run() }, unit.toMillis(delay), null)
        override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit) = add(callable, unit.toMillis(delay), null)
        override fun scheduleWithFixedDelay(command: Runnable, initial: Long, delay: Long, unit: TimeUnit) =
            add({ command.run() }, unit.toMillis(initial), unit.toMillis(delay))
        override fun scheduleAtFixedRate(command: Runnable, initial: Long, period: Long, unit: TimeUnit) =
            scheduleWithFixedDelay(command, initial, period, unit)
        override fun shutdown() { shut = true }
        override fun shutdownNow() = emptyList<Runnable>().also { shut = true }
        override fun isShutdown() = shut
        override fun isTerminated() = shut
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = shut
    }

    @Implements(NativeBridge::class, isInAndroidSdk = false)
    class Bridge {
        companion object { @JvmStatic @Implementation fun __staticInitializer__() {} }
        @Implementation fun setNetwork(handle: Long) {}
        @Implementation fun create(s: ByteArray, u: ByteArray, p: ByteArray, cb: NativeBridge.Callbacks): Long {
            world.link = cb
            return ++world.created + 0L
        }
        @Implementation fun connect(handle: Long): Int { world.logins++; return -1 }
        @Implementation fun resume(handle: Long, saved: Array<String>): Int {
            val at = world.now
            val network = world.network
            val result = when {
                network != Kind.Internet -> { world.advance(world.offlineTryMs, queued = false); -1 }
                world.server == Server.Refuses -> NativeBridge.SESSION_ENDED
                world.server == Server.Silent -> { world.advance(30_000, queued = false); -1 }
                else -> 0
            }
            world.tries.add(Try(at, network != null, result))
            world.starting = result == 0
            return result
        }
        @Implementation fun error(handle: Long) = "unreachable"
        @Implementation fun saved(handle: Long) = arrayOf("https://example.invalid/", "stub", "example.invalid", "", "")
        @Implementation fun config(handle: Long) =
            arrayOf("192.0.2.9", "255.255.255.0", "", "192.0.2.1", "", "", "", "192.0.2.1", "", "", "", "1300")
        @Implementation fun run(handle: Long, fd: Int): Int { world.running = true; world.started.release(); return world.endRun.take() }
        @Implementation fun command(handle: Long, command: Int) {
            val w = world
            if (command != NativeBridge.RECONNECT) w.add(0, false) { w.endRun(-4) }
            else if (w.canConnect) w.link!!.onEvent(NativeBridge.RECONNECTED, config(handle))
            else w.endRunIn(EARLY_END)
        }
        @Implementation fun free(handle: Long) {}
    }

    @Implements(Store::class, isInAndroidSdk = false)
    class Sessions {
        @RealObject lateinit var store: Store
        @Implementation fun session() = if (world.session && store.hasSession) SAVED else null
        @Implementation fun saveSession(s: SavedSession, loginAt: Long?) { store.prefs.edit().putString("session", "stub").commit() }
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

    @Implements(ConnectivityManager::class)
    class Networks : ShadowConnectivityManager() {
        @Implementation override fun registerBestMatchingNetworkCallback(request: NetworkRequest, callback: NetworkCallback, handler: Handler) {
            world.callback = callback
            world.callbackSees(world.network)
        }
        @Implementation override fun unregisterNetworkCallback(callback: NetworkCallback) { if (world.callback === callback) world.callback = null }
        @Implementation override fun getActiveNetwork(): Network? = VPN
        @Implementation override fun getAllNetworks(): Array<Network> =
            listOfNotNull(VPN, NET.takeIf { world.network != null }, ODD.takeIf { world.hideOffline }).toTypedArray()
        @Implementation override fun getNetworkCapabilities(network: Network?): NetworkCapabilities? = when {
            network == VPN -> caps(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.NET_CAPABILITY_INTERNET)
            network != NET || world.network == null || world.network == Kind.Unreadable -> null
            world.network == Kind.NoInternet -> caps(NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            else -> caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN, NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        private fun caps(transport: Int, vararg capabilities: Int) = ShadowNetworkCapabilities.newInstance().apply {
            shadowOf(this).addTransportType(transport)
            capabilities.forEach { shadowOf(this).addCapability(it) }
        }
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
        ConnectVpnService::class.java.getDeclaredField("queue").apply { isAccessible = true }.run {
            (get(service) as ExecutorService).shutdownNow()
            set(service, VirtualQueue(w))
        }
        service.onStartCommand(Intent(ConnectVpnService.AUTOMATIC), 0, 1)
        w.advance(1)
        w.advance(5_000)
        check(w.running && ConnectApp.state.value.connected) { "not connected: ${log()}" }
        w.tries.clear()
        w.script(service)
        controller.destroy()
        w.advance(1); w.advance(1)
        assertFalse(w.running)
        return w
    }
    private fun log() = app.log.state.value

    private fun offlineDay(w: World) = play(w) {
        change(null, 0)
        advance(24 * 3_600_000)
    }

    @Test fun aDayOfflineBuildsNoClientsButTheHalfHourlyOnes() {
        val before = offlineDay(World(hideOffline = true)).tries.size
        val after = offlineDay(World()).tries.size
        println("Rejoins in 24 h offline: $before → $after")
        assertTrue("$before", before > 1_400)
        assertTrue("$after", after in 40..48)
        val log = log()
        for (line in listOf("Network lost", "No network; waiting for one to rejoin the session")) assertEquals(line, 1, log.count { line in it })
        assertTrue(ConnectApp.state.value.error == null)
    }

    @Test fun skipsWhileOfflineButTriesEveryHalfHour() {
        val wait = OfflineWait()
        val half = OfflineWait.ATTEMPT_EVERY_MS
        val steps = listOf(true to 0L, true to 60_000L, true to half - 1, true to half, true to half + 60_000,
            true to 2 * half, false to 2 * half + 1, true to 2 * half + 2).map { (offline, at) -> wait.next(offline, at) }
        assertEquals(listOf(OfflineWait.Step.FirstSkip, OfflineWait.Step.Skip, OfflineWait.Step.Skip, OfflineWait.Step.Attempt,
            OfflineWait.Step.Skip, OfflineWait.Step.Attempt, OfflineWait.Step.Attempt, OfflineWait.Step.FirstSkip), steps)
    }

    /** The network comes back and Android never says so. */
    @Test fun aReturnWithNoCallbackIsTriedOnTheSameSchedule() {
        for (back in 3_600_000L..3_660_000L step 7_000) {
            val (before, after) = listOf(true, false).map { hidden ->
                play(World(hidden)) {
                    change(null, 0); advance(back)
                    change(Kind.Internet, null); val at = now
                    advance(61_000)
                    assertTrue(ConnectApp.state.value.connected)
                    tries.replaceAll { it.copy(at = it.at - at) }
                }.tries.filter { it.network }
            }
            assertEquals(before, after)
            assertTrue("${after[0].at}", after[0].at <= 60_000)
        }
    }

    /** A try takes time to fail, so skipping it moves the schedule, but never past a minute. */
    @Test fun aReturnWithNoCallbackIsTriedWithinAMinute() {
        for (back in 3_600_000L..3_660_000L step 7_000) play(World(offlineTryMs = 1_500)) {
            change(null, 0); advance(back)
            change(Kind.Internet, null); val at = now
            advance(61_500)
            assertTrue(tries.first { it.network }.at - at <= 60_000)
        }
    }

    @Test fun anyNetworkKeepsEveryRetry() {
        for (kind in listOf(Kind.Unvalidated, Kind.NoInternet, Kind.Unreadable)) {
            val (before, after) = listOf(true, false).map { hidden ->
                val w = World(hidden)
                val start = w.now
                play(w) { change(null, 0); advance(3_000_000); change(kind, 0); advance(600_000) }.tries.filter { it.network }.map { it.copy(at = it.at - start) }
            }
            assertEquals(kind.name, before, after)
            assertTrue("$kind ${after.size}", after.size >= 9)
        }
    }

    @Test fun disconnectWhileWaitingEndsAtOnce() {
        val w = play(World()) { service ->
            change(null, 0); advance(3 * 3_600_000)
            assertEquals("Reconnecting…", ConnectApp.state.value.status)
            tries.clear()
            service.onStartCommand(Intent(ConnectVpnService.DISCONNECT), 0, 2)
            advance(0)
            assertEquals("Not connected", ConnectApp.state.value.status)
            assertFalse(app.store.hasSession)
            change(Kind.Internet, 0); advance(120_000)
        }
        assertTrue(w.tries.isEmpty())
    }

    /** Hours of random changes, with callbacks that are late or never come: everything but the
     *  tries that had no network is the same, to the millisecond. */
    @Test fun randomNetworkEventsReconnectExactlyAsTheFullSchedule() {
        var skipped = 0; var compared = 0
        val dump = System.getenv("OFFLINE_REJOIN_TRACE")?.let { File(it).apply { delete() } }
        for (seed in 0 until SEEDS) {
            val (before, after) = listOf(true, false).map { hidden ->
                val w = World(hidden)
                val start = w.now
                play(w) { service -> random(Random(seed), service) }
                w.tries.replaceAll { it.copy(at = it.at - start) }
                w.states.replaceAll { it.first - start to it.second }
                dump?.appendText("$seed\t$hidden\t${w.logins}\t${w.tries}\t${w.states}\t${events()}\n")
                w to events()
            }
            assertEquals("seed $seed", before.first.tries.filter { it.network }, after.first.tries.filter { it.network })
            assertEquals("seed $seed", before.first.states, after.first.states)
            assertEquals("seed $seed", before.second, after.second)
            assertTrue("seed $seed", after.first.tries.size <= before.first.tries.size)
            assertEquals("seed $seed", 0, before.first.logins + after.first.logins)
            skipped += before.first.tries.size - after.first.tries.size
            compared += after.first.tries.count { it.network }
        }
        println("$SEEDS sequences: $compared rejoins with a network identical, $skipped without one skipped")
        assertTrue("$skipped $compared", skipped > SEEDS * 10 && compared > SEEDS * 2)
    }
    /** The Activity log without its times and the lines about each try. */
    private fun events() = log().map { it.drop(15) }.filterNot { line ->
        listOf("Couldn't rejoin", "Trying to rejoin", "No network;").any { it in line }
    }
    private fun World.random(r: Random, service: ConnectVpnService) {
        fun late(): Long? = when (r.nextInt(4)) { 0 -> null; 1 -> r.nextLong(90_000); else -> r.nextLong(300) }
        repeat(25) {
            when (r.nextInt(12)) {
                0, 1, 2, 3 -> change(null, late())
                4, 5, 6 -> change(Kind.Internet, late())
                7 -> change(Kind.entries[r.nextInt(1, 4)], late())
                8 -> server = if (r.nextInt(3) == 0) Server.Silent else Server.Up
                9 -> if (running) endRunIn(r.nextLong(2_000))
                10 -> ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(r.nextLong(4 * 3_600_000)))
                11 -> if (r.nextInt(8) == 0) server = Server.Refuses else if (r.nextInt(12) == 0) session = false
            }
            advance(if (r.nextInt(3) == 0) r.nextLong(3_600_000) else r.nextLong(200_000))
        }
        if (r.nextBoolean()) service.onStartCommand(Intent(ConnectVpnService.DISCONNECT), 0, 2)
        advance(200_000)
    }

    companion object {
        private const val SEEDS = 60
        /** When OpenConnect gives up retrying by itself; its own limit is 30 minutes. */
        private const val EARLY_END = 1_800_000L
        private val NET: Network by lazy { ShadowNetwork.newInstance(42) }
        private val VPN: Network by lazy { ShadowNetwork.newInstance(43) }
        private val ODD: Network by lazy { ShadowNetwork.newInstance(44) }
        private val SAVED = SavedSession("example.invalid", "demo", "test", "stub", "example.invalid", "")
        private lateinit var world: World
    }
}
