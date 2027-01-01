package com.muunkk.connectanytime

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ActivityLogObserverTest {
    @get:Rule val compose = createComposeRule()
    private val log get() = ApplicationProvider.getApplicationContext<ConnectApp>().log

    @Test fun observersShareSnapshotsAndReopenWithCurrentHistory() = runBlocking {
        log.clear()
        val state = log.state
        var first = emptyList<String>()
        var second = emptyList<String>()
        val one = launch(Dispatchers.Unconfined) { state.collect { first = it } }
        val two = launch(Dispatchers.Unconfined) { state.collect { second = it } }
        log.add("one")
        assertSame(first, second)
        one.cancelAndJoin()
        log.add("two")
        two.cancelAndJoin()
        log.add("three")
        assertEquals(3, state.first().size)
        assertSame(state.value, state.first())
        log.clear()
        assertEquals(emptyList<String>(), state.first())
        assertEquals(listOf("one"), first.map { it.substringAfterLast(' ') })
        assertEquals(listOf("one", "two"), second.map { it.substringAfterLast(' ') })
    }

    @Test fun restartingActivityPicksUpChangesWhileStopped() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val history = log
        owner.lifecycle.currentState = STARTED
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ConnectTheme { ActivityScreen(history, {}, {}) }
            }
        }
        repeat(5) { i ->
            compose.runOnIdle { owner.lifecycle.currentState = CREATED }
            compose.runOnIdle {
                history.clear()
                history.add("Away $i")
            }
            compose.onNodeWithText("Away $i").assertDoesNotExist()
            compose.runOnIdle { owner.lifecycle.currentState = STARTED }
            compose.onNodeWithText("Away $i").assertIsDisplayed()
            compose.runOnIdle { history.add("Live $i") }
            compose.onNodeWithText("Live $i").assertIsDisplayed()
        }
        history.flush()
    }
}
