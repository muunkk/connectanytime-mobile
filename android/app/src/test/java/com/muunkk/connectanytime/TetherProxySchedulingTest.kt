package com.muunkk.connectanytime

import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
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
class TetherProxySchedulingTest {
    // ConnectApp also observes preferences and publishes a fallback while disconnected.
    @Before fun connectVpn() { ConnectApp.mutableState.value = VpnState(connected = true) }

    @After fun resetVpn() { ConnectApp.mutableState.value = VpnState() }

    private fun TetherProxy.field(name: String) =
        TetherProxy::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

    // Drain immediate events without waiting for a periodic tick to repair missed updates.
    private fun TetherProxy.drain() {
        ShadowLooper.idleMainLooper()
        (field("timer") as ScheduledExecutorService).submit {}.get(5, TimeUnit.SECONDS)
    }

    @Test fun eitherShareKeepsOneTimerAndLastDisableStopsItEvenDuringReconnect() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = false
        app.store.shareOverHotspot = false
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val proxy = TetherProxy(service, app, 0) { emptySet() }
        try {
            proxy.state(true, false)
            proxy.drain()
            assertNull(proxy.field("rescan"))

            app.store.shareWithTether = true
            proxy.drain()
            val first = proxy.field("rescan") as ScheduledFuture<*>
            assertTrue(ConnectApp.tetherShare.value is TetherShare.Active)
            app.store.shareOverHotspot = true
            proxy.drain()
            app.store.shareWithTether = false
            proxy.state(false, true)
            proxy.drain()
            assertSame(first, proxy.field("rescan"))
            assertFalse(first.isDone)
            assertEquals(TetherShare.WaitingForVpn, ConnectApp.tetherShare.value)

            app.store.shareOverHotspot = false
            proxy.drain()
            assertTrue(first.isCancelled)
            assertNull(proxy.field("rescan"))
            assertEquals(TetherShare.Off, ConnectApp.tetherShare.value)
            assertEquals(TetherUsage(), ConnectApp.tetherUsage.value)

            app.store.shareOverHotspot = true
            proxy.drain()
            val resumed = proxy.field("rescan") as ScheduledFuture<*>
            assertFalse(resumed.isDone)
            proxy.close()
            assertTrue(resumed.isCancelled)
        } finally {
            proxy.close()
            app.store.shareWithTether = false
            app.store.shareOverHotspot = false
        }
    }

    @Test fun clearingPreferencesReleasesManualListenerDuringReconnectAndReenableRebinds() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = true
        app.store.shareOverHotspot = false
        app.store.proxySetup = ProxySetup.Manual
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val address = InetAddress.getByName("127.0.0.1")
        val binding = TetherProxy.Binding("usb0", TetherLink.Usb, address, 24)
        val port = ServerSocket(0, 1, address).use { it.localPort }
        TetherProxy(service, app, port) { setOf(binding) }.use { proxy ->
            proxy.drain()
            val initial = proxy.field("rescan") as ScheduledFuture<*>
            proxy.state(true, false)
            proxy.drain()
            val active = TetherShare.Active(port, TetherShare.Link.Sharing("127.0.0.1"))
            assertEquals(active, ConnectApp.tetherShare.value)
            proxy.state(false, true)
            proxy.drain()
            assertThrows(java.net.BindException::class.java) { ServerSocket(port, 1, address).close() }

            // Android 11+ delivers clear() with a null key.
            app.store.prefs.edit().clear().apply()
            proxy.drain()
            assertTrue(initial.isCancelled)
            assertEquals(TetherShare.Off, ConnectApp.tetherShare.value)
            ServerSocket(port, 1, address).close()

            proxy.state(true, false)
            proxy.drain()
            assertNull(proxy.field("rescan"))
            app.store.shareWithTether = true
            proxy.drain()
            assertEquals(active, ConnectApp.tetherShare.value)
        }
        ServerSocket(port, 1, address).close()
    }

    @Test fun backgroundWritesUseLatestPreferencesAndLateCallbacksCannotReviveClosedProxy() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = false
        app.store.shareOverHotspot = false
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        fun writeUsb(vararg values: Boolean) {
            val task = FutureTask { values.forEach { app.store.shareWithTether = it } }
            Thread(task).start()
            task.get(5, TimeUnit.SECONDS)
        }
        TetherProxy(service, app, 0) { emptySet() }.use { proxy ->
            proxy.state(true, false)
            proxy.drain()
            writeUsb(true, false, true)
            proxy.drain()
            assertEquals(TetherShare.Active(0, TetherShare.Link.Waiting), ConnectApp.tetherShare.value)
            val timer = proxy.field("timer") as ScheduledExecutorService
            writeUsb(false)
            proxy.drain()
            assertNull(proxy.field("rescan"))
            writeUsb(true)
            // The main looper has not delivered the last enable yet.
            proxy.close()
            ShadowLooper.idleMainLooper()
            assertTrue(timer.awaitTermination(5, TimeUnit.SECONDS))
            assertNull(proxy.field("rescan"))
            assertEquals(TetherShare.VpnNotConnected, ConnectApp.tetherShare.value)
        }
        // A replacement must pick up that enable even though it missed the callback.
        TetherProxy(service, app, 0) { emptySet() }.use { replacement ->
            replacement.drain()
            assertNotNull(replacement.field("rescan"))
            replacement.state(true, false)
            replacement.drain()
            assertEquals(TetherShare.Active(0, TetherShare.Link.Waiting), ConnectApp.tetherShare.value)
        }
    }

    @Test fun vpnWatchdogRecoversSuppressedEnableWithoutAnotherProxyEvent() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = false
        app.store.shareOverHotspot = false
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val tick = ConnectVpnService::class.java.getDeclaredMethod("checkReconnect").apply { isAccessible = true }
        val binding = TetherProxy.Binding("usb0", TetherLink.Usb, InetAddress.getByName("127.0.0.1"), 24)
        TetherProxy(service, app, 0) { setOf(binding) }.use { proxy ->
            ConnectVpnService::class.java.getDeclaredField("tetherProxy").apply { isAccessible = true }.set(service, proxy)
            proxy.state(true, false)
            proxy.drain()
            tick.invoke(service)
            proxy.drain()
            assertNull(proxy.field("rescan"))

            val listener = proxy.field("prefsListener") as SharedPreferences.OnSharedPreferenceChangeListener
            app.store.prefs.unregisterOnSharedPreferenceChangeListener(listener)
            app.store.shareWithTether = true
            proxy.drain()
            assertNull(proxy.field("rescan"))
            assertEquals(TetherShare.Off, ConnectApp.tetherShare.value)

            tick.invoke(service)
            proxy.drain()
            val resumed = proxy.field("rescan") as ScheduledFuture<*>
            assertEquals(TetherShare.Active(0, TetherShare.Link.Sharing("127.0.0.1")), ConnectApp.tetherShare.value)
            tick.invoke(service)
            proxy.drain()
            assertSame(resumed, proxy.field("rescan"))

            proxy.close()
            tick.invoke(service)
            assertTrue(resumed.isCancelled)
            assertNull(proxy.field("rescan"))
        }
    }

    @Test fun enabledTimerRescansAndQueuedEventsCannotRestartItAfterClose() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = true
        app.store.shareOverHotspot = false
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val tick = CountDownLatch(1)
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        val proxy = TetherProxy(service, app, 0) {
            if (armed.get()) tick.countDown()
            emptySet()
        }
        try {
            proxy.state(true, false)
            proxy.drain()
            armed.set(true)
            assertTrue(tick.await(5, TimeUnit.SECONDS))
            val timer = proxy.field("timer") as ScheduledExecutorService
            synchronized(proxy) {
                proxy.state(false, true)
                proxy.close()
            }
            assertTrue(timer.awaitTermination(5, TimeUnit.SECONDS))
            assertNull(proxy.field("rescan"))
            assertEquals(TetherShare.VpnNotConnected, ConnectApp.tetherShare.value)
        } finally {
            proxy.close()
            app.store.shareWithTether = false
        }
    }
}
