package com.muunkk.connectanytime

import android.app.Application
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.RouteInfo
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 35])
class NetworkWatchTest {
    private val wifi = ShadowNetwork.newInstance(42)
    private val caps = ShadowNetworkCapabilities.newInstance()
    private val events = mutableListOf<Pair<Network?, String>>()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val watch = NetworkWatch(app.getSystemService(ConnectivityManager::class.java)) { n, id ->
        events.add(n to id)
    }
    private val callback = NetworkWatch::class.java.getDeclaredField("callback")
        .apply { isAccessible = true }.get(watch) as ConnectivityManager.NetworkCallback

    private fun link(name: String, vararg gateways: String) = LinkProperties().apply {
        interfaceName = name
        // The three-argument constructor is hidden from the public SDK.
        val route = RouteInfo::class.java.getDeclaredConstructor(
            IpPrefix::class.java, InetAddress::class.java, String::class.java
        ).apply { isAccessible = true }
        gateways.forEachIndexed { i, gateway ->
            val prefix = IpPrefix(InetAddress.getByName("10.0.$i.0"), 24)
            addRoute(route.newInstance(prefix, InetAddress.getByName(gateway), name))
        }
    }

    @Test fun capabilitiesRepublishTheLastLinkSnapshotUntilPropertiesChange() {
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, caps)
        val properties = link("wlan0", "192.168.1.2", "192.168.1.1")
        callback.onLinkPropertiesChanged(wifi, properties)
        properties.interfaceName = "wlan1"
        repeat(2) { callback.onCapabilitiesChanged(wifi, caps) }
        callback.onLinkPropertiesChanged(wifi, properties)
        val replacement = link("wlan1", "192.168.2.1")
        repeat(2) { callback.onLinkPropertiesChanged(wifi, replacement) }
        callback.onCapabilitiesChanged(wifi, caps)

        val first = wifi to "$wifi,wlan0,[192.168.1.1, 192.168.1.2]"
        val renamed = wifi to "$wifi,wlan1,[192.168.1.1, 192.168.1.2]"
        val last = wifi to "$wifi,wlan1,[192.168.2.1]"
        assertEquals(listOf(first, first, first, renamed, last, last, last), events)
        assertSame(events[0].second, events[2].second)
        assertSame(events[5].second, events[6].second)
    }

    @Test fun availabilityClearsTheOldLinkAndLossPublishesOfflineOnlyOnce() {
        val other = ShadowNetwork.newInstance(76)
        callback.onAvailable(wifi)
        callback.onLinkPropertiesChanged(wifi, link("wlan0"))
        callback.onAvailable(other)
        callback.onCapabilitiesChanged(wifi, caps)
        callback.onCapabilitiesChanged(other, caps)
        callback.onLost(wifi)
        callback.onLinkPropertiesChanged(other, link("eth0"))
        callback.onLost(other)
        callback.onCapabilitiesChanged(other, caps)
        callback.onLost(other)
        assertEquals(listOf(wifi to "$wifi,wlan0,[]", other to "$other,eth0,[]", null to "offline"), events)
    }
}
