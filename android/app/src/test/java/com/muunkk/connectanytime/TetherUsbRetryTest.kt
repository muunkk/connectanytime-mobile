package com.muunkk.connectanytime

import android.content.BroadcastReceiver
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [35], shadows = [TetherProxyTest.ShadowNativeBridge::class])
class TetherUsbRetryTest {
    private val app = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val service = Robolectric.buildService(ConnectVpnService::class.java).get()
    private val address = InetAddress.getByName("127.0.0.1")
    private val port = ServerSocket(0, 1, address).use { it.localPort }
    private val binding = TetherProxy.Binding("rndis0", TetherLink.Usb, address, 8)
    private lateinit var proxy: TetherProxy
    private lateinit var timer: ScheduledExecutorService
    private lateinit var receiver: BroadcastReceiver
    private var scans = 0
    private var discover: () -> Set<TetherProxy.Binding> = { emptySet() }

    private fun field(name: String) =
        TetherProxy::class.java.getDeclaredField(name).apply { isAccessible = true }.get(proxy)

    @Before fun start() {
        app.store.shareWithTether = true
        app.store.shareOverHotspot = false
        app.store.proxySetup = ProxySetup.Automatic
        proxy = TetherProxy(service, app, port) { scans++; discover() }
        timer = field("timer") as ScheduledExecutorService
        receiver = field("tetherReceiver") as BroadcastReceiver
        proxy.state(true, false)
        drain()
        scans = 0
    }

    @After fun stop() {
        proxy.close()
        app.store.shareWithTether = false
        app.store.proxySetup = ProxySetup.Manual
    }

    private fun broadcast(vararg names: String) {
        receiver.onReceive(service, Intent(TETHER_STATE_CHANGED).putStringArrayListExtra("tetherArray", arrayListOf(*names)))
    }

    private fun drain() = timer.submit {}.get(5, TimeUnit.SECONDS)
    private fun assertNoRetry() {
        drain()
        assertNull(field("usbRetry"))
    }
    // Pass two retry windows on the same executor, well before the next regular scan.
    private fun settle() {
        drain()
        timer.schedule({}, 400, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS)
        assertNull(field("usbRetry"))
    }
    private fun connect() = Socket().use { it.connect(InetSocketAddress(address, port), 1000) }

    @Test fun lateUsbBindsOnceAndRemovalStillClosesThePort() {
        discover = { if (scans == 1) emptySet() else setOf(binding) }
        broadcast("rndis0")
        settle()
        assertEquals(2, scans)
        connect()
        discover = { emptySet() }
        broadcast()
        drain()
        assertThrows(java.net.ConnectException::class.java) { connect() }
        discover = { setOf(binding) }
        broadcast("rndis0")
        assertNoRetry()
        assertEquals(4, scans)
        connect()
    }

    @Test fun unrelatedOrUnknownListsDoNotRetryAndAnEarlyUpdateCancelsPendingDiscovery() {
        broadcast("wlan1", "eth0")
        assertNoRetry()
        receiver.onReceive(service, Intent(TETHER_STATE_CHANGED))
        assertNoRetry()
        broadcast("rndis0")
        drain()
        discover = { setOf(binding) }
        broadcast("rndis0")
        settle()
        assertEquals(4, scans)
        connect()
    }

    @Test fun repeatedBroadcastsKeepImmediateScansButCannotStartAPollingLoop() {
        repeat(20) { broadcast("rndis0") }
        settle()
        assertEquals(21, scans)
        broadcast("rndis0", "wlan1")
        broadcast("rndis0")
        assertNoRetry()
        assertEquals(23, scans)
    }

    @Test fun replacementGetsItsOwnRetryAndRemovalCancelsIt() {
        broadcast("rndis0")
        drain()
        broadcast("usb0")
        settle()
        assertEquals(3, scans)
        broadcast("ncm0")
        drain()
        broadcast()
        settle()
        assertEquals(5, scans)
    }

    @Test fun failedDiscoveryAndPortConflictsAreLeftToNormalRescans() {
        discover = { throw SecurityException() }
        broadcast("usb0")
        assertNoRetry()
        assertEquals(1, scans)
        ServerSocket(port, 1, address).use {
            discover = { setOf(binding) }
            broadcast("rndis0")
            assertNoRetry()
            assertEquals(2, scans)
            assertEquals(TetherShare.Link.PortInUse, (ConnectApp.tetherShare.value as TetherShare.Active).usb)
        }
    }

    @Test fun reconnectDisableAndCloseInvalidatePendingWork() {
        broadcast("rndis0")
        drain()
        discover = { setOf(binding) }
        proxy.state(false, true)
        settle()
        assertEquals(2, scans)
        assertEquals(TetherShare.WaitingForVpn, ConnectApp.tetherShare.value)
        assertThrows(java.net.ConnectException::class.java) { connect() }
        discover = { emptySet() }
        proxy.state(true, false)
        broadcast("usb0")
        drain()
        app.store.shareWithTether = false
        ShadowLooper.idleMainLooper()
        assertNoRetry()
        app.store.shareWithTether = true
        ShadowLooper.idleMainLooper()
        broadcast("ncm0")
        drain()
        assertNotNull(field("usbRetry"))
        proxy.close()
        broadcast("rndis0")
        assertTrue(timer.awaitTermination(5, TimeUnit.SECONDS))
        assertNull(field("usbRetry"))
        assertEquals(TetherShare.VpnNotConnected, ConnectApp.tetherShare.value)
    }
}
