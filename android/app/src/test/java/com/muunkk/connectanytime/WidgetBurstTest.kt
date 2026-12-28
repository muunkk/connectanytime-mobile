package com.muunkk.connectanytime

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class WidgetBurstTest {
    private val online = VpnState("Connected", busy = true, connected = true)
    private val retry = VpnState("Reconnecting…", busy = true)

    @After fun reset() {
        ConnectApp.mutableState.value = VpnState()
        // When the app schedules WorkManager startup, wait for its SQLite queue before
        // Robolectric switches SDKs. Leave apps without on-demand initialization alone.
        val app = ApplicationProvider.getApplicationContext<Application>()
        if (app is Configuration.Provider) {
            WorkManager.getInstance(app).getWorkInfosByTag("startup-test").get(10, TimeUnit.SECONDS)
        }
    }

    @Test fun shortReconnectsSkipRequestsButSustainedChangesReachBothCollectors() = runTest {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val info = AppWidgetProviderInfo().apply { provider = ComponentName(app, ConnectWidgetReceiver::class.java) }
        manager.addInstalledProvider(info)
        manager.addBoundWidget(1, info)
        manager.addBoundWidget(2, info)
        assertEquals(2, GlanceAppWidgetManager(app).getGlanceIds(ConnectWidget::class.java).size)

        ConnectApp.mutableState.value = online
        val refreshes = WidgetRefreshes()
        val requests = mutableListOf<Phase>()
        val session = mutableListOf<Phase>()
        backgroundScope.launch {
            refreshes.collect(ConnectWidget.changes(app)) {
                check(ConnectWidget.hasWidgets(app))
                requests.add(ConnectWidget.current(app).phase)
                true // Count requests assuming successful dispatch, without starting WorkManager.
            }
        }
        backgroundScope.launch {
            ConnectWidget.changes(app).collect {
                refreshes.drawing(it)
                session.add(it.phase)
            }
        }
        advanceTimeBy(299)
        assertEquals(0, requests.size)
        advanceTimeBy(201)
        repeat(20) {
            ConnectApp.mutableState.value = retry
            advanceTimeBy(150)
            ConnectApp.mutableState.value = online
            advanceTimeBy(500)
        }
        assertEquals(List(21) { Phase.Connected }, session)
        assertEquals(listOf(Phase.Connected), requests)

        ConnectApp.mutableState.value = retry
        advanceTimeBy(500)
        ConnectApp.mutableState.value = online
        advanceTimeBy(500)
        val expected = listOf(Phase.Connected, Phase.Reconnecting, Phase.Connected)
        assertEquals(expected, requests)
        assertEquals(expected, session.takeLast(3))
    }

    @Test fun newSessionDuringBurstFailureAndNewBindingAllowAnotherRequest() = runTest {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        val refreshes = WidgetRefreshes()
        ConnectApp.mutableState.value = online
        val a = ConnectWidget.current(app)
        ConnectApp.mutableState.value = retry
        val b = ConnectWidget.current(app)
        var calls = 0
        refreshes.collect(flowOf(a, a, a, a, a)) {
            when (++calls) {
                1 -> refreshes.drawing(b) // session starts on B, then expires before A settles
                2 -> return@collect false
                3 -> refreshes.invalidate() // launcher adds a widget while dispatch is in flight
            }
            true
        }
        assertEquals(4, calls)
        refreshes.collect(flowOf(a)) { calls++; true }
        assertEquals(5, calls)
    }
}
