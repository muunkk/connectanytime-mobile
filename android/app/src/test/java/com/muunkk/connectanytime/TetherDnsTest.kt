package com.muunkk.connectanytime

import android.app.Application
import android.net.*
import android.os.CancellationSignal
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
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

@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35],
    shadows = [TetherProxyTest.ShadowNativeBridge::class, TetherDnsTest.Resolver::class])
class TetherDnsTest {
    class Query(val network: Network, val signal: CancellationSignal, val callback: DnsResolver.Callback<List<InetAddress>>)

    @Implements(DnsResolver::class)
    class Resolver {
        companion object {
            val queries = LinkedBlockingQueue<Query>()
            @Volatile var duringQuery: ((Query) -> Unit)? = null
        }

        @Implementation
        fun query(network: Network, host: String, flags: Int, executor: Executor, signal: CancellationSignal,
                  callback: DnsResolver.Callback<List<InetAddress>>) {
            val request = Query(network, signal, callback)
            queries.add(request)
            duringQuery?.invoke(request)
        }
    }

    @org.junit.After fun tearDown() {
        Resolver.queries.clear()
        Resolver.duringQuery = null
        // Drain background SQLite startup before Robolectric switches SDKs.
        val app = ApplicationProvider.getApplicationContext<Application>()
        if (app is Configuration.Provider) {
            WorkManager.getInstance(app).getWorkInfosByTag("startup-test").get(10, TimeUnit.SECONDS)
        }
    }

    @Test fun lookupsHaveIndependentResultsAndReleaseTheirWaits() {
        val waits = mutableListOf<CountDownLatch?>()
        val network = AndroidProxyNetwork(ShadowNetwork.newInstance(123)) { waits.add(it) }
        val answer = listOf(InetAddress.getByName("192.0.2.1"), InetAddress.getByName("192.0.2.2"))
        assertEquals(answer.take(1), network.resolve("192.0.2.1"))
        assertTrue(waits.isEmpty())
        Resolver.duringQuery = { it.callback.onAnswer(answer, 0) }
        assertEquals(answer, network.resolve("first.invalid"))
        val first = Resolver.queries.remove()
        assertTrue(first.signal.isCanceled)
        Resolver.duringQuery = {
            first.callback.onAnswer(answer, 0)
            assertEquals(1L, waits.last()!!.count)
            it.callback.onAnswer(answer, 3)
        }
        assertTrue(network.resolve("second.invalid").isEmpty())
        // The constructor is package-private on Android 10.
        val error = DnsResolver.DnsException::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType, Throwable::class.java)
            .apply { isAccessible = true }.newInstance(DnsResolver.ERROR_SYSTEM, Exception())
        Resolver.duringQuery = { it.callback.onError(error) }
        assertTrue(network.resolve("error.invalid").isEmpty())
        Resolver.duringQuery = { throw IllegalArgumentException() }
        assertThrows(IllegalArgumentException::class.java) { network.resolve("throw.invalid") }
        assertEquals(8, waits.size)
        waits.chunked(2).forEach { assertNotNull(it.first()); assertNull(it.last()) }
        assertTrue(Resolver.queries.all { it.signal.isCanceled })
    }

    @Test fun closeBeforeRegistrationSkipsQueryAndCloseDuringQueryDiscardsAnswer() {
        var open = false
        var pending: CountDownLatch? = null
        val network = AndroidProxyNetwork(ShadowNetwork.newInstance(123)) { pending = it; open }
        assertThrows(ProxyFailure::class.java) { network.resolve("before.invalid") }
        assertTrue(Resolver.queries.isEmpty())
        open = true
        Resolver.duringQuery = {
            open = false
            pending!!.countDown()
            it.callback.onAnswer(listOf(InetAddress.getByName("192.0.2.1")), 0)
        }
        assertThrows(ProxyFailure::class.java) { network.resolve("during.invalid") }
        assertNull(pending)
        assertTrue(Resolver.queries.remove().signal.isCanceled)
    }

    @Test fun removingBindingReleasesSilentLookups() = drop(disable = false)
    @Test fun disablingSharingReleasesSilentLookups() = drop(disable = true)

    @Test fun bindingRemovedWhileResolverIsRegistering() = drop(disable = false, blockQuery = true)

    @Suppress("DEPRECATION")
    private fun drop(disable: Boolean, blockQuery: Boolean = false) {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = true
        app.store.shareOverHotspot = false
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val address = InetAddress.getByName("127.0.0.1")
        val binding = TetherProxy.Binding("usb0", TetherLink.Usb, address, 24)
        val present = AtomicBoolean(true)
        val vpn = ShadowNetwork.newInstance(123)
        val cm = shadowOf(service.getSystemService(ConnectivityManager::class.java))
        cm.addNetwork(vpn, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_VPN, 0, true, true))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        cm.setNetworkCapabilities(vpn, caps)
        cm.setLinkProperties(vpn, LinkProperties().apply { interfaceName = NetworkInterface.getByInetAddress(address).name })
        ConnectVpnService::class.java.getDeclaredField("tetherAddress").apply { isAccessible = true }.set(service, address.hostAddress)
        val proxy = TetherProxy(service, app, 0) { if (present.get()) setOf(binding) else emptySet() }
        val reconcile = TetherProxy::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
        val clients = mutableListOf<Socket>()
        val resume = CountDownLatch(1)
        if (blockQuery) Resolver.duringQuery = {
            check(resume.await(5, TimeUnit.SECONDS))
            it.callback.onAnswer(listOf(address), 0)
        }
        try {
            proxy.state(true, false)
            reconcile.invoke(proxy)
            val jobs = ServerSocket(0, 32, address).use { server ->
                List(if (blockQuery) 1 else 64) {
                    val client = Socket(address, server.localPort)
                    clients.add(client)
                    val job = proxy.startLoopbackSession(binding, server.accept())
                    client.getOutputStream().write("CONNECT sample.invalid:443 HTTP/1.1\r\nHost: sample.invalid:443\r\n\r\n".toByteArray())
                    job
                }
            }
            val queries = jobs.map { Resolver.queries.poll(3, TimeUnit.SECONDS) ?: error("Missing DNS query") }
            assertTrue(queries.all { it.network == vpn && !it.signal.isCanceled })
            assertTrue(jobs.none { it.isDone })
            val start = System.nanoTime()
            if (disable) app.store.shareWithTether = false else present.set(false)
            reconcile.invoke(proxy)
            resume.countDown()
            jobs.forEach { it.get(3, TimeUnit.SECONDS) }
            println("DNS disable=$disable workers=${jobs.size} ms=${(System.nanoTime() - start) / 1e6}")
            assertTrue(queries.all { it.signal.isCanceled })
            clients.forEach { it.soTimeout = 1000; assertEquals(-1, it.getInputStream().read()) }
        } finally {
            resume.countDown()
            clients.forEach { it.close() }
            proxy.close()
            app.store.shareWithTether = false
        }
    }
}
