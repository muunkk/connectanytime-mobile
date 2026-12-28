package com.muunkk.connectanytime

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class OffscreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun busyBadgeAnimatesOnlyWhileAtLeastPartlyVisible() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.prefs.edit().clear().commit()
        var state by mutableStateOf(VpnState("Connecting…", busy = true))
        compose.setContent { ConnectTheme { HomeScreen(app.store, state, false, {}, {}, {}, {}) } }

        val badge = compose.onNodeWithTag("loading")
        val progress = hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)
        val animation = compose.onNode(hasParent(hasTestTag("loading")) and progress, useUnmergedTree = true)
        val viewport = compose.onAllNodes(hasScrollAction()).onFirst()
        fun scroll(pixels: Float) {
            viewport.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, pixels) }
            compose.mainClock.advanceTimeBy(1_000)
        }

        badge.assert(progress).assertWidthIsEqualTo(88.dp).assertHeightIsEqualTo(88.dp)
        animation.assertIsDisplayed()
        val initial = badge.fetchSemanticsNode().boundsInRoot
        val distance = initial.bottom - viewport.fetchSemanticsNode().boundsInRoot.top
        scroll(distance - 1f)
        animation.assertIsDisplayed()
        scroll(2f)
        badge.assertIsNotDisplayed().assert(progress)
        animation.assertDoesNotExist()

        // A new attempt can start while the user is still in settings.
        state = VpnState()
        badge.assertDoesNotExist()
        state = VpnState("Reconnecting…", busy = true)
        badge.assertIsNotDisplayed().assert(progress)
        animation.assertDoesNotExist()
        scroll(-2f)
        animation.assertIsDisplayed()
        scroll(-distance)
        assertEquals(initial, badge.fetchSemanticsNode().boundsInRoot)
        animation.assertIsDisplayed()
    }
}
