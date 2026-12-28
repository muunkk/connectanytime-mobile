package com.muunkk.connectanytime

import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [35], shadows = [TetherProxyTest.ShadowNativeBridge::class])
class TetherProxySchedulingTest {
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
