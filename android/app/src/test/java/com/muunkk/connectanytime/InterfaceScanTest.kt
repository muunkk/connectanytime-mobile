package com.muunkk.connectanytime

import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

private fun ip(text: String): InetAddress =
    InetAddress.getByAddress(text.split('.').map { it.toInt().toByte() }.toByteArray())
private fun until(what: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!condition()) { assertTrue("Timed out: $what", System.nanoTime() < deadline); Thread.sleep(1) }
}

class SharedScanTest {
    private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    @After fun stop() { pool.shutdownNow() }

    /** Starts [count] callers and returns once each is waiting for a scan. */
    private fun <T> ask(scans: SharedScan<T>, count: Int): List<Future<Result<T>>> {
        val threads = LinkedBlockingQueue<Thread>()
        val asked = List(count) { pool.submit(Callable { threads.put(Thread.currentThread()); runCatching { scans.get() } }) }
        repeat(count) {
            val thread = threads.poll(5, TimeUnit.SECONDS)!!
            until("caller waits") { thread.state == Thread.State.WAITING || thread.state == Thread.State.BLOCKED }
        }
        return asked
    }
    private fun <T> Future<T>.now() = get(5, TimeUnit.SECONDS)

    @Test fun callersOnlyShareAScanThatStartedAfterTheyAsked() {
        val started = LinkedBlockingQueue<Int>()
        val release = List(4) { CountDownLatch(1) }
        val count = AtomicInteger()
        val scans = SharedScan { count.incrementAndGet().also { started.put(it); release[it].await() } }
        val early = ask(scans, 1).single()
        assertEquals(1, started.poll(5, TimeUnit.SECONDS))
        val late = ask(scans, 20)
        assertNull("The scan already running is too old, and only one more is needed after it", started.poll())
        release[1].countDown()
        assertEquals(1, early.now().getOrThrow())
        assertEquals(2, started.poll(5, TimeUnit.SECONDS))
        release[2].countDown()
        late.forEach { assertEquals(2, it.now().getOrThrow()) }
        release[3].countDown()
        assertEquals("Nothing is kept", 3, scans.get())
    }
    @Test fun noCallerEverSeesAnOlderState() {
        val version = AtomicLong(); val loads = AtomicInteger(); val stale = AtomicInteger()
        val scans = SharedScan { loads.incrementAndGet(); version.get().also { Thread.sleep(0, 20_000) } }
        List(32) { pool.submit { repeat(300) { val asked = version.incrementAndGet(); if (scans.get() < asked) stale.incrementAndGet() } } }
            .forEach { it.get(60, TimeUnit.SECONDS) }
        assertEquals(0, stale.get())
        assertTrue("Scans were shared: $loads", loads.get() < 32 * 300)
    }
    @Test fun aFailedScanAnswersNobodyAndFailsOnlyOneCaller() {
        for (always in listOf(false, true)) {
            val started = CountDownLatch(1); val release = CountDownLatch(1); val count = AtomicInteger()
            val scans = SharedScan {
                val n = count.incrementAndGet()
                if (n == 1) { started.countDown(); release.await() } else if (n == 2 || always) throw IOException("scan $n")
                n
            }
            val first = ask(scans, 1).single()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val waiting = ask(scans, 20)
            release.countDown()
            assertEquals(1, first.now().getOrThrow())
            val results = waiting.map { it.now() }
            assertEquals(if (always) 20 else 1, results.count { it.isFailure })
            assertTrue(results.all { it.isFailure || it.getOrThrow() > 2 })
            assertTrue(results.all { it.isSuccess || it.exceptionOrNull() is IOException })
        }
    }
    @Test fun answersMatchTheLookupsTheyReplace() {
        val scan = PhoneInterfaces.scan()
        val all = NetworkInterface.getNetworkInterfaces().toList()
        for (iface in all) for (address in iface.interfaceAddresses) {
            val found = NetworkInterface.getByInetAddress(address.address)
            assertEquals(found != null, scan.nameOf(address.address) != null)
            if (address.address.address.size == 4) assertEquals(found?.name, scan.nameOf(address.address))
            for (prefix in listOf(address.networkPrefixLength.toInt(), 3)) {
                val old = NetworkInterface.getByName(iface.name)?.let { i -> i.isUp && i.interfaceAddresses.any {
                    it.address == address.address && it.networkPrefixLength.toInt() == prefix } } == true
                assertEquals(old, scan.has(iface.name, address.address, prefix))
            }
        }
        assertNull(scan.nameOf(ip("203.0.113.9")))
        assertFalse(scan.has("none0", ip("127.0.0.1"), 8))
    }
}

