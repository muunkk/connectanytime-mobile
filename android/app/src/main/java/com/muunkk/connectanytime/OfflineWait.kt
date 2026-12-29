package com.muunkk.connectanytime

import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Whether a scheduled rejoin should run. With no network at all it can only fail, so it's
 *  skipped and the next one scheduled as if it had: a network that comes back without a
 *  callback is still tried at the same time. Skipping saves building a TLS client and
 *  logging its failure about once a minute, all day. */
class OfflineWait {
    enum class Step { Attempt, FirstSkip, Skip }
    private var lastAttempt: Long? = null
    /** [offline]: every check agrees that there's no network. Anything less is an attempt. */
    fun next(offline: Boolean, now: Long): Step {
        val last = lastAttempt
        return when {
            !offline -> { lastAttempt = null; Step.Attempt }
            // The connection that just ended was still trying.
            last == null -> { lastAttempt = now; Step.FirstSkip }
            now - last < ATTEMPT_EVERY_MS -> Step.Skip
            else -> { lastAttempt = now; Step.Attempt }
        }
    }
    fun reset() { lastAttempt = null }
    companion object {
        /** Try anyway this often, in case a network is up that the checks can't see. */
        const val ATTEMPT_EVERY_MS = 30 * 60_000L
    }
}

/** Whether Android lists no network but VPNs, asked now rather than taken from the last
 *  callback. One without internet, or whose kind can't be read, still counts as a network. */
@Suppress("DEPRECATION")
internal fun noPhysicalNetwork(cm: ConnectivityManager): Boolean = try {
    cm.allNetworks.all { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
} catch (_: RuntimeException) { false }
