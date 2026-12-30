@file:Suppress("DEPRECATION") // ShadowNetworkInfo

package com.muunkk.connectanytime

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.NetworkRequest
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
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
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], shadows = [StartupNetworkTest.Bridge::class, StartupNetworkTest.Session::class,
    StartupNetworkTest.Networks::class])
class StartupNetworkTest {
    @Implements(Store::class, isInAndroidSdk = false)
    class Session {
        @Implementation fun session() = SavedSession("example.invalid", "demo", "test", "stub", "example.invalid", "")
        @Implementation fun password() = "stub"
    }

    @Implements(NativeBridge::class, isInAndroidSdk = false)
    class Bridge {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
            val attempts = LinkedBlockingQueue<Long>()
            var slow = false
            val logins = LinkedBlockingQueue<Int>()
            var duringResume: () -> Unit = {}
            var result = -1
            var canStop = true
            var detached = CountDownLatch(0)
        }
        private var network = 0L
        @Implementation fun setNetwork(handle: Long) { network = handle }
        @Implementation fun create(s: ByteArray, u: ByteArray, p: ByteArray, cb: NativeBridge.Callbacks) = 1L
        @Implementation fun resume(handle: Long, saved: Array<String>): Int {
            if (slow) SystemClock.sleep(5100) // Advance Robolectric uptime past the first retry.
            attempts.add(network)
            duringResume()
            return result.also { result = -1 } // Ordinary transport failure, including a validated but unreachable server.
        }
        @Implementation fun error(handle: Long) = "offline"
        @Implementation fun free(handle: Long) {}
        @Implementation fun lookupCanStop() = canStop
        @Implementation fun connect(handle: Long): Int { logins.add(attempts.size); return -1 }
        @Implementation fun command(handle: Long, command: Int) { if (command == NativeBridge.DETACH) detached.countDown() }
    }

    @Implements(ConnectivityManager::class)
    class Networks : ShadowConnectivityManager() {
        val registered = LinkedBlockingQueue<NetworkCallback>()
        val removed = LinkedBlockingQueue<NetworkCallback>()
        var denyFirst = false
        var duringRemoval: () -> Unit = {}
        @Implementation override fun registerNetworkCallback(request: NetworkRequest, callback: NetworkCallback) {
            if (denyFirst) {
                denyFirst = false
                SystemClock.sleep(5000)
                throw SecurityException()
            }
            super.registerNetworkCallback(request, callback)
            registered.add(callback)
        }
        @Implementation override fun unregisterNetworkCallback(callback: NetworkCallback) {
            super.unregisterNetworkCallback(callback)
            duringRemoval()
            removed.add(callback)
        }
    }

    private val app = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val controller = Robolectric.buildService(ConnectVpnService::class.java).create()
    private val service = controller.get()
    private val networks = shadowOf(service.getSystemService(ConnectivityManager::class.java)) as Networks
    private val queue = ConnectVpnService::class.java.getDeclaredField("queue")
        .apply { isAccessible = true }.get(service) as ExecutorService
    private val wifi = ShadowNetwork.newInstance(42)
    private val caps = ShadowNetworkCapabilities.newInstance().apply {
        shadowOf(this).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(this).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(this).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    @Before fun offline() {
        networks.clearAllNetworks()
        Bridge.attempts.clear()
        Bridge.slow = false
        Bridge.logins.clear()
        Bridge.result = -1
        Bridge.canStop = true
        Bridge.duringResume = {}
        app.store.prefs.edit().clear().putString("user", "demo").putString("server", "example.invalid")
            .putString("session", "stub").commit()
    }

    @After fun stop() {
        controller.destroy()
        assertTrue(queue.awaitTermination(5, TimeUnit.SECONDS))
        assertTrue(networks.networkCallbacks.isEmpty())
    }

    @After fun awaitWorkManagerStartup() {
        // Finish background SQLite startup before Robolectric switches SDKs.
        val application: Application = app
        if (application is Configuration.Provider) {
            WorkManager.getInstance(application).getWorkInfosByTag("startup-test").get(10, TimeUnit.SECONDS)
        }
    }

    private fun start(): NetworkCallback {
        service.onStartCommand(Intent(ConnectVpnService.AUTOMATIC), 0, 1)
        return networks.registered.poll(3, TimeUnit.SECONDS) ?: error("no startup callback")
    }

    private fun disconnect() {
        service.onStartCommand(Intent(ConnectVpnService.DISCONNECT), 0, 2)
        queue.submit {}.get(3, TimeUnit.SECONDS)
        assertFalse(app.store.hasSession)
        assertTrue(Bridge.attempts.isEmpty())
    }

    private fun restore() {
        networks.addNetwork(wifi, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true))
        networks.setNetworkCapabilities(wifi, caps)
    }

    @Test fun onlyValidatedPhysicalReturnWakesOnce() {
        val callback = start()
        restore()
        callback.onAvailable(wifi)
        for (missing in listOf(NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_NOT_VPN, NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            val partial = NetworkCapabilities(caps)
            shadowOf(partial).removeCapability(missing)
            callback.onCapabilitiesChanged(wifi, partial)
            assertFalse(partial.validatedPhysical())
        }
        val vpn = NetworkCapabilities(caps)
        shadowOf(vpn).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        callback.onCapabilitiesChanged(wifi, vpn)
        assertFalse(vpn.validatedPhysical())
        assertNull(networks.removed.poll(50, TimeUnit.MILLISECONDS))
        repeat(20) { callback.onCapabilitiesChanged(wifi, caps) }
        assertSame(callback, networks.removed.poll(2, TimeUnit.SECONDS))
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun validationJustBeforeDeadlineUsesOnlyTheScheduledAttempt() {
        val callback = start()
        restore()
        SystemClock.sleep(4950) // Advance Robolectric uptime to 50 ms before retry.
        callback.onCapabilitiesChanged(wifi, caps)
        assertSame(callback, networks.removed.poll(2, TimeUnit.SECONDS))
        assertNull(Bridge.attempts.poll(100, TimeUnit.MILLISECONDS))
        SystemClock.sleep(50)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun slowFailedEarlyResumeKeepsTheScheduledRetry() {
        Bridge.slow = true
        val callback = start()
        restore()
        callback.onCapabilitiesChanged(wifi, caps)
        repeat(2) { assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS)) }
        disconnect()
    }

    @Test fun hungEarlyResumeYieldsToTheScheduledRetryOnTheNewNetwork() {
        val callback = start()
        restore()
        SystemClock.sleep(4000)
        Bridge.detached = CountDownLatch(1)
        val yielded = LinkedBlockingQueue<Boolean>()
        Bridge.duringResume = {
            Bridge.duringResume = {}
            yielded.add(Bridge.detached.await(3, TimeUnit.SECONDS)) // One second of the wait remains.
        }
        callback.onCapabilitiesChanged(wifi, caps)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        val mobile = ShadowNetwork.newInstance(87)
        networks.removeNetwork(wifi)
        networks.addNetwork(mobile, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_MOBILE, 0, true, true))
        networks.setNetworkCapabilities(mobile, caps)
        assertEquals(true, yielded.poll(4, TimeUnit.SECONDS))
        SystemClock.sleep(1000)
        assertEquals(mobile.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun resumeThatSucceedsAsItIsDetachedLeavesTheScheduledRetry() {
        val callback = start()
        restore()
        SystemClock.sleep(4700)
        Bridge.detached = CountDownLatch(1)
        Bridge.duringResume = {
            Bridge.duringResume = {}
            assertTrue(Bridge.detached.await(3, TimeUnit.SECONDS))
            Bridge.result = 0
        }
        callback.onCapabilitiesChanged(wifi, caps)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        SystemClock.sleep(300)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun lookupThatCannotStopLeavesOnlyTheScheduledAttempt() {
        Bridge.canStop = false
        val callback = start()
        restore()
        SystemClock.sleep(4700)
        callback.onCapabilitiesChanged(wifi, caps)
        assertSame(callback, networks.removed.poll(2, TimeUnit.SECONDS))
        assertNull(Bridge.attempts.poll(100, TimeUnit.MILLISECONDS))
        SystemClock.sleep(300)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun connectDuringEarlyResumeKeepsTheScheduledResumeBeforeLogin() {
        val callback = start()
        restore()
        SystemClock.sleep(4700)
        Bridge.duringResume = {
            Bridge.duringResume = {}
            service.onStartCommand(Intent(ConnectVpnService.CONNECT), 0, 2)
        }
        callback.onCapabilitiesChanged(wifi, caps)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        assertNull(Bridge.logins.poll(100, TimeUnit.MILLISECONDS))
        SystemClock.sleep(300)
        // The login sees the scheduled resume already recorded, and there is only one.
        assertEquals(1, Bridge.logins.poll(2, TimeUnit.SECONDS))
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        queue.submit {}.get(3, TimeUnit.SECONDS)
        assertTrue(Bridge.logins.isEmpty() && Bridge.attempts.isEmpty())
    }

    @Test fun registrationFailureStillAllowsRecoveryDuringSecondWait() {
        networks.denyFirst = true
        val callback = start()
        restore()
        callback.onCapabilitiesChanged(wifi, caps)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun staleReturnsLeaveTheSameWaitOpenForRealRecovery() {
        val callback = start()
        repeat(20) { callback.onCapabilitiesChanged(wifi, caps) }
        assertNull(Bridge.attempts.poll(50, TimeUnit.MILLISECONDS))
        assertTrue(networks.removed.isEmpty())
        restore()
        repeat(20) { callback.onCapabilitiesChanged(wifi, caps) }
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        assertSame(callback, networks.removed.poll(2, TimeUnit.SECONDS))
        assertTrue(networks.registered.isEmpty())
        disconnect()
    }

    @Test fun validationLostDuringRemovalLeavesOnlyTheScheduledAttempt() {
        val callback = start()
        restore()
        val unvalidated = NetworkCapabilities(caps)
        shadowOf(unvalidated).removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        networks.duringRemoval = { networks.setNetworkCapabilities(wifi, unvalidated) }
        SystemClock.sleep(4700)
        callback.onCapabilitiesChanged(wifi, caps)
        assertSame(callback, networks.removed.poll(2, TimeUnit.SECONDS))
        repeat(20) {
            callback.onLost(wifi)
            callback.onCapabilitiesChanged(wifi, caps)
        }
        assertNull(Bridge.attempts.poll(100, TimeUnit.MILLISECONDS))
        assertTrue(networks.registered.isEmpty())
        networks.setNetworkCapabilities(wifi, caps)
        SystemClock.sleep(300)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun handoffDuringRemovalUsesTheValidatedReplacement() {
        val callback = start()
        restore()
        val mobile = ShadowNetwork.newInstance(87)
        networks.duringRemoval = {
            networks.removeNetwork(wifi)
            networks.addNetwork(mobile, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_MOBILE, 0, true, true))
            networks.setNetworkCapabilities(mobile, caps)
        }
        callback.onCapabilitiesChanged(wifi, caps)
        assertEquals(mobile.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun staleReturnsCannotExtendTheDeadlineOrAdvanceManualLogin() {
        val callback = start()
        callback.onCapabilitiesChanged(wifi, caps)
        assertNull(Bridge.attempts.poll(50, TimeUnit.MILLISECONDS))
        SystemClock.sleep(4800)
        service.onStartCommand(Intent(ConnectVpnService.CONNECT), 0, 2)
        restore()
        callback.onCapabilitiesChanged(wifi, caps)
        assertSame(callback, networks.removed.poll(2, TimeUnit.SECONDS))
        assertNull(Bridge.attempts.poll(50, TimeUnit.MILLISECONDS))
        SystemClock.sleep(200)
        assertEquals(wifi.networkHandle, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        disconnect()
    }

    @Test fun disconnectDuringWaitDropsLateReturns() {
        val callback = start()
        disconnect()
        assertSame(callback, networks.removed.poll(2, TimeUnit.SECONDS))
        callback.onCapabilitiesChanged(wifi, caps)
        assertTrue(Bridge.attempts.isEmpty())
    }

    @Test fun manualStartAttemptsImmediatelyWithoutListening() {
        service.onStartCommand(Intent(ConnectVpnService.CONNECT), 0, 1)
        assertEquals(0L, Bridge.attempts.poll(2, TimeUnit.SECONDS))
        queue.submit {}.get(3, TimeUnit.SECONDS)
        assertTrue(networks.registered.isEmpty())
    }
}
