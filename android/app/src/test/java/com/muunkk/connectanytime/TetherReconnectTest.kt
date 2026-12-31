package com.muunkk.connectanytime

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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

/** What Chrome, and everyone else, sees on Automatic while the VPN reconnects. The real listener and sessions, over loopback. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35], shadows = [TetherProxyTest.ShadowNativeBridge::class,
    TetherReconnectTest.Loopback::class, TetherReconnectTest.Vpn::class])
class TetherReconnectTest {
    /** Lets this machine's loopback stand in for the tether link and for a device on it. */
    @Implements(className = "com.muunkk.connectanytime.ProxyProtocolKt", isInAndroidSdk = false)
    internal class Loopback {
        companion object {
            @Volatile var allowed = true
            /** Runs once, while a client is being checked. */
            val meanwhile = java.util.concurrent.atomic.AtomicReference<() -> Unit>()
            @JvmStatic @Implementation fun allowedPeer(local: InetAddress, prefix: Int, peer: InetAddress, assignedToPhone: Boolean) =
                allowed.also { meanwhile.getAndSet(null)?.invoke() }
            @JvmStatic @Implementation fun tetherLink(name: String, tethered: Set<String>?, upstream: Set<String>) = TetherLink.Usb
        }
    }
    /** The VPN's DNS and internet: every name leads to [origin]. No name is looked up for real. */
    @Implements(AndroidProxyNetwork::class, isInAndroidSdk = false)
    class Vpn {
        companion object { @Volatile lateinit var origin: ServerSocket; val asked = CopyOnWriteArrayList<String>() }
        @Implementation fun resolve(host: String): List<InetAddress> {
            asked.add(host)
            return listOf(InetAddress.getByAddress(byteArrayOf(198.toByte(), 51, 100, 7)))
        }
        @Implementation fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket =
            Socket().also { register(it); it.connect(origin.localSocketAddress, 3000) }
    }

    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val app = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val port = free()
    private val waitingPort = free()
    private fun free() = ServerSocket(0, 1, loopback).use { it.localPort }
    @Volatile private var present = true
    private lateinit var proxy: TetherProxy

    @Before fun start() {
        app.store.shareWithTether = true; app.store.shareOverHotspot = false
        app.store.proxySetup = ProxySetup.Automatic
        Vpn.asked.clear(); Loopback.allowed = true; Loopback.meanwhile.set(null)
        Vpn.origin = ServerSocket(0, 256, loopback).also { origin -> pool.execute {
            while (true) { val s = try { origin.accept() } catch (_: Exception) { break }; pool.execute { runCatching { s.use(::answer) } } }
        } }
    }
    @After fun stop() {
        proxy.close(); Vpn.origin.close(); pool.shutdownNow()
        app.store.shareWithTether = false; app.store.proxySetup = ProxySetup.Manual
    }
    /** Answers with the request's first line and body. */
    private fun answer(socket: Socket) {
        val head = ProxyProtocol.head(socket.getInputStream())
        val body = String(socket.getInputStream().readNBytes(head.length()?.toInt() ?: 0))
        val text = "${head.first} $body"
        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${text.length}\r\n\r\n$text".toByteArray())
    }
    private fun connected(waitMs: Long, uploadMs: Long = 300_000) {
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val lo = NetworkInterface.getByInetAddress(loopback).name
        val vpn = ShadowNetwork.newInstance(123)
        val cm = shadowOf(service.getSystemService(ConnectivityManager::class.java))
        @Suppress("DEPRECATION")
        cm.addNetwork(vpn, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true))
        cm.setNetworkCapabilities(vpn, ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN) })
        cm.setLinkProperties(vpn, LinkProperties().apply { interfaceName = lo })
        ConnectVpnService::class.java.getDeclaredField("tetherAddress").apply { isAccessible = true }.set(service, loopback.hostAddress)
        val binding = TetherProxy.Binding(lo, TetherLink.Usb, loopback, 8)
        proxy = TetherProxy(service, app, port, waitingPort, waitMs, uploadMs) { if (present) setOf(binding) else emptySet() }
        proxy.state(connected = true, reconnecting = false)
        until("listening") { probe(port) == Probe.Served && (app.store.proxySetup == ProxySetup.Manual || probe() == Probe.Served) }
        Vpn.asked.clear()
    }
    private fun until(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) { assertTrue("Timed out: $what", System.nanoTime() < end); Thread.sleep(5) }
    }
    private fun field(name: String): Any = TetherProxy::class.java.getDeclaredField(name).apply { isAccessible = true }.get(proxy)!!
    private fun sessions() = (field("sessions") as Set<*>).size
    private fun leaving() = (field("leavers") as ThreadPoolExecutor).activeCount
    private fun workers() = (field("workers") as ThreadPoolExecutor).activeCount
    private fun drop() { proxy.state(connected = false, reconnecting = true); until("clients wait") { probe() == Probe.Waits } }
    private fun back() = proxy.state(connected = true, reconnecting = false)
    private enum class Probe { Served, Refused, Waits }
    private fun probe(at: Int = waitingPort) = try {
        open(PAC, at).use { it.soTimeout = 200; if (it.getInputStream().read() < 0) Probe.Refused else Probe.Served }
    } catch (_: SocketTimeoutException) { Probe.Waits } catch (_: ConnectException) { Probe.Refused } catch (_: SocketException) { Probe.Refused }
    private fun open(request: String, at: Int = waitingPort) = Socket().also {
        it.connect(InetSocketAddress(loopback, at), 5_000)
        it.soTimeout = 20_000
        it.getOutputStream().write(request.toByteArray())
    }
    /** One request to the waiting port, unless [at] says otherwise, and everything it gets back. */
    private fun ask(request: String, at: Int = waitingPort): Future<String> = pool.submit(Callable {
        open(request, at).use {
            if (request.startsWith("CONNECT")) {
                assertEquals("HTTP/1.1 200 Connection Established", ProxyProtocol.head(it.getInputStream()).first)
                it.getOutputStream().write("GET /secure HTTP/1.1\r\n\r\n".toByteArray())
            }
            it.getInputStream().readBytes().decodeToString().also { reply ->
                // Whoever is told to ask again must find the port closed, or it would only wait again.
                if (reply.startsWith("HTTP/1.1 421")) assertEquals(Probe.Refused, probe())
            }
        }
    })
    private fun Future<String>.reply() = get(20, TimeUnit.SECONDS)
    private fun Future<String>.isReset() {
        val e = assertThrows(ExecutionException::class.java) { reply() }
        assertTrue("Reset without a reply, not $e", e.cause is SocketException && e.cause !is ConnectException)
        assertEquals(Probe.Refused, probe())
    }
    private fun Future<String>.isAskedAgain() = reply().let {
        assertTrue(it, it.startsWith("HTTP/1.1 421 ") && it.contains("\r\nCache-Control: no-store\r\n") && it.endsWith("\r\n\r\n"))
    }
    /** What the PAC file tells whoever loads it with this User-Agent. */
    private fun route(agent: String?) = ask("GET /proxy.pac HTTP/1.1\r\n" + (if (agent == null) "" else "User-Agent: $agent\r\n") + "\r\n", port)
        .reply().lines().last { "return \"PROXY" in it }.trim()
    private fun routeBy(vararg ports: Int) = "return \"${ports.joinToString("") { "PROXY 127.0.0.1:$it; " }}DIRECT\";"

    @Test fun onlyChromeIsSentToTheWaitingPort() {
        connected(waitMs = 15_000)
        for (agent in listOf(CHROME, CHROME.replace("Chrome/", "HeadlessChrome/"), "$CHROME Edg/1.0.0.0")) assertEquals(routeBy(waitingPort, port), route(agent))
        for (agent in listOf(null, "", "CFNetworkAgent/1.0 CFNetwork/1.0 Darwin/1.0", SAFARI, FIREFOX, "Dalvik/2.1.0 (Linux; U; Android 1)",
            "WinHttp-Autoproxy-Service/5.1", "curl/8.7.1")) assertEquals(routeBy(port), route(agent))
        app.store.proxySetup = ProxySetup.Manual
        until("closed on Manual") { probe() == Probe.Refused }
        assertEquals(routeBy(port), route(CHROME))
    }
    @Test fun theFirstPortStillRefusesAtOnce() {
        connected(waitMs = 15_000)
        drop()
        until("refused") { probe(port) == Probe.Refused }
        assertEquals(Probe.Waits, probe())
        back()
        // Chrome with a PAC file from before the waiting port existed.
        until("serving again") { probe(port) == Probe.Served }
        assertTrue(ask(GET, port).reply().endsWith("GET /page HTTP/1.1 "))
    }
    @Test fun withoutTheWaitingPortEveryoneGetsTheFirst() {
        ServerSocket(waitingPort, 1, loopback).use {
            val service = Robolectric.buildService(ConnectVpnService::class.java).get()
            val binding = TetherProxy.Binding(NetworkInterface.getByInetAddress(loopback).name, TetherLink.Usb, loopback, 8)
            proxy = TetherProxy(service, app, port, waitingPort) { setOf(binding) }
            back()
            until("listening") { probe(port) == Probe.Served }
            assertEquals(routeBy(port), route(CHROME))
            assertTrue((ConnectApp.tetherShare.value as TetherShare.Active).usb is TetherShare.Link.Sharing)
        }
        until("taken once it's free") { route(CHROME) == routeBy(waitingPort, port) }
    }
    @Test fun bothPortsShareTheSessionLimitAndTheCard() {
        connected(waitMs = 15_000)
        val open = List(256) { open(CONNECT, if (it % 2 == 0) port else waitingPort).also { s -> s.getInputStream().read() } }
        assertEquals(256, sessions())
        until("counted") { ConnectApp.tetherUsage.value.usb.connections == 256 }
        for (at in listOf(port, waitingPort)) assertEquals("Full", Probe.Refused, probe(at))
        proxy.state(connected = false, reconnecting = false)
        until("all closed") { sessions() == 0 }
        for (at in listOf(port, waitingPort)) assertEquals(Probe.Refused, probe(at))
        open.forEach { it.close() }
    }
    @Test fun requestsMadeInAShortReconnectGoThroughTheVpnOnceItIsBack() {
        connected(waitMs = 15_000)
        drop()
        val get = ask(GET); val post = ask(POST); val connect = ask(CONNECT); val pac = ask(PAC)
        Thread.sleep(500)
        for (request in listOf(get, post, connect, pac)) assertFalse(request.isDone)
        assertEquals("No session slot is taken", 0, sessions())
        assertEquals("Nothing reaches the network yet", emptyList<String>(), Vpn.asked)
        assertEquals("Nobody counts as using it", 0, ConnectApp.tetherUsage.value.usb.connections)
        back()
        assertTrue(get.reply().endsWith("GET /page HTTP/1.1 "))
        assertTrue(post.reply().endsWith("POST /form HTTP/1.1 name=value"))
        assertTrue(connect.reply().endsWith("GET /secure HTTP/1.1 "))
        assertTrue(pac.reply().contains("FindProxyForURL"))
        assertEquals("Each request is sent once", listOf("post.invalid", "sample.invalid", "tls.invalid"), Vpn.asked.sorted())
    }
    @Test fun whenTheVpnStaysDownWhoeverWaitedAsksAgainAndIsRefused() {
        connected(waitMs = 1_500)
        drop()
        val body = "x".repeat(3_000_000) // More than the socket buffers hold.
        val plain = listOf(ask(GET), ask(POST), ask("PUT http://sample.invalid/big HTTP/1.1\r\nContent-Length: ${body.length}\r\n\r\n$body"),
            ask("POST http://sample.invalid/c HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n"),
            ask("OPTIONS http://sample.invalid/x HTTP/1.1\r\nOrigin: http://other.invalid\r\nAccess-Control-Request-Method: PUT\r\n\r\n"))
        val others = listOf(ask(CONNECT), ask("\u0005\u0001\u0000"), ask(PAC), ask(""))
        for (request in plain) request.isAskedAgain()
        for (request in others) request.isReset()
        assertEquals("None of it reached the network", emptyList<String>(), Vpn.asked)
        assertEquals(TetherShare.WaitingForVpn, ConnectApp.tetherShare.value)
        back()
        until("serving again") { probe() == Probe.Served }
        assertTrue(ask(GET).reply().endsWith("GET /page HTTP/1.1 "))
    }
    @Test fun anUploadMayTakeItsTime() {
        connected(waitMs = 1_000)
        drop()
        val upload = pool.submit(Callable {
            open("POST http://sample.invalid/slow HTTP/1.1\r\nContent-Length: 90\r\n\r\n").use { s ->
                repeat(90) { s.getOutputStream().write('x'.code); Thread.sleep(100) } // Longer than a request's head may take.
                s.getInputStream().readBytes().decodeToString()
            }
        })
        upload.isAskedAgain()
    }
    @Test fun anUploadEndsAtItsLimit() {
        connected(waitMs = 1_000, uploadMs = 1_000)
        drop()
        pool.submit { open("POST http://sample.invalid/slow HTTP/1.1\r\nContent-Length: 1000000\r\n\r\n").use { s ->
            runCatching { while (true) { s.getOutputStream().write('x'.code); Thread.sleep(100) } }
        } }.get(20, TimeUnit.SECONDS)
        until("ended") { leaving() == 0 }
    }
    @Test fun slowUploadsDelayNobodyElseAndEnd() {
        connected(waitMs = 60_000) // Ended by the test, so that a slow machine changes nothing.
        fun giveUp() = proxy.state(connected = false, reconnecting = false)
        val sent = java.util.concurrent.atomic.AtomicInteger()
        fun slow() = pool.submit {
            open("POST http://sample.invalid/slow HTTP/1.1\r\nContent-Length: 1000000\r\n\r\n").use { s ->
                sent.incrementAndGet()
                runCatching { while (true) { s.getOutputStream().write('x'.code); Thread.sleep(100) } }
            }
        }
        drop()
        val uploads = List(40) { slow() }
        until("sent") { sent.get() == 40 }
        giveUp()
        until("reading them") { leaving() == 40 }
        back()
        until("serving again") { probe() == Probe.Served }
        drop()
        val get = ask(GET); val post = ask(POST)
        Thread.sleep(200)
        giveUp()
        get.isAskedAgain(); post.isAskedAgain()
        until("only the slow ones left") { leaving() == 40 }
        // They have minutes left, but not once the proxy closes.
        proxy.close()
        uploads.forEach { it.get(20, TimeUnit.SECONDS) }
        assertEquals(emptyList<String>(), Vpn.asked.filter { "slow" in it })
    }
    @Test fun waitingClientsUseNoSlotsOrThreadsHoweverMany() {
        connected(waitMs = 15_000)
        drop()
        until("workers idle") { workers() == 0 }
        val waiting = List(100) { ask(GET) }
        Thread.sleep(500)
        assertEquals(0, waiting.count { it.isDone })
        assertEquals(0, sessions())
        assertEquals(0, workers())
        proxy.state(connected = false, reconnecting = false)
        waiting.forEach { it.isAskedAgain() }
        until("workers idle") { workers() == 0 }
        assertEquals(emptyList<String>(), Vpn.asked)
    }
    @Test fun slowClientsAreCutOffAndDelayNobodyElse() {
        connected(waitMs = 15_000)
        drop()
        val slow = List(20) { pool.submit {
            open("GET http://sample.invalid/slow HTTP/1.1\r\nX: ").use { s ->
                // Never quiet for long, so only a deadline for the whole request ends it.
                runCatching { while (true) { s.getOutputStream().write('x'.code); Thread.sleep(100) } }
            }
        } }
        Thread.sleep(300)
        val request = ask(GET)
        Thread.sleep(200)
        val from = System.nanoTime()
        proxy.close()
        request.isAskedAgain()
        assertTrue("Not held up", System.nanoTime() - from < TimeUnit.SECONDS.toNanos(2))
        slow.forEach { it.get(8, TimeUnit.SECONDS) }
        assertEquals(emptyList<String>(), Vpn.asked)
    }
    @Test fun aStrangerWhoWaitedGetsNoAnswer() {
        connected(waitMs = 15_000)
        drop()
        val request = ask(GET)
        Thread.sleep(200)
        Loopback.allowed = false
        proxy.state(connected = false, reconnecting = false)
        assertEquals("", runCatching { request.reply() }.getOrDefault(""))
    }
    @Test fun aClientBeingCheckedAsTheVpnDropsWaitsToo() {
        connected(waitMs = 15_000)
        for (request in listOf(GET, POST, CONNECT)) {
            Loopback.meanwhile.set { proxy.state(connected = false, reconnecting = true) }
            val waiting = ask(request)
            until("dropped") { Loopback.meanwhile.get() == null && probe() == Probe.Waits }
            assertFalse(waiting.isDone)
            back()
            assertTrue(waiting.reply().startsWith("HTTP/1.1 200"))
        }
        // The VPN stays down, or the port closes before the check is over.
        Loopback.meanwhile.set { proxy.state(connected = false, reconnecting = false); until("port closed") { probe() == Probe.Refused } }
        ask(GET).isAskedAgain()
    }
    @Test fun aClientAcceptedAsTheVpnDropsWaitsToo() {
        connected(waitMs = 15_000)
        val request = synchronized(proxy) { // Before the rescan.
            proxy.state(connected = false, reconnecting = true)
            ask(GET).also { Thread.sleep(200) }
        }
        until("clients wait") { probe() == Probe.Waits }
        assertFalse(request.isDone)
        assertEquals(emptyList<String>(), Vpn.asked)
        back()
        assertTrue(request.reply().endsWith("GET /page HTTP/1.1 "))
    }
    @Test fun disconnectSharingOffTetherGoneAndSessionEndedEndTheWaitAtOnce() {
        val ends = listOf<Pair<String, () -> Unit>>(
            "disconnect" to { proxy.state(connected = false, reconnecting = false) },
            "sharing off" to { app.store.shareWithTether = false },
            "tether gone" to { present = false; proxy.state(connected = false, reconnecting = true) },
            "session ended" to { proxy.close() })
        for ((name, end) in ends) {
            app.store.shareWithTether = true; present = true
            connected(waitMs = 15_000)
            drop()
            val get = ask(GET); val connect = ask(CONNECT)
            Thread.sleep(100)
            val from = System.nanoTime()
            end()
            get.isAskedAgain(); connect.isReset()
            assertTrue(name, System.nanoTime() - from < TimeUnit.SECONDS.toNanos(1))
            proxy.close()
        }
        // And a Disconnect while connected never makes anyone wait.
        connected(waitMs = 15_000)
        proxy.state(connected = false, reconnecting = false)
        until("refuses") { probe() == Probe.Refused }
    }
    @Test fun everyShortReconnectIsBridged() {
        connected(waitMs = 1_000)
        repeat(4) { // Longer than one wait in total.
            drop(); val request = ask(GET); Thread.sleep(300); back()
            assertTrue(request.reply().endsWith("GET /page HTTP/1.1 "))
        }
        drop()
        ask(GET).isAskedAgain()
    }
    @Test fun aRescanKeepsClientsWaitingAndASetupChangeAppliesAtOnce() {
        connected(waitMs = 15_000)
        drop()
        val waiting = ask(GET)
        Thread.sleep(2_200) // Past the two-second rescan.
        assertFalse(waiting.isDone)
        app.store.proxySetup = ProxySetup.Manual
        waiting.isAskedAgain()
        until("Manual takes them while reconnecting, on the first port") { runCatching { ask(GET, port).get(5, TimeUnit.SECONDS) }.isSuccess }
    }
    @Test fun manualStillTakesRequestsWhileReconnecting() {
        app.store.proxySetup = ProxySetup.Manual
        connected(waitMs = 15_000)
        proxy.state(connected = false, reconnecting = true)
        until("rescanned") { ConnectApp.tetherShare.value == TetherShare.WaitingForVpn }
        repeat(20) { assertTrue(ask(GET, port).reply().endsWith("GET /page HTTP/1.1 ")) }
        assertEquals("Not open on Manual", Probe.Refused, probe())
    }

    private companion object {
        const val FIREFOX = "Mozilla/5.0 (X11; Linux x86_64; rv:1.0) Gecko/20100101 Firefox/1.0"
        const val CHROME = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/1.0.0.0 Safari/537.36"
        const val SAFARI = "Mozilla/5.0 (iPhone; CPU iPhone OS 1_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/1.0 Mobile/15E148 Safari/604.1"
        const val PAC = "GET /proxy.pac HTTP/1.1\r\n\r\n"
        const val GET = "GET http://sample.invalid/page HTTP/1.1\r\nHost: sample.invalid\r\nUser-Agent: $FIREFOX\r\n\r\n"
        const val POST = "POST http://post.invalid/form HTTP/1.1\r\nHost: post.invalid\r\nUser-Agent: $FIREFOX\r\nContent-Length: 10\r\n\r\nname=value"
        const val CONNECT = "CONNECT tls.invalid:443 HTTP/1.1\r\nHost: tls.invalid:443\r\n\r\n"
    }
}
