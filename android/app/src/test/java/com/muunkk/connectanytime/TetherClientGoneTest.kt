package com.muunkk.connectanytime

import android.app.Application
import android.net.*
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.*
import org.junit.Assert.*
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

/** Clients that close, reset or finish sending while the phone is still connecting for them. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35], shadows = [TetherProxyTest.ShadowNativeBridge::class,
    TetherDnsTest.Resolver::class, TetherClientGoneTest.Numeric::class, TetherClientGoneTest.Upstream::class])
class TetherClientGoneTest {
    /** Robolectric's own check can look the name up for real. */
    @Implements(InetAddresses::class)
    class Numeric {
        companion object {
            @JvmStatic @Implementation fun isNumericAddress(host: String) = host.all { it in '0'..'9' || it == '.' }
        }
    }

    /** Registers the socket as the app does, waits for [gate], then connects to [server] on loopback. */
    @Implements(AndroidProxyNetwork::class)
    class Upstream {
        companion object {
            @Volatile var gate = CountDownLatch(0)
            @Volatile lateinit var server: ServerSocket
            val waiting = LinkedBlockingQueue<Socket>()
        }
        @Implementation fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket {
            val socket = Socket()
            register(socket)
            waiting.add(socket)
            while (!gate.await(1, TimeUnit.MILLISECONDS)) if (socket.isClosed) throw SocketException("Socket closed")
            socket.connect(InetSocketAddress(loopback, server.localPort), 3000)
            return socket
        }
    }

    private enum class Stage { Dns, Connect }
    private val get = "GET http://sample.invalid/ HTTP/1.1\r\nHost: sample.invalid\r\n\r\n".toByteArray()
    private val connect = "CONNECT sample.invalid:443 HTTP/1.1\r\nHost: sample.invalid:443\r\n\r\n".toByteArray()
    private val socks = byteArrayOf(5, 1, 0, 5, 1, 0, 3, 14) + "sample.invalid".toByteArray() + byteArrayOf(1, -69)
    private val established = "HTTP/1.1 200 Connection Established\r\n\r\n"
    private val pool = Executors.newCachedThreadPool()

    private class Client(val socket: Socket, val job: Future<*>)
    private inner class Phone(val stage: Stage, val proxy: TetherProxy, val drop: () -> Unit) {
        private val binding = TetherProxy.Binding("usb0", TetherLink.Usb, loopback, 24)
        val clients = mutableListOf<Client>()
        val sessions = TetherProxy::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(proxy) as Set<*>

        /** Sends [request] and returns once the phone is stuck on [stage] for it. */
        fun open(request: ByteArray): Client {
            val client = ServerSocket(0, 1, loopback).use { listener ->
                val socket = Socket(loopback, listener.localPort)
                Client(socket.apply { soTimeout = 5000 }, proxy.startLoopbackSession(binding, listener.accept()))
            }
            clients.add(client)
            client.socket.getOutputStream().write(request)
            if (stage == Stage.Dns) lookups.add(TetherDnsTest.Resolver.queries.poll(3, TimeUnit.SECONDS) ?: error("No lookup"))
            else assertNotNull(Upstream.waiting.poll(3, TimeUnit.SECONDS))
            return client
        }
        private val lookups = mutableListOf<TetherDnsTest.Query>()
        fun proceed() = if (stage == Stage.Dns) lookups.forEach { it.callback.onAnswer(listOf(documentation), 0) } else Upstream.gate.countDown()
        fun failLookups() = lookups.forEach { it.callback.onAnswer(emptyList(), 3) }
    }

    @Suppress("DEPRECATION")
    private fun phone(stage: Stage, block: Phone.() -> Unit) {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = true
        app.store.shareOverHotspot = false
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val vpn = ShadowNetwork.newInstance(123)
        val cm = shadowOf(service.getSystemService(ConnectivityManager::class.java))
        cm.addNetwork(vpn, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_VPN, 0, true, true))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        cm.setNetworkCapabilities(vpn, caps)
        cm.setLinkProperties(vpn, LinkProperties().apply { interfaceName = NetworkInterface.getByInetAddress(loopback).name })
        ConnectVpnService::class.java.getDeclaredField("tetherAddress").apply { isAccessible = true }.set(service, loopback.hostAddress)
        val present = java.util.concurrent.atomic.AtomicBoolean(true)
        val proxy = TetherProxy(service, app, 0) {
            if (present.get()) setOf(TetherProxy.Binding("usb0", TetherLink.Usb, loopback, 24)) else emptySet()
        }
        val reconcile = TetherProxy::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
        TetherDnsTest.Resolver.queries.clear()
        TetherDnsTest.Resolver.duringQuery = if (stage == Stage.Dns) null else { { it.callback.onAnswer(listOf(documentation), 0) } }
        Upstream.waiting.clear()
        Upstream.gate = CountDownLatch(if (stage == Stage.Dns) 0 else 1)
        ServerSocket(0, 32, loopback).use { server ->
            server.soTimeout = 5000
            Upstream.server = server
            val phone = Phone(stage, proxy) { present.set(false); reconcile.invoke(proxy) }
            try {
                proxy.state(true, false)
                reconcile.invoke(proxy)
                phone.block()
            } finally {
                phone.clients.forEach { it.socket.close() }
                proxy.close()
                app.store.shareWithTether = false
            }
        }
    }

    @org.junit.After fun tearDown() {
        pool.shutdownNow()
        TetherDnsTest.Resolver.queries.clear()
        TetherDnsTest.Resolver.duringQuery = null
        // Drain background SQLite startup before Robolectric switches SDKs.
        val app = ApplicationProvider.getApplicationContext<Application>()
        if (app is Configuration.Provider)
            WorkManager.getInstance(app).getWorkInfosByTag("startup-test").get(10, TimeUnit.SECONDS)
    }

    @Test fun clientThatClosesDuringSetupIsReleased() = Stage.entries.forEach { stage ->
        phone(stage) {
            val waiting = listOf(get, connect, socks).map(::open)
            val gone = listOf(get, connect).map(::open)
            val reset = listOf(get, connect, socks).map(::open)
            gone.forEach { it.socket.close() }
            reset.forEach { it.socket.setSoLinger(true, 0); it.socket.close() }
            (gone + reset).forEach { it.job.get(3, TimeUnit.SECONDS) }
            assertEquals(waiting.size, sessions.size)
            assertTrue(waiting.none { it.job.isDone })
        }
    }

    @Test fun clientThatOnlyFinishedSendingStillGetsItsWholeAnswer() = Stage.entries.forEach { stage ->
        phone(stage) {
            val clients = listOf(get, connect, socks).map(::open)
            clients.forEach { it.socket.shutdownOutput() }
            // Long enough for several checks.
            Thread.sleep(1000)
            assertTrue(clients.none { it.job.isDone })
            val served = clients.map {
                pool.submit {
                    Upstream.server.accept().use { remote ->
                        remote.soTimeout = 5000
                        val input = remote.getInputStream()
                        if (input.read() < 0) remote.getOutputStream().write("hello".toByteArray())
                        else {
                            assertEquals("ET / HTTP/1.1", ProxyProtocol.head(input).first)
                            remote.getOutputStream().write(("HTTP/1.1 100 Continue\r\n\r\n" +
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok").toByteArray())
                        }
                    }
                }
            }
            proceed()
            val answers = clients.map { it.socket.getInputStream().readBytes() }
            assertEquals("HTTP/1.1 100 Continue\r\nConnection: close\r\n\r\n" +
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok", String(answers[0]))
            assertEquals(established + "hello", String(answers[1]))
            assertArrayEquals(byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0) + "hello".toByteArray(), answers[2])
            served.forEach { it.get(3, TimeUnit.SECONDS) }
            clients.forEach { it.job.get(3, TimeUnit.SECONDS) }
        }
    }

    @Test fun clientThatOnlyFinishedSendingGetsTheWholeErrorToo() = phone(Stage.Dns) {
        val clients = listOf(get, connect, socks).map(::open)
        clients.forEach { it.socket.shutdownOutput() }
        Thread.sleep(500)
        failLookups()
        val answers = clients.map { it.socket.getInputStream().readBytes() }
        val refused = "HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
        assertEquals(listOf(refused, refused), answers.take(2).map(::String))
        assertArrayEquals(byteArrayOf(5, 0, 5, 4, 0, 1, 0, 0, 0, 0, 0, 0), answers[2])
    }

    @Test fun bytesSentEarlyReachTheServerOnceAndTheClientKeepsNoReadTimeout() = Stage.entries.forEach { stage ->
        val early = ByteArray(5000) { (it * 31).toByte() }
        for ((request, reply) in listOf(connect to established.toByteArray(), socks to byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0)))
            // Together with the request, between two checks, or not at all.
            for ((together, later) in listOf(early to ByteArray(0), ByteArray(0) to early, ByteArray(0) to ByteArray(0))) phone(stage) {
                val client = open(request + together)
                val session = sessions.single()!!
                val activity = session.javaClass.getDeclaredField("activity").apply { isAccessible = true }
                val lastActive = activity.get(session)
                Thread.sleep(150)
                client.socket.getOutputStream().write(later)
                Thread.sleep(200)
                assertEquals("Early bytes must not extend the setup limit", lastActive, activity.get(session))
                proceed()
                Upstream.server.accept().use { remote ->
                    remote.soTimeout = 3000
                    assertArrayEquals(reply, client.socket.getInputStream().readNBytes(reply.size))
                    val sent = together + later
                    assertArrayEquals(sent, remote.getInputStream().readNBytes(sent.size))
                    // A read timeout left over from the checks would end the tunnel here.
                    Thread.sleep(50)
                    client.socket.getOutputStream().write(early)
                    client.socket.shutdownOutput()
                    assertArrayEquals(early, remote.getInputStream().readBytes())
                }
                client.job.get(3, TimeUnit.SECONDS)
            }
    }

    @Test fun removingTheLinkOrStoppingClosesClientsBeingChecked() = Stage.entries.forEach { stage ->
        for (stop in listOf(false, true)) phone(stage) {
            val clients = listOf(get, connect, socks, get, connect).map(::open)
            clients.takeLast(2).forEach { it.socket.shutdownOutput() }
            Thread.sleep(250)
            assertTrue(clients.none { it.job.isDone })
            if (stop) proxy.close() else drop()
            clients.forEach { it.job.get(1, TimeUnit.SECONDS) }
            assertTrue(sessions.isEmpty())
        }
    }

    private companion object {
        val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val documentation: InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
    }
}
