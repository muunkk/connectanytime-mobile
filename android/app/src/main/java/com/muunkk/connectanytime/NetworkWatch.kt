package com.muunkk.connectanytime

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build

/** Watch the best physical network, not our VPN. Identity includes gateways so
 * Wi-Fi to Wi-Fi is visible even when both use wlan0. */
internal class NetworkWatch(
    private val cm: ConnectivityManager,
    private val changed: (Network?, String, DisplayUpdate) -> Unit
) {
    private val links = LinkedHashMap<Network, String>()
    private var latest: DisplayUpdate? = null
    private var closed = false

    // Only the display can skip superseded events. The service still processes
    // every publication for native routing, VPN binding and reconnect decisions.
    inner class DisplayUpdate(private val network: Network?, private val snapshot: Uplink?) {
        fun applyIfCurrent(show: (Uplink?) -> Unit) {
            if (synchronized(links) { latest !== this }) return
            // Keep the fallback system call outside the callback lock.
            val value = snapshot ?: uplinkOf(cm, network)
            synchronized(links) { if (latest === this) show(value) }
        }
    }

    private val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(links) {
                // A queued offline update still applies until a new link publishes.
                if (links.isNotEmpty()) latest = null
                links.clear()
            }
            // Wait for link properties: onAvailable alone has no stable identity.
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            synchronized(links) {
                val gateways = properties.routes.mapNotNull { it.gateway?.hostAddress }.sorted()
                links[network] = "$network,${properties.interfaceName},$gateways"
                publish()
            }
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            synchronized(links) {
                if (links.containsKey(network)) publish(network, capabilities)
            }
        }
        override fun onLost(network: Network) { synchronized(links) { if (links.remove(network) != null) publish() } }
    }
    // Called with links locked.
    private fun publish(source: Network? = null, capabilities: NetworkCapabilities? = null) {
        if (closed) return
        // Both registrations report the system's best NOT_VPN match. Never use
        // activeNetwork here: on API 29/30 it can be this VPN itself.
        val n = links.keys.firstOrNull()
        val snapshot = if (source == n) capabilities?.uplink() else null
        val display = DisplayUpdate(n, snapshot)
        latest = display
        changed(n, links[n] ?: "offline", display)
    }
    fun start() {
        if (Build.VERSION.SDK_INT >= 31) cm.registerBestMatchingNetworkCallback(request, callback, android.os.Handler(android.os.Looper.getMainLooper()))
        // Before API 31, requestNetwork supplies best-match semantics; a passive
        // registerNetworkCallback lists all networks without their system ranking.
        else cm.requestNetwork(request, callback)
    }
    fun close() {
        synchronized(links) { closed = true; latest = null }
        runCatching { cm.unregisterNetworkCallback(callback) }
    }
}
