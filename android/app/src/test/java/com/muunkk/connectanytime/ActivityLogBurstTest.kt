package com.muunkk.connectanytime

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ActivityLogBurstTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val share get() = compose.onNodeWithContentDescription(app.getString(R.string.share_activity))

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun collectionDefersCopiesButShareSeesChangesBeforeTheNextFrame() {
        File(app.filesDir, "activity.txt").writeText((1..1500).joinToString("\n") { "History $it" })
        val log = ActivityLog(app)
        val shared = mutableListOf<List<String>>()
        compose.setContent { ConnectTheme { ActivityScreen(log, {}, { shared.add(it) }) } }
        compose.onNodeWithText("History 1500").assertIsDisplayed()

        // Inspect the cache without calling state.value, which would populate it.
        val cache = ActivityLog::class.java.getDeclaredField("snapshot").apply { isAccessible = true }
        compose.mainClock.autoAdvance = false
        repeat(32) {
            log.add("Burst $it")
            compose.mainClock.scheduler.runCurrent()
            assertNull(cache.get(log))
        }
        share.performSemanticsAction(SemanticsActions.OnClick)
        log.clear()
        compose.mainClock.scheduler.runCurrent()
        share.performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.autoAdvance = true

        assertEquals(1500, shared.first().size)
        assertEquals("History 33", shared.first().first())
        assertEquals("Burst 31", shared.first().last().substring(15))
        assertEquals(emptyList<String>(), shared[1])
        compose.onNodeWithText("No activity yet").assertIsDisplayed()
    }

    @Test fun replacingTheLogWithEqualTextSwitchesShareAndSubsequentUpdates() {
        File(app.filesDir, "activity.txt").writeText("Same")
        val original = ActivityLog(app)
        val replacement = ActivityLog(app)
        val current = mutableStateOf(original)
        var shared = emptyList<String>()
        compose.setContent { ConnectTheme { ActivityScreen(current.value, {}, { shared = it }) } }
        compose.onNodeWithText("Same").assertIsDisplayed()
        compose.runOnIdle { current.value = replacement }
        share.performSemanticsAction(SemanticsActions.OnClick)
        assertNotSame(original.state.value, shared)
        assertSame(replacement.state.value, shared)
        compose.runOnIdle { replacement.add("New") }
        compose.onNodeWithText("New").assertIsDisplayed()
        replacement.flush()
    }
}
