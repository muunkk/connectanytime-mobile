package com.muunkk.connectanytime

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class UpdateMotionTest {
    @get:Rule val compose = createComposeRule()
    private val release = Release("0.1.2", 3, "https://example.invalid", 16_400_000, "a".repeat(64), "")
    private var update by mutableStateOf<UpdateState>(UpdateState.Idle)
    private var width by mutableStateOf(320.dp)
    private val viewport get() = compose.onAllNodes(hasScrollAction()).onFirst()
    private val spinner = hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)

    private fun home(initial: UpdateState) {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.prefs.edit().clear().commit()
        compose.mainClock.autoAdvance = false
        update = initial
        compose.setContent {
            ConnectTheme {
                Box(Modifier.width(width)) { HomeScreen(app.store, VpnState(), false, {}, {}, {}, {}, { update }) }
            }
        }
        settle()
    }

    private fun settle() {
        // Allow placement, the resulting recomposition and any finite transitions to finish.
        repeat(3) {
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
    }

    private fun scroll(pixels: Float) {
        viewport.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, pixels) }
        settle()
    }

    // With an idle VPN and a fixed update, only the indicators should keep changing state.
    private fun assertMotion(expected: Boolean) {
        var changes = 0
        val observer = Snapshot.registerApplyObserver { changed, _ -> changes += changed.size }
        try {
            compose.mainClock.advanceTimeBy(320)
            compose.waitForIdle()
        } finally {
            observer.dispose()
        }
        if (expected) assertTrue("Expected continuing animation, saw $changes changes", changes >= 20)
        else assertEquals(0, changes)
    }

    @Test fun checkingResumesEvenForOneVisiblePixel() {
        home(UpdateState.Checking)
        val check = compose.onNode(spinner, useUnmergedTree = true)
        check.assertIsNotDisplayed().assertWidthIsEqualTo(32.dp)
        assertMotion(false)
        val distance = check.fetchSemanticsNode().positionInRoot.y - viewport.fetchSemanticsNode().boundsInRoot.bottom
        scroll(distance + 1f)
        check.assertIsDisplayed()
        assertMotion(true)
        scroll(-2f)
        check.assertIsNotDisplayed()
        assertMotion(false)
    }

    @Test fun downloadKeepsCurrentProgressAndTracksWidthOffscreen() {
        home(UpdateState.Downloading(release, .25f))
        fun bar(value: Float) = compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(value, 0f..1f)))
        val original = bar(.25f).assertIsNotDisplayed().fetchSemanticsNode().size
        assertMotion(false)
        width = 290.dp
        update = UpdateState.Downloading(release, .75f)
        settle()
        val resized = bar(.75f).assertIsNotDisplayed().fetchSemanticsNode().size
        assertTrue(resized.width < original.width)
        assertEquals(original.height, resized.height)
        assertMotion(false)
        scroll(5_000f)
        assertEquals(resized, bar(.75f).assertIsDisplayed().fetchSemanticsNode().size)
        assertMotion(true)
        scroll(-5_000f)
        assertMotion(false)
        scroll(5_000f)
        assertMotion(true)
    }

    @Test fun installBannerStopsUnderToolbarAndAboutResumesIndependently() {
        home(UpdateState.Installing(release))
        val banner = compose.onNode(spinner and hasAnyAncestor(hasTestTag("update-banner")), true)
        val about = compose.onNode(spinner and hasAnyAncestor(hasTestTag("update-installing")), true)
        val distance = banner.fetchSemanticsNode().let {
            it.positionInRoot.y + it.size.height -
                viewport.fetchSemanticsNode().boundsInRoot.top
        }
        scroll(distance - 1f)
        banner.assertIsDisplayed()
        assertMotion(true)
        scroll(2f)
        banner.assertIsNotDisplayed()
        about.assertIsNotDisplayed()
        assertMotion(false)
        scroll(5_000f)
        about.assertIsDisplayed()
        assertMotion(true)
        scroll(-5_000f)
        banner.assertIsDisplayed()
        assertMotion(true)

        compose.mainClock.advanceTimeBy(Updater.RETRY_AFTER)
        settle()
        banner.assertDoesNotExist()
        about.assertIsNotDisplayed()
        assertMotion(false)
        scroll(5_000f)
        about.assertIsDisplayed()
        assertMotion(true)
    }
}
