package com.muunkk.connectanytime

import android.app.Application
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the phone itself is online over, under the VPN (and so under everything it shares). */
enum class Uplink { MobileData, WiFi, Ethernet, Other }

internal fun uplinkOf(cm: android.net.ConnectivityManager?, network: android.net.Network?): Uplink? {
    if (network == null) return null
    val caps = runCatching { cm?.getNetworkCapabilities(network) }.getOrNull() ?: return Uplink.Other
    return when {
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> Uplink.MobileData
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> Uplink.WiFi
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> Uplink.Ethernet
        else -> Uplink.Other
    }
}

data class VpnState(val status: String = "Not connected", val busy: Boolean = false, val connected: Boolean = false, val error: String? = null)

class ConnectApp : Application() {
    private lateinit var tetherPreferenceListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener
    lateinit var store: Store
    private val widgets = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    lateinit var log: ActivityLog
    val updater by lazy { Updater(this) }
    internal val widgetRefreshes = WidgetRefreshes()
    internal val hotspot = HotspotWatch(this, publish = { mutableAndroidHotspot.value = it })
    private var widgetJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        log = ActivityLog(this)
        fun refreshTetherState() {
            if (!state.value.connected && state.value.status != "Reconnecting…")
                mutableTetherShare.value = if (store.sharing) TetherShare.VpnNotConnected else TetherShare.Off
        }
        refreshTetherState()
        tetherPreferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in SHARE_KEYS) refreshTetherState()
        }
        store.prefs.registerOnSharedPreferenceChangeListener(tetherPreferenceListener)
        Notices.channels(this)
        syncWidgets()
    }

    // Application and provider callbacks run on main. Check the current bindings even for
    // disabled/enabled broadcasts, which can arrive after a remove and re-add. Doing this
    // inline lets a bound widget hear non-sticky AP events before the first draw.
    internal fun syncWidgets(refresh: Boolean = false) {
        // A failed lookup is not evidence of removal. Keep live updates until we know.
        if (!runCatching { hasConnectWidgets(this) }.getOrDefault(true)) {
            widgetJob?.cancel()
            widgetJob = null
            hotspot.close()
        } else if (widgetJob == null) {
            hotspot.start()
            widgetJob = widgets.launch {
                widgetRefreshes.collect(ConnectWidget.changes(this@ConnectApp)) { ConnectWidget.refresh(this@ConnectApp) }
            }
        } else if (refresh) {
            hotspot.refresh()
        }
    }

    companion object {
        internal val SHARE_KEYS = setOf("shareWithTether", "shareOverHotspot")
        internal val mutableTetherShare = MutableStateFlow<TetherShare>(TetherShare.Off)
        val tetherShare = mutableTetherShare.asStateFlow()
        internal val mutableTetherUsage = MutableStateFlow(TetherUsage())
        val tetherUsage = mutableTetherUsage.asStateFlow()
        internal val mutableUplink = MutableStateFlow<Uplink?>(null)
        val uplink = mutableUplink.asStateFlow()
        internal val mutableState = MutableStateFlow(VpnState())
        val state = mutableState.asStateFlow()
        internal val mutableAndroidHotspot = MutableStateFlow(AndroidHotspot.Unknown)
        internal val androidHotspot = mutableAndroidHotspot.asStateFlow()
    }
}
