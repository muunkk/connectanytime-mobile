package com.muunkk.connectanytime

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNetwork

/** Real sockets, all on loopback. Each server stands in for one of a host's addresses. */
class ConnectRaceTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val timer = ScheduledThreadPoolExecutor(1)
    private val stagger = ConnectStagger(timer)
    private val pool = Executors.newCachedThreadPool()
    private val cleanup = ConcurrentLinkedQueue<AutoCloseable>()
    @After fun close() {
        stagger.close(); timer.shutdownNow(); pool.shutdownNow()
        cleanup.forEach { runCatching { it.close() } }
    }
    private fun server() = ServerSocket(0, 50, loopback).also { cleanup.add(it) }
    /** No interface has this address, so on macOS the request goes to loopback and is never answered. */
    private val silent = InetSocketAddress("127.0.0.2", 9)
    @Before fun silentAddressIsSilent() {
        // Linux answers for all of 127/8, so these can't run there.
        assumeTrue(Socket().use { runCatching { it.connect(silent, 200) }.exceptionOrNull() is SocketTimeoutException })
    }
    private fun closedPort() = ServerSocket(0, 1, loopback).use { it.localPort }

    /** Address 203.0.113.n is the nth port. Keeps the sockets a session would. */
    private inner class Host(vararg val ports: Int) : ProxyNetwork {
        val tried = ConcurrentLinkedQueue<Int>()
        val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        @Volatile var ended = false
        var addresses = ports.indices.map { InetAddress.getByName("203.0.113.${it + 1}") }
        override fun resolve(host: String) = addresses
        override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket {
            val n = address.address[3].toInt()
            tried.add(n)
            val socket = Socket()
            try { register(socket); socket.connect(if (ports[n - 1] == SILENT) silent else InetSocketAddress(loopback, ports[n - 1]), 15000); return socket }
            catch (e: Exception) { socket.close(); throw e }
        }
        fun connect(): Socket = connectViaVpn(this, ProxyTarget("test.invalid", 443), stagger) { socket ->
            synchronized(this) { if (ended) { socket.close(); throw ProxyFailure() }; sockets.add(socket) }
        }
        fun end() = synchronized(this) { ended = true; sockets.forEach { it.close() } }
        val open get() = sockets.count { !it.isClosed }
    }
    private fun millis(work: () -> Unit): Long { val start = System.nanoTime(); work(); return (System.nanoTime() - start) / 1_000_000 }
    private fun extraThreads() = Thread.getAllStackTraces().keys.count { it.name == "Tether proxy connect" && it.isAlive }
    private fun eventually(check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!check() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(check())
    }

    @Test fun aQuickFirstAddressOpensNothingElse() {
        val host = Host(server().localPort, server().localPort, server().localPort)
        host.connect().use {
            Thread.sleep(ConnectStagger.DELAY_MS + 100)
            assertEquals(listOf(1), host.tried.toList())
            assertEquals(1, host.sockets.size)
            assertEquals(0, extraThreads())
        }
    }
    @Test fun aSilentFirstAddressCostsAQuarterSecondAndItsSocketIsClosed() {
        val good = server()
        val host = Host(SILENT, good.localPort, server().localPort)
        var socket: Socket? = null
        assertTrue(millis { socket = host.connect() } in 200..3000)
        assertEquals(good.localPort, socket!!.port)
        assertEquals(listOf(1, 2), host.tried.toList())
        assertEquals(1, host.open)
        // Nothing is sent until the caller has the winner.
        good.accept().use { peer -> socket!!.close(); assertEquals(-1, peer.getInputStream().read()) }
        eventually { extraThreads() == 0 }
    }
    @Test fun aRefusedAddressMovesOnAtOnce() {
        val host = Host(closedPort(), closedPort(), closedPort(), server().localPort)
        assertTrue(millis { host.connect().close() } < ConnectStagger.DELAY_MS)
        assertEquals(listOf(1, 2, 3, 4), host.tried.toList())
    }
    @Test fun aBlockedAddressIsNeverTriedAndStillEndsTheList() {
        // As before: nothing after it is tried, and the laptop is told 403 unless an earlier one answers.
        val host = Host(closedPort(), server().localPort, server().localPort)
        host.addresses = listOf(host.addresses[0], InetAddress.getByName("169.254.1.1"), host.addresses[2])
        assertEquals(2, assertThrows(ProxyFailure::class.java) { host.connect() }.socksCode)
        assertEquals(listOf(1), host.tried.toList())
        // The same while the first is still unanswered.
        val waiting = Host(SILENT, server().localPort, server().localPort)
        waiting.addresses = listOf(waiting.addresses[0], InetAddress.getByName("::ffff:127.0.0.1"), waiting.addresses[2])
        val result = pool.submit<Int> { assertThrows(ProxyFailure::class.java) { waiting.connect() }.socksCode }
        Thread.sleep(ConnectStagger.DELAY_MS * 3)
        assertFalse(result.isDone)
        waiting.end()
        assertEquals(2, result.get(3, TimeUnit.SECONDS))
        assertEquals(listOf(1), waiting.tried.toList())
    }
    @Test fun theLastAddressStillDecidesTheReply() {
        fun code(vararg errors: IOException): Int {
            val vpn = object : ProxyNetwork {
                override fun resolve(host: String) = errors.indices.map { InetAddress.getByName("203.0.113.${it + 1}") }
                override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket {
                    // The first fails last.
                    if (address.address[3].toInt() == 1) Thread.sleep(600)
                    throw errors[address.address[3] - 1]
                }
            }
            return assertThrows(ProxyFailure::class.java) { connectViaVpn(vpn, ProxyTarget("test.invalid", 80), stagger) {} }.socksCode
        }
        val refused = java.net.ConnectException("Connection refused"); val timeout = SocketTimeoutException()
        assertEquals(5, code(timeout, refused))
        assertEquals(1, code(refused, timeout))
        assertEquals(5, code(timeout, timeout, refused))
    }
    @Test fun aSocketHasItsDescriptorBeforeAnythingCanCloseIt() {
        // Closed without one, a socket still gets one when it is bound, and that is never closed.
        var created = false
        lateinit var registerLate: (Socket) -> Unit
        val vpn = object : ProxyNetwork {
            override fun resolve(host: String) = listOf(InetAddress.getByName("203.0.113.1"))
            override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket {
                registerLate = register
                val socket = object : Socket() {
                    override fun getReuseAddress(): Boolean { created = true; return super.getReuseAddress() }
                }
                socket.use(register)
                throw IOException("done")
            }
        }
        assertThrows(ProxyFailure::class.java) { connectViaVpn(vpn, ProxyTarget("test.invalid", 80), stagger) { assertTrue(created) } }
        assertTrue(created)
        // One that turns up after the race is over is closed, like one that turns up after the session.
        Socket().use { late -> assertThrows(ProxyFailure::class.java) { registerLate(late) }; assertTrue(late.isClosed) }
    }
    @Test fun endingTheSessionEndsEveryAttempt() {
        val host = Host(SILENT, SILENT, SILENT, SILENT, server().localPort)
        val result = pool.submit<Throwable> { assertThrows(ProxyFailure::class.java) { host.connect() } }
        eventually { host.open == 1 + ConnectStagger.MAX_EXTRA_PER_SESSION }
        // Four at most: the fifth waits for one of them to fail.
        Thread.sleep(ConnectStagger.DELAY_MS * 2)
        assertEquals(4, host.open)
        host.end()
        result.get(3, TimeUnit.SECONDS)
        assertEquals(0, host.open)
        eventually { extraThreads() == 0 }
    }
    @Test fun manySessionsShareABoundedNumberOfExtraAttempts() {
        val ports = IntArray(4) { SILENT }
        val hosts = List(256) { Host(*ports) }
        val results = hosts.map { pool.submit { runCatching { it.connect() } } }
        eventually { hosts.sumOf { it.open } == 256 + ConnectStagger.MAX_EXTRA }
        Thread.sleep(ConnectStagger.DELAY_MS * 2)
        assertEquals(256 + ConnectStagger.MAX_EXTRA, hosts.sumOf { it.open })
        assertEquals(ConnectStagger.MAX_EXTRA, extraThreads())
        // Any other site still connects meanwhile.
        assertTrue(millis { Host(server().localPort, server().localPort).connect().close() } < 1000)
        hosts.forEach { it.end() }
        results.forEach { it.get(5, TimeUnit.SECONDS) }
        eventually { extraThreads() == 0 }
        assertEquals(0, hosts.sumOf { it.open })
    }
}

