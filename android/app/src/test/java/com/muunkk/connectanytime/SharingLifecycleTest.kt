package com.muunkk.connectanytime

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class SharingLifecycleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @After fun reset() {
        ConnectApp.mutableState.value = VpnState()
        ApplicationProvider.getApplicationContext<ConnectApp>().store.prefs.edit().clear().commit()
        ConnectApp.mutableTetherShare.value = TetherShare.Off
        ConnectApp.mutableTetherUsage.value = TetherUsage()
        ConnectApp.mutableUplink.value = null
    }

    private fun subscriptions() = listOf(ConnectApp.mutableTetherShare, ConnectApp.mutableTetherUsage,
        ConnectApp.mutableUplink).map { it.subscriptionCount.value }

    private fun publish(i: Int) {
        ConnectApp.mutableTetherShare.value = TetherShare.Active(1080, usb = TetherShare.Link.Sharing("192.168.$i.1"))
        ConnectApp.mutableTetherUsage.value = TetherUsage(usb = LinkUsage(listOf("192.168.$i.2"), down = i.toLong()))
        ConnectApp.mutableUplink.value = if (i % 2 == 0) Uplink.Ethernet else Uplink.WiFi
    }

    @Test fun stoppedSharingUiSkipsUpdatesAndRestartsWithLatestValues() {
        val store = ApplicationProvider.getApplicationContext<ConnectApp>().store
        val vpn = VpnState("Connected", busy = true, connected = true)
        ConnectApp.mutableState.value = vpn
        store.shareWithTether = true
        publish(0)
        ConnectApp.mutableUplink.value = Uplink.MobileData
        compose.setContent { ConnectTheme { Column { SharingCard(store, vpn); ShareSection(store) } } }
        compose.onNodeWithTag("share-address").assertTextEquals("192.168.0.1:1080")
        val active = subscriptions()
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        compose.mainClock.advanceTimeByFrame()
        // Robolectric can retain widget collectors from earlier application instances.
        // Measure only the subscriptions owned by this activity.
        val background = subscriptions()
        assertTrue(background.all { it >= 1 })
        assertEquals(listOf(2, 1, 1), active.zip(background) { before, after -> before - after })

        // Count applied sharing state changes, independent of frames the host may draw.
        var writes = 0
        val observer = Snapshot.registerApplyObserver { changes, _ ->
            for (state in changes) {
                when ((state as? MutableState<*>)?.value) {
                    is TetherShare, is TetherUsage, is Uplink -> {
                        check(Looper.myLooper() == Looper.getMainLooper())
                        writes++
                    }
                }
            }
        }
        try {
            for (i in 1..200) {
                ConnectApp.mutableTetherUsage.value = TetherUsage(usb = LinkUsage(listOf("192.168.0.2"), down = i.toLong()))
                compose.mainClock.advanceTimeByFrame()
                Snapshot.sendApplyNotifications()
            }
            assertEquals(0, writes)
            for (i in 1..200) {
                publish(i)
                compose.mainClock.advanceTimeByFrame()
                Snapshot.sendApplyNotifications()
            }
        } finally {
            observer.dispose()
        }
        assertEquals(0, writes)

        compose.mainClock.autoAdvance = false
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("share-address").assertTextEquals("192.168.200.1:1080")
        compose.onNodeWithTag("sharing-usb").assert(hasText("192.168.200.1", substring = true))
            .assert(hasText("192.168.200.2"))
        compose.onNodeWithTag("sharing-uplink").assertTextEquals("Via Ethernet")
        assertEquals(active, subscriptions())

        // Losing the VPN while stopped must also clear the previous proxy and uplink.
        scenario.moveToState(Lifecycle.State.CREATED)
        compose.mainClock.advanceTimeByFrame()
        assertEquals(background, subscriptions())
        ConnectApp.mutableTetherShare.value = TetherShare.VpnNotConnected
        ConnectApp.mutableTetherUsage.value = TetherUsage()
        ConnectApp.mutableUplink.value = null
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("share-address").assertDoesNotExist()
        compose.onNodeWithTag("sharing-uplink").assertDoesNotExist()
        compose.onNodeWithTag("sharing-usb").assert(hasText("Waiting for the VPN"))
        compose.mainClock.autoAdvance = true
    }
}
