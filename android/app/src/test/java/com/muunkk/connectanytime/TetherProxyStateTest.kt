package com.muunkk.connectanytime

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import java.net.InetAddress
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35], shadows = [TetherProxyTest.ShadowNativeBridge::class])
class TetherProxyStateTest {
    @After fun awaitWorkManagerStartup() {
        // Finish background SQLite startup before Robolectric switches SDKs.
        val app = ApplicationProvider.getApplicationContext<Application>()
        if (app is Configuration.Provider) {
            WorkManager.getInstance(app).getWorkInfosByTag("startup-test").get(10, TimeUnit.SECONDS)
        }
    }

    private fun TetherProxy.field(name: String) =
        TetherProxy::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

    @Test fun queuedChangesShareOneScanButChangesDuringDiscoveryGetAnother() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.shareWithTether = true
        app.store.shareOverHotspot = false
        val service = Robolectric.buildService(ConnectVpnService::class.java).get()
        val binding = TetherProxy.Binding("usb0", TetherLink.Usb, InetAddress.getByName("127.0.0.1"), 24)
        var scans = 0
        lateinit var proxy: TetherProxy
        proxy = TetherProxy(service, app, 0) {
            scans++
            if (scans == 1) {
                proxy.state(true, false)
                error("interface disappeared")
            }
            setOf(binding)
        }
        val timer = proxy.field("timer") as ScheduledExecutorService
        fun drain() = timer.submit {}.get(5, TimeUnit.SECONDS)
        proxy.use {
            // Run the burst on the timer so none of its scans can start until it returns.
            timer.submit {
                repeat(60) { proxy.state(false, true) }
            }.get(5, TimeUnit.SECONDS)
            drain()
            drain() // the follow-up can be behind the first barrier
            assertEquals(2, scans)
            val active = TetherShare.Active(0, TetherShare.Link.Sharing("127.0.0.1"))
            assertEquals(active, ConnectApp.tetherShare.value)

            (proxy.field("meter") as UsageMeter).traffic(TetherLink.Usb, "127.0.0.2", true, 42, System.nanoTime())
            proxy.state(false, true)
            drain()
            assertEquals(TetherShare.WaitingForVpn, ConnectApp.tetherShare.value)
            assertEquals(42L, ConnectApp.tetherUsage.value.usb.up)
            proxy.state(true, false)
            drain()
            assertEquals(active, ConnectApp.tetherShare.value)
            assertEquals(42L, ConnectApp.tetherUsage.value.usb.up)

            timer.submit {
                proxy.state(false, true)
                proxy.state(false, false)
            }.get(5, TimeUnit.SECONDS)
            drain()
            assertEquals(TetherShare.VpnNotConnected, ConnectApp.tetherShare.value)
            assertEquals(TetherUsage(), ConnectApp.tetherUsage.value)
        }
        proxy.state(true, false)
        assertTrue(timer.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(TetherShare.VpnNotConnected, ConnectApp.tetherShare.value)
        assertEquals(TetherUsage(), ConnectApp.tetherUsage.value)
    }
}