/** The real listener and sessions over loopback, with the phone's interfaces and each client's address made up. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35], shadows = [TetherProxyTest.ShadowNativeBridge::class,
    TetherAdmissionTest.ShadowInterfaces::class, TetherAdmissionTest.ShadowListener::class,
    TetherAdmissionTest.ShadowVpn::class, TetherAdmissionTest.ShadowAddresses::class])
class TetherAdmissionTest {
    @Implements(PhoneInterfaces::class, isInAndroidSdk = false)
    internal class ShadowInterfaces { @Implementation fun read(): InterfaceScan = source()
        companion object { @Volatile var source: () -> InterfaceScan = { Phone() } } }
    /** Loopback clients all come from 127.0.0.1, so each says which address it stands for. */
    @Implements(className = "com.muunkk.connectanytime.TetherProxy\$Listener", isInAndroidSdk = false)
    internal class ShadowListener {
        @Implementation fun bind(): ServerSocket = object : ServerSocket() {
            override fun accept(): Socket = object : Socket() { override fun getInetAddress(): InetAddress? = peers[getPort()] ?: super.getInetAddress() }
                .also { implAccept(it) }
        }.also { it.reuseAddress = true; it.bind(InetSocketAddress(local, port), 32) }
        companion object { @Volatile var port = 0; val peers = ConcurrentHashMap<Int, InetAddress>() }
    }
    /** Counts the connections that passed every check, and stops them there: nothing leaves this machine. */
    @Implements(Network::class)
    internal class ShadowVpn : ShadowNetwork() {
        @Implementation override fun bindSocket(socket: Socket) { bound.incrementAndGet(); throw IOException("no VPN in tests") }
        companion object { val bound = AtomicInteger() }
    }
    /** The host's version may look names up. */
    @Implements(InetAddresses::class)
    internal class ShadowAddresses { companion object {
        @JvmStatic @Implementation fun isNumericAddress(address: String) = address.all { it.isDigit() || it == '.' }
        @JvmStatic @Implementation fun parseNumericAddress(address: String): InetAddress = ip(address)
    } }

    internal data class Phone(val name: String = "usb0", val address: InetAddress = local, val prefix: Int = 1, val up: Boolean = true,
        val vpn: Boolean = true, val others: Set<InetAddress> = emptySet()) : InterfaceScan {
        override fun nameOf(address: InetAddress) = when {
            address == this.address -> name
            vpn && address == vpnAddress -> "tun0"
            address in others -> "wlan0"
            else -> null
        }
        override fun has(name: String, address: InetAddress, prefix: Int) =
            up && name == this.name && address == this.address && prefix == this.prefix
    }
    private companion object {
        val local = ip("127.0.0.1"); val vpnAddress = ip("10.9.0.1")
        val laptop = ip("10.0.0.2"); val outside = ip("192.0.2.2"); val site = ip("203.0.113.7")
    }
    /** Refused: closed without a reply. Blocked: 403. Passed: 503, as the VPN here goes nowhere. */
    private enum class Reply { Refused, Blocked, Passed }

    private val app get() = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val pool = Executors.newCachedThreadPool { Thread(it, "client").apply { isDaemon = true } }
    private val binding = TetherProxy.Binding("usb0", TetherLink.Usb, local, 1)
    @Volatile private var phone = Phone()
    @Volatile private var present = true
    private lateinit var proxy: TetherProxy

    @Before fun start() {
        app.store.shareWithTether = true; app.store.shareOverHotspot = false; app.store.proxySetup = ProxySetup.Manual
        ShadowInterfaces.source = { phone }; ShadowVpn.bound.set(0); ShadowListener.peers.clear()
        ShadowListener.port = ServerSocket(0, 1, local).use { it.localPort }
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val cm = shadowOf(service.getSystemService(ConnectivityManager::class.java))
        val vpn = ShadowNetwork.newInstance(123)
        cm.addNetwork(vpn, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true))
        cm.setNetworkCapabilities(vpn, ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN) })
        cm.setLinkProperties(vpn, LinkProperties().apply { interfaceName = "tun0" })
        ConnectVpnService::class.java.getDeclaredField("tetherAddress").apply { isAccessible = true }.set(service, vpnAddress.hostAddress)
        proxy = TetherProxy(service, app, ShadowListener.port) { if (present) setOf(binding) else emptySet() }
        rescan(connected = true)
    }
    @After fun stop() {
        proxy.close(); pool.shutdownNow()
        app.store.shareWithTether = false; app.store.proxySetup = ProxySetup.Manual
    }
    private fun rescan(connected: Boolean) {
        proxy.state(connected, !connected)
        TetherProxy::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }.invoke(proxy)
    }
    private fun Any.field(name: String): Any = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)!!
    private val sessions get() = proxy.field("sessions") as Set<*>
    private val unchecked get() = ((proxy.field("listeners") as Map<*, *>).values.single()!!.field("unchecked") as Collection<*>).size
    private fun connect(peer: InetAddress = laptop) = Socket().apply {
        bind(InetSocketAddress(local, 0)); ShadowListener.peers[localPort] = peer
        soTimeout = 10_000; connect(InetSocketAddress(local, ShadowListener.port), 5000)
    }
    private fun ask(peer: InetAddress = laptop, to: InetAddress = site): Future<Reply> =
        pool.submit(Callable { connect(peer).use { request(it, to) } })
    private fun request(client: Socket, to: InetAddress = site): Reply {
        val reply = try {
            client.getOutputStream().write("CONNECT ${to.hostAddress}:443 HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            client.getInputStream().readBytes().toString(Charsets.US_ASCII)
        } catch (e: SocketTimeoutException) { throw e } catch (e: IOException) { "" }
        return when { reply.isEmpty() -> Reply.Refused; " 403 " in reply -> Reply.Blocked; " 503 " in reply -> Reply.Passed; else -> error(reply) }
    }
    /** A session closes its client's socket just before it leaves the set, so a client can see its reply end first. */
    private fun awaitSessions(count: Int) = until("$count sessions") { sessions.size == count }
    private fun List<Future<Reply>>.replies() = map { it.get(15, TimeUnit.SECONDS) }
    /** The first scan reads the phone, then waits for [release]. Later ones take [laterMs]. */
    private inner class SlowScan(laterMs: Long = 0) {
        val started = CountDownLatch(1); val release = CountDownLatch(1); val scans = AtomicInteger()
        init { ShadowInterfaces.source = {
            val seen = phone
            if (scans.incrementAndGet() == 1) { started.countDown(); release.await() } else Thread.sleep(laterMs)
            seen
        } }
        fun awaitStart() = assertTrue(started.await(5, TimeUnit.SECONDS))
    }

    @Test fun aLinkThatChangesMidScanRefusesEveryoneWhoArrivedAfterIt() {
        val changes = listOf<(Phone) -> Phone>({ it.copy(name = "gone0") }, { it.copy(up = false) },
            { it.copy(prefix = 2) }, { it.copy(address = ip("127.0.0.9")) }, { it.copy(others = setOf(laptop)) })
        for (change in changes) {
            phone = Phone(); ShadowVpn.bound.set(0)
            val slow = SlowScan()
            val early = ask(); slow.awaitStart()
            phone = change(phone)
            val late = List(12) { ask() }
            until("clients wait") { unchecked == 13 }
            assertTrue(late.none { it.isDone })
            slow.release.countDown()
            assertEquals(List(12) { Reply.Refused }, late.replies())
            // Its scan began after it arrived, as main's would have.
            assertEquals(Reply.Passed, early.get(5, TimeUnit.SECONDS))
            assertEquals(1, ShadowVpn.bound.get())
        }
    }
    @Test fun removingTheBindingClosesWaitingClientsWithoutWaitingForTheScan() {
        val slow = SlowScan()
        val clients = List(12) { ask() }
        slow.awaitStart(); until("clients wait") { unchecked == 12 }
        present = false
        rescan(connected = true)
        assertEquals(List(12) { Reply.Refused }, clients.replies())
        assertThrows(ConnectException::class.java) { connect() }
        slow.release.countDown()
        Thread.sleep(50)
        assertTrue(sessions.isEmpty()); assertEquals(0, ShadowVpn.bound.get())
    }
    @Test fun stoppingClosesWaitingClientsWithoutWaitingForTheScan() {
        val slow = SlowScan()
        val clients = List(12) { ask() }
        slow.awaitStart(); until("clients wait") { unchecked == 12 }
        pool.submit { proxy.close() }.get(2, TimeUnit.SECONDS)
        assertEquals(List(12) { Reply.Refused }, clients.replies())
        slow.release.countDown()
        Thread.sleep(50)
        assertTrue(sessions.isEmpty()); assertEquals(0, ShadowVpn.bound.get())
    }
    @Test fun aReconnectClosesWaitingClientsKeepsSessionsAndResumes() {
        app.store.proxySetup = ProxySetup.Automatic
        connect().use { live ->
            awaitSessions(1)
            val slow = SlowScan()
            val clients = List(12) { ask() }
            slow.awaitStart(); until("clients wait") { unchecked == 12 }
            rescan(connected = false)
            assertEquals(List(12) { Reply.Refused }, clients.replies())
            assertThrows(ConnectException::class.java) { connect() }
            rescan(connected = true)
            slow.release.countDown()
            assertEquals(List(12) { Reply.Passed }, List(12) { ask() }.replies())
            awaitSessions(1)
            assertEquals(Reply.Passed, request(live))
        }
    }
    @Test fun scanFailuresNeverAllowAClientOrRefuseMoreThanOneEach() {
        val scans = AtomicInteger(); val failed = AtomicInteger()
        for (every in listOf(2, 3, 5, 9)) repeat(5) {
            scans.set(0); failed.set(0); ShadowVpn.bound.set(0)
            ShadowInterfaces.source = {
                Thread.sleep(1)
                if (scans.incrementAndGet() % every == 0) { failed.incrementAndGet(); throw IOException("scan") }
                phone
            }
            List(20) { ask() }.replies()
            assertTrue("${ShadowVpn.bound} passed, $failed scans failed", 20 - ShadowVpn.bound.get() <= failed.get())
        }
        ShadowVpn.bound.set(0)
        ShadowInterfaces.source = { throw IOException("scan") }
        assertEquals(List(20) { Reply.Refused }, List(20) { ask() }.replies())
        assertEquals(0, ShadowVpn.bound.get())
    }
    @Test fun oneFailedScanDoesNotRefuseTheClientsWaitingForIt() {
        val slow = SlowScan(); val source = ShadowInterfaces.source
        ShadowInterfaces.source = { if (slow.scans.get() == 1) { slow.scans.incrementAndGet(); throw IOException("scan") } else source() }
        val first = ask(); slow.awaitStart()
        val waiting = List(20) { ask() }
        until("clients wait") { unchecked == 21 }
        slow.release.countDown()
        assertEquals(Reply.Passed, first.get(5, TimeUnit.SECONDS))
        assertEquals(List(20) { Reply.Passed }, waiting.replies())
    }
    @Test fun disallowedPeersInABurstAreRefusedAloneAndShareTheScan() {
        phone = Phone(others = setOf(ip("10.0.0.3"), ip("203.0.113.8")))
        val slow = SlowScan(laterMs = 5)
        val first = ask(outside); slow.awaitStart()
        val clients = List(24) { ask(listOf(laptop, outside, ip("10.0.0.3"), local, laptop, laptop)[it % 6],
            if (it % 6 == 5) ip("203.0.113.8") else site) }
        until("clients wait") { unchecked == 25 }
        slow.release.countDown()
        assertEquals(Reply.Refused, first.get(5, TimeUnit.SECONDS))
        assertEquals(List(24) { when (it % 6) { 0, 4 -> Reply.Passed; 5 -> Reply.Blocked; else -> Reply.Refused } }, clients.replies())
        assertEquals(8, ShadowVpn.bound.get())
        assertTrue("${slow.scans} scans", slow.scans.get() < 25)
    }
    @Test fun uncheckedClientsAreBoundedAndTakeNoSessionOrWorker() {
        val slow = SlowScan()
        // In two steps, as the kernel resets clients that find its backlog of 32 full. Of the last 18,
        // one is accepted and waits for room, and 17 stay in the backlog.
        val first = List(32) { ask() }
        slow.awaitStart(); until("clients wait") { unchecked == 32 }
        val clients = first + List(18) { ask() }
        Thread.sleep(50)
        assertEquals(32, unchecked)
        assertTrue(sessions.isEmpty()); assertEquals(0, (proxy.field("workers") as ThreadPoolExecutor).poolSize)
        slow.release.countDown()
        assertEquals(List(50) { Reply.Passed }, clients.replies())
    }
    @Test fun aBurstAtTheSessionLimitIsRefusedAndLeavesSessionsAlone() {
        // One at a time: opened faster than they are accepted, they overflow the backlog and the kernel resets some.
        val live = List(256) { n -> connect().also { awaitSessions(n + 1) } }
        try {
            assertEquals(List(30) { Reply.Refused }, List(30) { ask() }.replies())
            assertEquals(256, sessions.size)
            live.first().close()
            awaitSessions(255)
            assertEquals(Reply.Passed, ask().get(5, TimeUnit.SECONDS))
            awaitSessions(255)
            assertEquals(List(255) { Reply.Passed }, live.drop(1).map { pool.submit(Callable { request(it) }) }.replies())
        } finally { live.forEach { it.close() } }
    }

    /** What main decides for one client while the phone looks like this: the same checks, each with a lookup of its own. */
    private fun onMain(phone: Phone, peer: InetAddress, to: InetAddress): Reply = when {
        !allowedPeer(local, 1, peer, phone.nameOf(peer) != null) || !phone.has("usb0", local, 1) -> Reply.Refused
        phone.vpn && !allowedDestination(to, phone.nameOf(to) != null) -> Reply.Blocked
        else -> Reply.Passed
    }
    private val peers = listOf(laptop, laptop, ip("10.0.0.3"), ip("10.0.0.4"), outside, local)
    private val sites = listOf(site, site, ip("203.0.113.8"), ip("169.254.1.1"))
    private fun Random.phone() = Phone(if (nextInt(6) == 0) "gone0" else "usb0", if (nextInt(8) == 0) ip("127.0.0.9") else local,
        if (nextInt(8) == 0) 2 else 1, nextInt(8) != 0, nextInt(8) != 0, (peers + sites).filter { it != laptop && it != site && nextInt(3) == 0 }.toSet())

    @Test fun everyDecisionMatchesMainWhileTheInterfacesHoldStill() {
        val random = Random(7); val seen = mutableMapOf<Reply, Int>()
        repeat(150) {
            phone = random.phone(); ShadowVpn.bound.set(0)
            val asked = List(1 + random.nextInt(24)) { peers[random.nextInt(peers.size)] to sites[random.nextInt(sites.size)] }
            val expected = asked.map { (peer, to) -> onMain(phone, peer, to) }
            assertEquals("$phone $asked", expected, asked.map { (peer, to) -> ask(peer, to) }.replies())
            assertEquals(if (phone.vpn) expected.count { it == Reply.Passed } else 0, ShadowVpn.bound.get())
            expected.forEach { seen.merge(it, 1, Int::plus) }
        }
        assertEquals(Reply.values().toSet(), seen.keys)
    }
    @Test fun noDecisionIsOlderThanItsClientWhileTheInterfacesChange() {
        val states = CopyOnWriteArrayList(listOf(phone)); val running = AtomicBoolean(true); val settled = AtomicInteger()
        val changing = pool.submit { val random = Random(11)
            while (running.get()) { random.phone().let { states.add(it); phone = it }; Thread.sleep(random.nextInt(8).toLong()) } }
        try {
            List(16) { n -> pool.submit { val random = Random(n.toLong()); repeat(60) {
                val peer = peers[random.nextInt(peers.size)]; val to = sites[random.nextInt(sites.size)]
                // states grows just before phone changes, so the state before the newest may still be the one read.
                val from = maxOf(0, states.size - 2)
                val reply = ask(peer, to).get(15, TimeUnit.SECONDS)
                val during = states.toList().drop(from)
                val possible = during.map { onMain(it, peer, to) }
                // Each step reads the phone again, so admission and destination may come from different states.
                val fits = when (reply) {
                    Reply.Refused -> Reply.Refused in possible
                    Reply.Passed -> possible.any { it != Reply.Refused }
                    Reply.Blocked -> possible.any { it != Reply.Refused } && during.any { !allowedDestination(to, it.nameOf(to) != null) }
                }
                assertTrue("$reply, but main could only decide $possible", fits)
                if (possible.toSet().size == 1) settled.incrementAndGet()
            } } }.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally { running.set(false); changing.get(5, TimeUnit.SECONDS) }
        assertTrue("Most decisions had one right answer: $settled of 960", settled.get() > 300)
    }
}
