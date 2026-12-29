package com.muunkk.connectanytime

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAppWidgetManager
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class WidgetLifecycleTest {
    private val app get() = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val provider = ConnectWidgetReceiver()
    private val tether = Intent(TETHER_STATE_CHANGED).putStringArrayListExtra("tetherArray", arrayListOf("wlan0"))

    private fun observers(expected: Int) {
        assertEquals(expected, shadowOf(app).getReceiversForIntent(tether).size)
        runBlocking {
            withTimeout(5000) { ConnectApp.mutableAndroidHotspot.subscriptionCount.first { it == expected } }
        }
    }

    private fun live() {
        app.sendBroadcast(tether)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AndroidHotspot.On, ConnectApp.androidHotspot.value)
    }

    @Test fun bindingRemovalAndRebindingIgnoreStaleDeliveries() {
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val ours = AppWidgetProviderInfo().apply { provider = ComponentName(app, ConnectWidgetReceiver::class.java) }
        val other = AppWidgetProviderInfo().apply { provider = ComponentName("other", "other.Widget") }
        manager.addInstalledProvider(ours)
        app.hotspot.refresh()
        app.hotspot.handedOff()
        observers(0)
        manager.addBoundWidget(1, ours)
        provider.onEnabled(app)
        manager.addBoundWidget(2, ours)
        provider.onEnabled(app)
        observers(1)
        live()
        val old = shadowOf(app).getReceiversForIntent(tether).single()
        manager.addBoundWidget(1, other)
        provider.onDisabled(app)
        observers(1)
        app.hotspot.handedOff()
        manager.addBoundWidget(2, other)
        provider.onDisabled(app)
        provider.onEnabled(app) // delayed delivery after the final removal
        observers(0)
        manager.addBoundWidget(3, ours)
        provider.onDisabled(app) // delayed delivery after re-add
        observers(1)
        old.onReceive(app, tether)
        assertEquals(AndroidHotspot.Unknown, ConnectApp.androidHotspot.value)
        live()
        manager.addBoundWidget(3, other)
        provider.onDisabled(app)
        observers(0)
        assertEquals(AndroidHotspot.Unknown, ConnectApp.androidHotspot.value)
    }

    @Test fun restoredIdsStartUpdatesWithoutAnEnabledBroadcast() {
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val ours = AppWidgetProviderInfo().apply { provider = ComponentName(app, ConnectWidgetReceiver::class.java) }
        manager.addInstalledProvider(ours)
        manager.addBoundWidget(7, ours)
        // Deliver through Android so Glance's goAsync gets a real pending result.
        ContextCompat.registerReceiver(app, provider, IntentFilter(AppWidgetManager.ACTION_APPWIDGET_RESTORED),
            ContextCompat.RECEIVER_EXPORTED)
        app.sendBroadcast(Intent(AppWidgetManager.ACTION_APPWIDGET_RESTORED)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_OLD_IDS, intArrayOf(1))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, intArrayOf(7)))
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(shadowOf(provider).originalPendingResult).future.get(10, TimeUnit.SECONDS)
        app.unregisterReceiver(provider)
        observers(1)
        live()
        manager.addBoundWidget(7, AppWidgetProviderInfo().apply { provider = ComponentName("other", "other.Widget") })
        provider.onDisabled(app)
        observers(0)
    }

    // Simulate an existing binding before Application.onCreate. Record the refresh lookup
    // and stop there to avoid starting a real Glance worker in the host test.
    @Implements(AppWidgetManager::class)
    class Bound : ShadowAppWidgetManager() {
        var bound = true
        var fail = false
        internal val requests = LinkedBlockingQueue<AndroidHotspot>()
        @Implementation override fun getAppWidgetIds(provider: ComponentName): IntArray {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                requests.add(ConnectApp.androidHotspot.value)
                return intArrayOf()
            }
            check(!fail)
            return if (bound) intArrayOf(1) else intArrayOf()
        }
    }

    @Test @Config(shadows = [Bound::class])
    fun alreadyBoundAtProcessStartPushesChangesAndSurvivesFailedLookup() {
        val manager = shadowOf(AppWidgetManager.getInstance(app)) as Bound
        observers(1)
        assertEquals(AndroidHotspot.Unknown, manager.requests.poll(5, TimeUnit.SECONDS))
        manager.fail = true
        provider.onDisabled(app)
        live()
        assertEquals(AndroidHotspot.On, manager.requests.poll(5, TimeUnit.SECONDS))
        manager.fail = false
        manager.bound = false
        provider.onDisabled(app)
        observers(0)
    }
}
