package com.muunkk.connectanytime

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/** Ends an automatic start that has no VPN up yet, when Stay Connected is turned off or another
 *  app takes the VPN. Android calls onRevoke only once a service has an interface (Vpn.java's
 *  prepareInternal), and VpnService.prepare would take the VPN back from the other app. */
internal class StartWatch(context: Context, private val store: Store, holdsVpn: () -> Boolean, private val ended: () -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    // SharedPreferences keeps listeners weakly, so this field holds it.
    private val toggled = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "stayConnected" && !store.stayConnected) ended()
    }
    // Also hears of a VPN in another profile, or our own that's still closing after its process
    // was killed. Neither takes the VPN from this app.
    private val vpns = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { if (!holdsVpn()) ended() }
    }
    fun start() {
        store.prefs.registerOnSharedPreferenceChangeListener(toggled)
        // Without it, the next try finds out.
        runCatching {
            cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), vpns)
        }
    }
    fun close() {
        store.prefs.unregisterOnSharedPreferenceChangeListener(toggled)
        runCatching { cm.unregisterNetworkCallback(vpns) }
    }
}
