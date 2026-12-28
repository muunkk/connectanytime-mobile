package com.muunkk.connectanytime

import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreensTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var app: ConnectApp
    @Before fun reset() {
        app = ApplicationProvider.getApplicationContext()
        app.store.prefs.edit().clear().commit()
        app.log.clear()
    }
    @After fun restoreMotion() {
        shadowOf(app).checkActivities(false)
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }
    private fun home(state: VpnState = VpnState(), denied: Boolean = false) =
        compose.setContent { ConnectTheme { HomeScreen(app.store, state, denied, {}, {}, {}, {}) } }
    private fun status(prefix: String) =
        compose.onNodeWithTag("status").assert(hasContentDescription("$prefix. ", substring = true))

    @Test @Config(sdk = [29, 35], qualifiers = "w411dp-h891dp")
    fun sharingCardTracksEachLinkAcrossTrafficAndSwitchChanges() {
        val vpn = VpnState("Connected", busy = true, connected = true)
        ConnectApp.mutableState.value = vpn
        app.store.shareWithTether = true
        app.store.shareOverHotspot = true
        val usb = LinkUsage(listOf("192.168.42.10"), 1)
        val hotspot = LinkUsage(listOf("10.0.0.2"), 2)
        fun publish(usb: LinkUsage, hotspot: LinkUsage) = compose.runOnIdle {
            ConnectApp.mutableTetherUsage.value = TetherUsage(usb, hotspot)
        }
        ConnectApp.mutableTetherShare.value = TetherShare.Active(1080,
            usb = TetherShare.Link.Sharing("192.168.42.1"), hotspot = TetherShare.Link.Sharing("10.0.0.1"))
        try {
            ConnectApp.mutableTetherUsage.value = TetherUsage(usb, hotspot)
            compose.setContent { ConnectTheme { SharingCard(app.store, vpn) } }
            compose.onNodeWithText("2 devices are using the VPN").assertExists()
            val usbRow = compose.onNodeWithTag("sharing-usb")
            val hotspotRow = compose.onNodeWithTag("sharing-hotspot")
            val traffic = hasText(" down · ", substring = true)
            publish(usb, hotspot.copy(down = 500))
            hotspotRow.assert(traffic).assert(hasText("500", substring = true))
            usbRow.assert(!traffic)
            publish(usb, hotspot.copy(down = 600))
            hotspotRow.assert(hasText("600", substring = true))
            publish(usb.copy(up = 100), hotspot.copy(down = 600, connections = 3))
            usbRow.assert(traffic)
            hotspotRow.assert(hasText("1 device · 3 connections"))
            usbRow.performClick()
            usbRow.assertIsOff().assert(!traffic)
            compose.onNodeWithText("1 device is using the VPN").assertExists()
            publish(usb, hotspot.copy(devices = listOf("10.0.0.3")))
            hotspotRow.assert(hasText("10.0.0.3")).assert(!traffic)
            app.store.shareWithTether = true
            usbRow.assertIsOn().assert(hasText("192.168.42.10")).assert(!traffic)
            publish(LinkUsage(), LinkUsage())
            compose.onNodeWithText("Ready. No devices are using it yet.").assertExists()
        } finally {
            ConnectApp.mutableState.value = VpnState()
            ConnectApp.mutableTetherShare.value = TetherShare.Off
            ConnectApp.mutableTetherUsage.value = TetherUsage()
        }
    }

    @Test fun sessionShowsOnlyWhileUpWithAKnownLoginTime() {
        var state by mutableStateOf(VpnState("Connected", busy = true, connected = true))
        compose.setContent { ConnectTheme { HomeScreen(app.store, state, false, {}, {}, {}, {}) } }
        // A session saved before the login time was kept: nothing to show.
        compose.onNodeWithTag("sessionTime").assertDoesNotExist()

        app.store.prefs.edit().putLong("loginAt", System.currentTimeMillis() - (2 * 3600 + 14 * 60 + 30) * 1000L).commit()
        state = VpnState("Reconnecting…", busy = true)
        compose.onNodeWithTag("sessionTime").assert(hasContentDescription("Duration, 2 hours, 14 minutes"))
            .assert(SemanticsMatcher("toggles to the time left") {
                it.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.label == "show the time left"
            })
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue("action toggles", app.store.sessionShowsRemaining)
        compose.onNodeWithTag("sessionTime").assert(hasContentDescription("Remaining, ", substring = true))
        compose.onNodeWithTag("sessionTime").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(1_000)
        assertFalse("touch toggles back", app.store.sessionShowsRemaining)
        compose.onNodeWithTag("sessionTime").assert(hasContentDescription("Duration, ", substring = true))

        state = VpnState("Connecting… approve Duo on your phone", busy = true)
        compose.onNodeWithTag("sessionTime").assertDoesNotExist()
        state = VpnState()
        compose.onNodeWithTag("sessionTime").assertDoesNotExist()
    }
    @Test fun missingVpnSettingsDoesNotCloseHome() {
        shadowOf(app).checkActivities(true)
        home()
        compose.onNodeWithText(app.getString(R.string.vpn_settings)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.vpn_settings)).assertIsDisplayed()
        compose.onNodeWithTag("primary").assertExists()
    }
    @Test fun missingTetheringAndWirelessSettingsDoesNotThrow() {
        shadowOf(app).checkActivities(true)
        assertFalse(openTethering(app))
    }

    @Test fun mainStates() {
        var state by mutableStateOf(VpnState())
        compose.setContent { ConnectTheme { HomeScreen(app.store, state, false, {}, {}, {}, {}) } }
        status("Not connected")
        compose.onNodeWithTag("primary").assert(hasText("Connect"))

        state = VpnState("Connecting… approve Duo on your phone", busy = true)
        status("Connecting…").assert(hasContentDescription("Approve Duo on your phone", substring = true))
        compose.onNodeWithTag("primary").assert(hasText("Disconnect"))
        compose.onNodeWithTag("loading").assertExists()

        state = VpnState("Connected", busy = true, connected = true)
        status("Connected").assert(hasContentDescription("Using vpn.shanghai.nyu.edu", substring = true))
        compose.onNodeWithTag("primary").assert(hasText("Disconnect"))
        compose.onNodeWithTag("loading").assertDoesNotExist()

        state = VpnState("Reconnecting…", busy = true)
        status("Reconnecting…")
        compose.onNodeWithTag("loading").assertExists()

        state = VpnState(error = "Couldn't reach the VPN server.")
        status("Couldn’t connect")
        compose.onNodeWithText("Couldn't reach the VPN server.").assertIsDisplayed()
        compose.onNodeWithTag("primary").assert(hasText("Connect"))

        state = VpnState(error = StartRule.REFUSAL)
        status("VPN session ended")
    }
    @Test fun reducedMotionUsesStaticBadge() {
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        home(VpnState("Connecting… approve Duo on your phone", busy = true))
        compose.onNodeWithTag("loading").assertDoesNotExist()
        compose.onNodeWithTag("badge").assertExists()
        status("Connecting…")
    }
    @Test fun emptyActivityAndClearConfirmation() {
        app.log.add("First event")
        app.log.add("Latest event")
        compose.setContent { ConnectTheme { ActivityScreen(app.log, {}, {}) } }
        compose.onNodeWithText("Latest event").assertExists()
        compose.onNodeWithText("Today").assertExists()
        compose.onNodeWithText("2 lines").assertExists()
        compose.onNodeWithContentDescription("Clear activity").performClick()
        compose.onNodeWithText("Clear activity?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Latest event").assertExists()
        compose.onNodeWithContentDescription("Clear activity").performClick()
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("No activity yet").assertExists()
        compose.onNodeWithContentDescription("Clear activity").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Share activity").assertIsNotEnabled()
    }
    @Test fun activityIsNewestFirst() {
        // A line without a stamp (older log files) stays under the newer day shown above it.
        val lines = listOf("11-11 23:59:00 Old", "no stamp", "11-12 08:00:00 New")
        val groups = groupLogLines(lines)
        assertEquals(listOf("11-12", "11-11"), groups.map { it.first })
        assertEquals(listOf("New", "no stamp"), groups[0].second.map { it.text })
        assertEquals("08:00:00", groups[0].second[0].time)
        assertEquals(null, groups[0].second[1].time)
    }
    @Test fun accountValidationAndPasswordVisibility() {
        home()
        compose.onNodeWithTag("primary").performClick()
        compose.onNodeWithText("Enter your NetID first.").assertExists()
        compose.onNode(hasSetTextAction() and hasText("Password")).performScrollTo().performTextInput("temporary")
        compose.onNodeWithContentDescription("Show password").performClick()
        compose.onNodeWithContentDescription("Hide password").assertExists()
    }
    @Test fun removeSavedPasswordNeedsConfirmation() {
        // Only presence is read by this screen; do not ask Robolectric to emulate Keystore.
        app.store.prefs.edit().putString("password", "test-presence").commit()
        home(VpnState("Connecting", busy = true))
        compose.onNodeWithText("Password saved").assertExists()
        compose.onNodeWithText("Remove saved password").performScrollTo().performClick()
        compose.onNodeWithText("Remove saved password?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(app.store.hasPassword)
        compose.onNodeWithText("Remove saved password").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performClick()
        assertFalse(app.store.hasPassword)
        compose.onNodeWithText("Remove saved password").assertDoesNotExist()
        compose.onNodeWithText("vpn.shanghai.nyu.edu").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Disconnect to change the server.").assertExists()
    }
    @Test fun stayConnectedIsASwitch() {
        home()
        val row = compose.onNode(hasText("Stay Connected") and isToggleable())
        row.performScrollTo().assertIsOn()
        row.performClick().assertIsOff()
        assertFalse(app.store.stayConnected)
    }
    @Test @Config(qualifiers = "land") fun largeTextCanReachAboutAndSettings() {
        compose.setContent { ConnectTheme {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                HomeScreen(app.store, VpnState(), true, {}, {}, {}, {})
            }
        } }
        compose.onNodeWithText("Android VPN settings").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(BuildConfig.BUILD_DESCRIPTION).performScrollTo().assertIsDisplayed()
    }
}
