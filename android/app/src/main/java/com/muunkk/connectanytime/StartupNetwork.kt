package com.muunkk.connectanytime

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

internal fun NetworkCapabilities.validatedPhysical() =
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
        !hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

// Passive only. The worker is blocked, so signal its wait directly, never queue work.
internal fun onStartupNetwork(cm: ConnectivityManager, wake: () -> Unit): AutoCloseable? {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (caps.validatedPhysical()) wake()
        }
    }
    try {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        cm.registerNetworkCallback(request, callback)
    } catch (_: RuntimeException) {
        return null // Registration denied or callback quota exhausted. Keep the timer.
    }
    return AutoCloseable { runCatching { cm.unregisterNetworkCallback(callback) } }
}