private const val SILENT = -1

/** The phone's own network code: every attempt is bound to the VPN first, or never connects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ConnectRaceVpnTest.RefusingNetwork::class])
class ConnectRaceVpnTest {
    @Implements(android.net.Network::class)
    class RefusingNetwork : ShadowNetwork() {
        @Implementation override fun bindSocket(socket: Socket) {
            assertFalse(socket.isConnected)
            sockets.add(socket)
            if (binds.incrementAndGet() == 1) secondBound.await(5, TimeUnit.SECONDS) else secondBound.countDown()
            throw java.net.SocketException("VPN is gone")
        }
    }
    @Test fun everyAttemptIsBoundToTheVpnOrNeverConnects() {
        sockets.clear(); binds.set(0); secondBound = CountDownLatch(1)
        val vpn = AndroidProxyNetwork(ShadowNetwork.newInstance(100))
        val network = object : ProxyNetwork by vpn {
            override fun resolve(host: String) = (1..3).map { InetAddress.getByName("203.0.113.$it") }
        }
        val timer = ScheduledThreadPoolExecutor(1)
        ConnectStagger(timer).use { stagger ->
            assertEquals(1, assertThrows(ProxyFailure::class.java) { connectViaVpn(network, ProxyTarget("test.invalid", 443), stagger) {} }.socksCode)
        }
        timer.shutdownNow()
        assertEquals(3, sockets.size)
        assertTrue(sockets.all { it.isClosed && !it.isConnected })
    }
    private companion object {
        val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        val binds = AtomicInteger()
        @Volatile var secondBound = CountDownLatch(1)
    }
}
