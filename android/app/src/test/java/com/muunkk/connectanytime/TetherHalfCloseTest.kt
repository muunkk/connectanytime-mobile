package com.muunkk.connectanytime

import android.net.*
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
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

@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [35],
    shadows = [TetherProxyTest.ShadowNativeBridge::class, TetherHalfCloseTest.Upstream::class])
class TetherHalfCloseTest {
    // Immediate server EOF. A write can stay blocked even after the socket is closed.
    class Remote : Socket() {
        val writing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val bytes = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                writing.countDown()
                resume.await()
                super.write(b, off, len)
            }
        }
        override fun getInputStream() = byteArrayOf().inputStream()
        override fun getOutputStream() = bytes
        override fun shutdownOutput() = Unit
    }

    @Implements(AndroidProxyNetwork::class)
    class Upstream {
        companion object { @Volatile lateinit var remote: Remote }
        @Implementation fun resolve(host: String) = listOf(InetAddress.getByAddress(byteArrayOf(-64, 0, 2, 1)))
        @Implementation fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket =
            remote.also(register)
    }

    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val remote = Remote()
    private lateinit var proxy: TetherProxy
    private lateinit var session: AutoCloseable
    private lateinit var job: Future<*>
    private val started = CompletableFuture<Thread>()

    @Suppress("DEPRECATION", "UNCHECKED_CAST")
    private fun tunnel(rejectUpload: Boolean = false, test: (Socket) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = true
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
        Upstream.remote = remote
        proxy = TetherProxy(service, app, 0) { emptySet() }
        try {
            proxy.state(true, false)
            fun field(name: String) = TetherProxy::class.java.getDeclaredField(name).apply { isAccessible = true }.get(proxy)
            val workers = field("workers") as ThreadPoolExecutor
            if (rejectUpload) workers.maximumPoolSize = 1
            val sessions = field("sessions") as MutableSet<Any>
            ServerSocket(0, 1, loopback).use { listener ->
                Socket(loopback, listener.localPort).use { client ->
                    client.soTimeout = 3000
                    val binding = TetherProxy.Binding("usb0", TetherLink.Usb, loopback, 24)
                    val type = TetherProxy::class.java.declaredClasses.single { it.simpleName == "Session" }
                    val accepted = listener.accept()
                    session = type.declaredConstructors.single().apply { isAccessible = true }
                        .newInstance(proxy, binding, accepted) as AutoCloseable
                    sessions.add(session)
                    val run = type.getDeclaredMethod("run").apply { isAccessible = true }
                    job = workers.submit { started.complete(Thread.currentThread()); run.invoke(session) }
                    client.getOutputStream().write("CONNECT example.invalid:443 HTTP/1.1\r\nHost: example.invalid:443\r\n\r\n".toByteArray())
                    assertEquals("HTTP/1.1 200 Connection Established\r\n\r\n", String(client.getInputStream().readBytes()))
                    test(client)
                    job.get(3, TimeUnit.SECONDS)
                    assertTrue(sessions.isEmpty())
                    assertTrue(accepted.isClosed)
                    assertTrue(remote.isClosed)
                }
            }
        } finally {
            remote.resume.countDown()
            proxy.close()
            app.store.shareWithTether = false
        }
    }

    @Test fun serverFinAllowsLateUploadWithoutPolling() = tunnel { client ->
        val runner = started.get(3, TimeUnit.SECONDS)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (runner.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(Thread.State.WAITING, runner.state)
        assertFalse(job.isDone)
        val data = ByteArray(8192) { it.toByte() }
        client.getOutputStream().write(data)
        client.shutdownOutput()
        assertTrue(remote.writing.await(3, TimeUnit.SECONDS))
        assertFalse(job.isDone)
        remote.resume.countDown()
        job.get(3, TimeUnit.SECONDS)
        assertArrayEquals(data, remote.bytes.toByteArray())
    }

    @Test fun idleExpiryReleasesSessionEvenWithBlockedUpload() = tunnel { client ->
        client.getOutputStream().write(42)
        assertTrue(remote.writing.await(3, TimeUnit.SECONDS))
        session.javaClass.getDeclaredField("activity").apply { isAccessible = true }
            .setLong(session, System.nanoTime() - TimeUnit.SECONDS.toNanos(301))
        TetherProxy::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }.invoke(proxy)
        // The writer is released only by fixture cleanup, after the session has returned.
    }

    @Test fun stopDuringBlockedUpload() = tunnel { client ->
        client.getOutputStream().write(42)
        assertTrue(remote.writing.await(3, TimeUnit.SECONDS))
        proxy.close()
    }

    @Test fun repeatedCloseRacesUploadCompletion() = tunnel { client ->
        client.getOutputStream().write(42)
        client.shutdownOutput()
        assertTrue(remote.writing.await(3, TimeUnit.SECONDS))
        remote.resume.countDown()
        session.close()
        session.close()
    }

    @Test fun rejectedUploadStillClosesBothSockets() = tunnel(rejectUpload = true) {}
}
