@file:Suppress("DEPRECATION") // ShadowNetworkInfo

package com.muunkk.connectanytime

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.VpnService
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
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
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

/** Connect tapped with no network. Robolectric's uptime follows the host clock here, so the
 *  3 s and 6 s retry waits are real. Nothing leaves the machine: JNI is a stub. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], shadows = [OfflineConnectTest.Bridge::class, OfflineConnectTest.Sessions::class,
    OfflineConnectTest.Tun::class, StartupNetworkTest.Networks::class])
class OfflineConnectTest {
    @Implements(Store::class, isInAndroidSdk = false)
    class Sessions {
        @RealObject lateinit var store: Store
        @Implementation fun password() = "stub"
        @Implementation fun session() = if (store.hasSession) SAVED else null
        @Implementation fun saveSession(s: SavedSession, loginAt: Long?) {
            store.prefs.edit().putString("session", "stub").commit()
        }
    }

    /** One entry per call that had a network: only those can reach the server. */
    data class Contact(val kind: String, val network: Long, val at: Long)

    @Implements(NativeBridge::class, isInAndroidSdk = false)
    class Bridge {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
            val contacts = CopyOnWriteArrayList<Contact>()
            val ended = LinkedBlockingQueue<Int>()
            @Volatile var network = 0L
            @Volatile var duringOfflineLogin: () -> Unit = {}
            @Volatile var resumed: () -> Int = { 0 }
            @Volatile var detached = CountDownLatch(1)
            @Volatile var cancelled = CountDownLatch(1)
            @Volatile var canStop = true
        }
        @Implementation fun setNetwork(handle: Long) { network = handle }
        @Implementation fun create(s: ByteArray, u: ByteArray, p: ByteArray, cb: NativeBridge.Callbacks): Long {
            ended.clear() // Commands belong to one session.
            return 1L
        }
        @Implementation fun lookupCanStop() = canStop
        @Implementation fun resume(handle: Long, saved: Array<String>): Int {
            if (network == 0L) return -1
            contacts.add(Contact("resume", network, SystemClock.uptimeMillis()))
            return resumed()
        }
        @Implementation fun connect(handle: Long): Int {
            if (network == 0L) { duringOfflineLogin(); return NativeBridge.UNREACHABLE }
            contacts.add(Contact("login", network, SystemClock.uptimeMillis()))
            return 0
        }
        @Implementation fun abortBeforePassword(handle: Long) = false
        @Implementation fun error(handle: Long) = "offline"
        @Implementation fun saved(handle: Long) = arrayOf("https://example.invalid/", "stub", "example.invalid", "", "")
        @Implementation fun config(handle: Long) =
            arrayOf("192.0.2.9", "255.255.255.0", "", "192.0.2.1", "", "", "", "192.0.2.1", "", "", "", "1300")
        @Implementation fun run(handle: Long, fd: Int): Int = ended.take()
        @Implementation fun command(handle: Long, command: Int) {
            if (command == NativeBridge.DETACH) detached.countDown()
            if (command == NativeBridge.CANCEL) cancelled.countDown()
            if (command != NativeBridge.RECONNECT) ended.add(-4)
        }
        @Implementation fun free(handle: Long) {}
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

    private val app = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val controller = Robolectric.buildService(ConnectVpnService::class.java).create()
    private val service = controller.get()
    private val networks = shadowOf(service.getSystemService(ConnectivityManager::class.java)) as StartupNetworkTest.Networks
    private val queue = ConnectVpnService::class.java.getDeclaredField("queue")
        .apply { isAccessible = true }.get(service) as ExecutorService
    private val wifi = ShadowNetwork.newInstance(42)
    private val mobile = ShadowNetwork.newInstance(87)
    private val validated = caps(NetworkCapabilities.NET_CAPABILITY_INTERNET,
        NetworkCapabilities.NET_CAPABILITY_NOT_VPN, NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    private var tapped = 0L
    private var destroyed = false
    private val clock = Thread {
        var last = System.nanoTime() / 1_000_000
        try {
            while (true) {
                Thread.sleep(1)
                val now = System.nanoTime() / 1_000_000
                if (now > last) SystemClock.sleep(now - last)
                last = now
            }
        } catch (_: InterruptedException) {}
    }.apply { isDaemon = true }

    @Before fun offline() {
        networks.clearAllNetworks()
        Bridge.contacts.clear(); Bridge.ended.clear(); Bridge.network = 0
        Bridge.duringOfflineLogin = {}; Bridge.resumed = { 0 }; Bridge.detached = CountDownLatch(1)
        Bridge.cancelled = CountDownLatch(1); Bridge.canStop = true
        app.store.prefs.edit().clear().putString("user", "demo").putString("server", "example.invalid")
            .putString("session", "stub").commit()
        clock.start()
    }

    @After fun stop() {
        if (!destroyed) controller.destroy()
        val ended = queue.awaitTermination(5, TimeUnit.SECONDS)
        clock.interrupt(); clock.join()
        assertTrue(ended)
        assertTrue(networks.networkCallbacks.isEmpty())
        val application: Application = app
        if (application is Configuration.Provider) {
            // Finish background SQLite startup before Robolectric switches SDKs.
            WorkManager.getInstance(application).getWorkInfosByTag("offline-test").get(10, TimeUnit.SECONDS)
        }
    }

    private fun caps(vararg capabilities: Int) = ShadowNetworkCapabilities.newInstance().apply {
        capabilities.forEach { shadowOf(this).addCapability(it) }
    }
    private fun tap(id: Int = 1) { service.onStartCommand(Intent(ConnectVpnService.CONNECT), 0, id) }
    private fun connectOffline() { tapped = SystemClock.uptimeMillis(); tap() }
    private fun listener() = networks.registered.poll(2, TimeUnit.SECONDS) ?: error("Connect isn't waiting for a network")
    private fun up(network: Network, caps: NetworkCapabilities = validated) {
        networks.addNetwork(network, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true))
        networks.setNetworkCapabilities(network, caps)
    }
    private fun until(ms: Long, done: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return true
            Thread.sleep(1)
        }
        return done()
    }
    private fun awaitConnected(ms: Long) = assertTrue(until(ms) { ConnectApp.state.value.connected })
    private fun kinds() = Bridge.contacts.map { it.kind }
    private fun logins() = kinds().count { it == "login" }
    /** The first contact came with the scheduled attempt 3 s after the tap, as without the wait. */
    private fun assertScheduled(contact: Contact) = assertTrue("${contact.at - tapped}", contact.at - tapped in 2_990..3_900)

    @Test fun savedSessionRejoinsWhenAValidatedNetworkReturns() {
        connectOffline()
        val callback = listener()
        up(wifi)
        repeat(20) { callback.onCapabilitiesChanged(wifi, validated) }
        awaitConnected(1_500)
        assertEquals(listOf("resume"), kinds())
        assertEquals(wifi.networkHandle, Bridge.contacts[0].network)
        assertSame(callback, networks.removed.poll(1, TimeUnit.SECONDS))
        // Late callbacks and the original deadline change nothing.
        callback.onCapabilitiesChanged(wifi, validated)
        until(3_200) { false }
        assertEquals(listOf("resume"), kinds())
        assertTrue(app.store.hasSession)
    }

    @Test fun networkBackBeforeOrDuringTheAttempt() {
        Bridge.duringOfflineLogin = { up(wifi) }
        connectOffline()
        listener().onCapabilitiesChanged(wifi, validated) // Android reports existing networks on registration.
        awaitConnected(1_500)
        assertEquals(listOf("resume"), kinds())
    }

    @Test fun onlineConnectNeverListens() {
        up(wifi)
        connectOffline()
        awaitConnected(1_500)
        assertEquals(listOf("resume"), kinds())
        // The connected VPN's own watch registers now. On API 29 it's recorded here too.
        assertTrue(until(1_000) { networks.networkCallbacks.isNotEmpty() })
        assertEquals(emptyList<String>(), networks.registered.map { it.javaClass.name }.filter { "StartupNetwork" in it })
    }

    @Test fun returnDuringTheSecondWaitRejoins() {
        connectOffline()
        listener()
        val second = networks.registered.poll(5, TimeUnit.SECONDS) ?: error("no second wait")
        up(wifi)
        second.onCapabilitiesChanged(wifi, validated)
        awaitConnected(1_500)
        assertEquals(listOf("resume"), kinds())
    }

    @Test fun passwordLoginKeepsTheSchedule() {
        app.store.clearSession()
        connectOffline()
        until(300) { false }
        up(wifi)
        assertTrue(networks.registered.isEmpty())
        awaitConnected(4_500)
        assertEquals(listOf("login"), kinds())
        assertScheduled(Bridge.contacts[0])
    }

    @Test fun refusedSessionLogsInOnceOnSchedule() {
        Bridge.resumed = { NativeBridge.SESSION_ENDED }
        connectOffline()
        val callback = listener()
        up(wifi)
        repeat(20) { callback.onCapabilitiesChanged(wifi, validated) }
        assertTrue(until(1_500) { !app.store.hasSession })
        assertEquals(listOf("resume"), kinds())
        awaitConnected(4_500)
        assertEquals(listOf("resume", "login"), kinds())
        assertScheduled(Bridge.contacts[1])
    }

    @Test fun briefReturnNeverSendsAPassword() {
        Bridge.resumed = { networks.removeNetwork(wifi); NativeBridge.SESSION_ENDED }
        connectOffline()
        val callback = listener()
        up(wifi)
        callback.onCapabilitiesChanged(wifi, validated)
        assertTrue(until(1_500) { kinds().isNotEmpty() })
        until(3_300) { false }
        assertEquals(0, logins())
    }

    @Test fun flappingRejoinsWithoutALogin() {
        Bridge.resumed = { networks.removeNetwork(wifi); -1 }
        connectOffline()
        val first = listener()
        up(wifi)
        first.onCapabilitiesChanged(wifi, validated)
        assertTrue(until(1_500) { kinds().size == 1 })
        repeat(20) { first.onLost(wifi); first.onCapabilitiesChanged(wifi, validated) }
        val second = networks.registered.poll(5, TimeUnit.SECONDS) ?: error("no second wait")
        assertEquals(1, kinds().size)
        Bridge.resumed = { 0 }
        up(wifi)
        repeat(20) { second.onCapabilitiesChanged(wifi, validated) }
        awaitConnected(1_500)
        assertEquals(listOf("resume", "resume"), kinds())
    }

    @Test fun unvalidatedOrVpnNetworksWaitForTheSchedule() {
        connectOffline()
        val callback = listener()
        val portal = caps(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        val vpn = caps(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(vpn).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(vpn).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) // set by default
        up(mobile, vpn)
        up(wifi, portal)
        repeat(20) { callback.onCapabilitiesChanged(mobile, vpn); callback.onCapabilitiesChanged(wifi, portal) }
        awaitConnected(4_500)
        assertEquals(listOf("login"), kinds()) // as before this wait existed
        assertEquals(wifi.networkHandle, Bridge.contacts[0].network)
        assertScheduled(Bridge.contacts[0])
    }

    @Test fun noCallbackLeavesTheScheduledAttempt() {
        connectOffline()
        listener()
        up(wifi)
        awaitConnected(4_500)
        assertEquals(listOf("login"), kinds())
        assertScheduled(Bridge.contacts[0])
    }

    @Test fun hungRejoinYieldsToTheScheduledAttemptOnTheNewNetwork() {
        Bridge.resumed = { assertTrue(Bridge.detached.await(5, TimeUnit.SECONDS)); -1 }
        connectOffline()
        val callback = listener()
        up(wifi)
        callback.onCapabilitiesChanged(wifi, validated)
        assertTrue(until(1_500) { kinds().isNotEmpty() })
        networks.removeNetwork(wifi)
        up(mobile)
        awaitConnected(4_500)
        assertEquals(listOf("resume", "login"), kinds())
        assertEquals(mobile.networkHandle, Bridge.contacts[1].network)
        assertScheduled(Bridge.contacts[1])
    }

    @Test fun lookupThatCannotStopLeavesOnlyTheScheduledAttempt() {
        Bridge.canStop = false
        connectOffline()
        val callback = listener()
        up(wifi)
        repeat(20) { callback.onCapabilitiesChanged(wifi, validated) }
        awaitConnected(4_500)
        assertEquals(listOf("login"), kinds())
        assertScheduled(Bridge.contacts[0])
    }

    @Test fun rejoinThatSucceedsAsItIsDetachedLeavesTheScheduledAttempt() {
        Bridge.resumed = { assertTrue(Bridge.detached.await(5, TimeUnit.SECONDS)); 0 }
        connectOffline()
        val callback = listener()
        up(wifi)
        callback.onCapabilitiesChanged(wifi, validated)
        val shown = mutableSetOf<String>()
        assertTrue(until(4_500) { ConnectApp.state.value.let { shown.add(it.status); it.connected } })
        until(300) { shown.add(ConnectApp.state.value.status); false }
        assertFalse("$shown", "Reconnecting…" in shown)
        assertEquals(listOf("resume", "login"), kinds())
        assertScheduled(Bridge.contacts[1])
    }

    private fun assertDisconnects(callback: NetworkCallback, contacts: Int = 0) {
        val from = System.nanoTime()
        service.onStartCommand(Intent(ConnectVpnService.DISCONNECT), 0, 2)
        queue.submit {}.get(1, TimeUnit.SECONDS)
        val took = (System.nanoTime() - from) / 1_000_000
        assertTrue("$took ms", took < 500)
        assertTrue(networks.networkCallbacks.isEmpty())
        up(wifi)
        repeat(20) { callback.onCapabilitiesChanged(wifi, validated) }
        until(200) { false }
        assertEquals(contacts, kinds().size)
        assertFalse(ConnectApp.state.value.busy)
        assertFalse(app.store.hasSession)
    }

    @Test fun disconnectWhileWaiting() {
        connectOffline()
        assertDisconnects(listener())
    }

    @Test fun disconnectDuringTheRejoin() {
        Bridge.resumed = { assertTrue(Bridge.cancelled.await(2, TimeUnit.SECONDS)); -1 }
        connectOffline()
        val callback = listener()
        up(wifi)
        callback.onCapabilitiesChanged(wifi, validated)
        assertTrue(until(1_500) { kinds().isNotEmpty() })
        assertDisconnects(callback, contacts = 1)
    }

    @Test fun destroyWhileWaiting() {
        connectOffline()
        val callback = listener()
        destroyed = true
        controller.destroy()
        assertTrue(queue.awaitTermination(500, TimeUnit.MILLISECONDS))
        assertSame(callback, networks.removed.poll())
        up(wifi)
        callback.onCapabilitiesChanged(wifi, validated)
        assertTrue(kinds().isEmpty())
    }

    @Test fun secondTapWhileWaitingAddsNothing() {
        connectOffline()
        val callback = listener()
        repeat(3) { tap(it + 2) }
        until(200) { false }
        assertTrue(kinds().isEmpty() && networks.registered.isEmpty())
        up(wifi)
        callback.onCapabilitiesChanged(wifi, validated)
        awaitConnected(1_500)
        until(200) { false }
        assertEquals(listOf("resume"), kinds())
    }

    private companion object {
        val SAVED = SavedSession("example.invalid", "demo", "https://example.invalid/", "stub", "example.invalid", "")
    }
}
