package com.muunkk.connectanytime

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], qualifiers = "w411dp-h891dp")
class LiveActivityTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<ConnectApp>()

    private fun history(): ActivityLog {
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val stamp = String.format(Locale.US, "%1\$tm-%1\$td 23:59:59", yesterday)
        File(app.filesDir, "activity.txt").writeText((0 until 1500).joinToString("\n") {
            if (it < 3 || it > 1497) "$stamp Duplicate" else "$stamp Event $it"
        })
        return ActivityLog(app)
    }

    @Test fun rollingHistoryFollowsAtTopAndKeepsTheReadersPlace() = checkHistory(1f)
    @Test fun stackedHistoryFollowsAtTopAndKeepsTheReadersPlace() = checkHistory(2f)

    private fun checkHistory(scale: Float) {
        val log = history()
        compose.setContent {
            ConnectTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    ActivityScreen(log, {}, {})
                }
            }
        }
        compose.onAllNodesWithText("Duplicate").assertCountEquals(2)
        compose.runOnIdle { log.add("First today") }
        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.onNodeWithText("First today").assertIsDisplayed()
        compose.onNodeWithText("Yesterday").assertIsDisplayed()
        compose.onAllNodesWithText("Duplicate").assertCountEquals(2)

        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(100)
        // Two headers and one new line precede yesterday's 1,499 surviving rows.
        val anchor = compose.onNodeWithText("Event 1402")
        val top = anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle { log.add("Second today") }
        assertEquals(top, anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top)
        list.performScrollToIndex(0)
        compose.runOnIdle { log.add("Third today") }
        compose.onNodeWithText("Third today").assertIsDisplayed()
        assertEquals(1500, log.state.value.size)
        log.flush()
    }

    @Test fun restoredAndReopenedHistoryUsesCurrentLines() {
        var log = history()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { ConnectTheme { ActivityScreen(log, {}, {}) } }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(100)
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Event 1400").assertIsDisplayed()
        compose.runOnIdle { log.clear() }
        compose.onNodeWithText("No activity yet").assertIsDisplayed()
        compose.runOnIdle { log.add("Fresh"); log.flush() }
        compose.onNodeWithText("Fresh").assertIsDisplayed()
        log = ActivityLog(app)
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Fresh").assertIsDisplayed()
        compose.runOnIdle { log.add("After reopen") }
        compose.onNodeWithText("After reopen").assertIsDisplayed()
        log.flush()
    }
}
