package com.muunkk.connectanytime

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import kotlin.random.Random

/** Taps reach the widget at once; everything else still settles for 300 ms first. */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class WidgetTapTest {
    private val app get() = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val idle = VpnState()
    private val connecting = VpnState("Connecting… approve Duo on your phone", busy = true)
    private val online = VpnState("Connected", busy = true, connected = true)
    private val retry = VpnState("Reconnecting…", busy = true)

    @After fun reset() {
        ConnectApp.mutableState.value = idle
        ConnectApp.mutableTetherShare.value = TetherShare.Off
        app.store.prefs.edit().clear().commit()
    }

    private fun active(usb: TetherShare.Link) = TetherShare.Active(8080, usb, TetherShare.Link.Off)

    /** The app's collector and a drawing session's, as they run together. */
    private inner class Widget(scope: TestScope) {
        val requests = mutableListOf<Pair<Long, WidgetModel>>()
        val session = mutableListOf<WidgetModel>()
        init {
            val refreshes = WidgetRefreshes()
            scope.backgroundScope.launch {
                refreshes.collect(ConnectWidget.changes(app)) { requests += scope.currentTime to ConnectWidget.current(app); true }
            }
            val drawn = ConnectWidget.current(app).also(refreshes::drawing)
            scope.backgroundScope.launch { ConnectWidget.changes(app, drawn).collect { refreshes.drawing(it); session += it } }
        }
    }

    @Test fun eachTapIsDrawnAtOnceAndOnlyOnce() = runTest {
        val widget = Widget(this)
        advanceTimeBy(1000)
        fun tap(change: () -> Unit) {
            val before = widget.requests.size to widget.session.size
            change(); runCurrent()
            assertEquals(currentTime to ConnectWidget.current(app), widget.requests.last())
            assertEquals(ConnectWidget.current(app), widget.session.last())
            advanceTimeBy(1000)
            assertEquals(before.first + 1 to before.second + 1, widget.requests.size to widget.session.size)
        }
        tap { ConnectApp.mutableState.value = connecting }
        ConnectApp.mutableState.value = online
        advanceTimeBy(1000)
        tap { ConnectApp.mutableState.value = idle }
        tap { app.store.shareWithTether = true }
        tap { app.store.shareWithTether = false }
    }

    @Test fun aTapInANewProcessDoesNotWaitForTheFirstDraw() = runTest {
        val widget = Widget(this)
        advanceTimeBy(100)
        ConnectApp.mutableState.value = connecting
        advanceTimeBy(1000)
        assertEquals(listOf(100L to Phase.Connecting), widget.requests.map { it.first to it.second.phase })
    }

    @Test fun sharingWhileConnectedWaitsForTheProxyInsteadOfFlashingAnError() = runTest {
        ConnectApp.mutableState.value = online
        ConnectApp.mutableTetherShare.value = active(TetherShare.Link.Off)
        val widget = Widget(this)
        advanceTimeBy(1000)
        val before = widget.requests.size
        app.store.shareWithTether = true
        advanceTimeBy(20)
        assertEquals(before, widget.requests.size)
        ConnectApp.mutableTetherShare.value = active(TetherShare.Link.Waiting)
        runCurrent()
        assertEquals(1020L to WidgetLink.Waiting, widget.requests.last().let { it.first to it.second.usb })
        advanceTimeBy(1000)
        assertEquals(before + 1, widget.requests.size)
        // A real problem still shows, after the usual wait.
        app.store.shareWithTether = false
        advanceTimeBy(1000)
        app.store.shareWithTether = true
        ConnectApp.mutableTetherShare.value = active(TetherShare.Link.PortInUse)
        advanceTimeBy(1000)
        assertEquals(WidgetLink.Problem, widget.requests.last().second.usb)
    }

    /** One run of the app's collector, whose redraws read the model as they start and take [cost]. */
    private class Run(private val scope: TestScope, private val source: MutableStateFlow<WidgetModel>, private val cost: List<Long>,
                      private val settle: (Flow<WidgetModel>) -> Flow<WidgetModel>) {
        val drawn = mutableListOf<WidgetModel>()
        private val refreshes = WidgetRefreshes()
        private var job = start()
        private fun start() = scope.backgroundScope.launch {
            refreshes.collect(settle(source)) {
                drawn += source.value.also(refreshes::drawing) // as provideGlance does
                delay(cost[drawn.size % cost.size]); true
            }
        }
        /** The process dies, perhaps mid-wait or mid-redraw, and a new one starts. */
        fun restart() { job.cancel(); job = start() }
    }

    private fun sequence(seed: Int, taps: Boolean, deaths: Boolean) = runTest {
        val random = Random(seed)
        var state = online; var share: TetherShare = TetherShare.Off; var usbOn = false; var hotspotOn = false; var uplink = Uplink.WiFi
        fun model() = widgetModel(state, share, TetherUsage(), usbOn, hotspotOn, uplink)
        val source = MutableStateFlow(model())
        val cost = List(7) { random.nextLong(0, 80) }
        val before = Run(this, source, cost) { it.debounce(300) }
        val now = Run(this, source, cost) { it.settled() }
        advanceTimeBy(1000)
        val address = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)).hostAddress!!
        fun link(on: Boolean) = if (!on) TetherShare.Link.Off else listOf(TetherShare.Link.Waiting, TetherShare.Link.PortInUse,
            TetherShare.Link.Sharing(address, 24)).random(random)
        var tapped = 0
        repeat(60) {
            when (random.nextInt(if (taps) 9 else 6)) {
                0, 1, 2 -> if (state == online || state == retry) state = if (state == online) retry else online
                3 -> uplink = Uplink.entries.random(random)
                4 -> if (state == connecting) state = online
                5 -> share = when { !usbOn && !hotspotOn -> TetherShare.Off; state == online -> TetherShare.Active(8080, link(usbOn), link(hotspotOn))
                    state == retry -> TetherShare.WaitingForVpn; else -> TetherShare.VpnNotConnected }
                6 -> { tapped++; usbOn = !usbOn }
                7 -> { tapped++; hotspotOn = !hotspotOn }
                8 -> { tapped++; state = if (state == idle) connecting else idle }
            }
            source.value = model()
            if (deaths && random.nextInt(15) == 0) { before.restart(); now.restart() }
            advanceTimeBy(listOf(0L, 5L, 50L, 150L, 299L, 301L, 700L).random(random))
        }
        advanceTimeBy(1000)
        assertEquals("seed $seed: last state", source.value, now.drawn.last())
        if (tapped == 0) assertEquals("seed $seed: nothing tapped, nothing changes", before.drawn, now.drawn)
        else assertTrue("seed $seed: ${now.drawn.size} redraws, ${before.drawn.size} before, $tapped taps", now.drawn.size <= before.drawn.size + tapped)
    }

    @Test fun withoutTapsRandomChangesRedrawExactlyAsBefore() = repeat(150) { sequence(it, taps = false, deaths = false) }
    @Test fun randomTapsEndOnTheLastStateWithAtMostOneExtraRedrawEach() = repeat(150) { sequence(it, taps = true, deaths = false) }
    @Test fun aProcessThatDiesMidChangeStillEndsOnTheLastState() = repeat(150) { sequence(it, taps = true, deaths = true) }
}
