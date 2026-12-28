package com.muunkk.connectanytime

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [35])
class ActivityLogConcurrencyTest {
    private val pool = Executors.newCachedThreadPool()
    private val writing = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val persisted = CountDownLatch(1)
    private val saved = mutableListOf<List<String>>()

    @After fun cleanUp() {
        release.countDown()
        pool.shutdownNow()
    }

    private fun blockedLog(fail: Boolean = false): ActivityLog {
        val log = ActivityLog(ApplicationProvider.getApplicationContext<ConnectApp>()) { _, snapshot ->
            if (writing.count > 0) {
                writing.countDown()
                assertTrue(release.await(10, SECONDS))
                if (fail) throw IOException()
            }
            saved.add(snapshot.map { it.substringAfterLast(' ') })
            persisted.countDown()
        }
        log.add("first")
        pool.submit { log.flush() }
        assertTrue(writing.await(5, SECONDS))
        return log
    }

    @Test fun forcedFlushWaitsEvenWhenTheWriterAlreadyTookTheOnlySnapshot() {
        val log = blockedLog()
        val entered = CountDownLatch(1)
        val forced = pool.submit {
            entered.countDown()
            log.flush()
        }
        assertTrue(entered.await(5, SECONDS))
        try {
            forced.get(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            throw AssertionError("flush returned before the write completed")
        } catch (_: TimeoutException) {
            release.countDown()
        }
        forced.get(5, SECONDS)
        assertEquals(listOf(listOf("first")), saved)
    }

    @Test fun addCanFinishDuringWriteAndShutdownFlushWaitsForBothSnapshots() {
        val log = blockedLog()
        pool.submit { log.add("stopped") }.get(5, SECONDS)
        val stopping = pool.submit { log.flush() }
        assertFalse(stopping.isDone)
        release.countDown()
        stopping.get(5, SECONDS)
        assertEquals(listOf(listOf("first"), listOf("first", "stopped")), saved)
    }

    @Test fun addDuringFailedWriteStillSchedulesFullRetry() {
        val log = blockedLog(fail = true)
        pool.submit { log.add("later") }.get(5, SECONDS)
        release.countDown()
        assertTrue(persisted.await(5, SECONDS))
        assertEquals(listOf(listOf("first", "later")), saved)
    }

    @Test fun clearFollowsOldWriteAndLaterAddsStartFresh() {
        val log = blockedLog()
        val cleared = CountDownLatch(1)
        runBlocking {
            launch(Dispatchers.Unconfined) {
                log.state.drop(1).take(1).collect { if (it.isEmpty()) cleared.countDown() }
            }
            val clearing = pool.submit { log.clear() }
            assertTrue(cleared.await(5, SECONDS))
            assertFalse(clearing.isDone)
            release.countDown()
            clearing.get(5, SECONDS)
        }
        assertEquals(listOf(listOf("first"), emptyList()), saved)
        log.add("later")
        log.flush()
        assertEquals(listOf("later"), saved.last())
    }

    @Test fun firstObserverDuringWriteCanFlushInlineOnAddAndClear() {
        val log = blockedLog()
        val registered = CountDownLatch(1)
        val flushing = CountDownLatch(1)
        val observed = mutableListOf<List<String>>()
        val observer = pool.submit {
            runBlocking {
                launch(Dispatchers.Unconfined) {
                    log.state.take(3).collect { lines ->
                        observed.add(lines.map { it.substringAfterLast(' ') })
                        if (observed.size > 1) {
                            flushing.countDown()
                            log.flush()
                        }
                    }
                }
                registered.countDown()
            }
        }
        assertTrue(registered.await(5, SECONDS))
        val adding = pool.submit { log.add("second") }
        assertTrue(flushing.await(5, SECONDS))
        assertFalse(adding.isDone)
        val clearing = pool.submit { log.clear() }
        release.countDown()
        adding.get(5, SECONDS)
        clearing.get(5, SECONDS)
        observer.get(5, SECONDS)

        val expected = listOf(listOf("first"), listOf("first", "second"), emptyList())
        assertEquals(expected, observed)
        assertEquals(expected, saved)
        assertTrue(log.state.value.isEmpty())
    }

    @Test fun inlineObserverCanWaitForConcurrentFlushAndFlushAgain() = runBlocking {
        val log = ActivityLog(ApplicationProvider.getApplicationContext<ConnectApp>()) { _, snapshot ->
            saved.add(snapshot)
        }
        launch(Dispatchers.Unconfined) {
            log.state.drop(1).take(1).collect {
                pool.submit { log.flush() }.get(5, SECONDS)
                log.flush()
            }
        }
        log.add("observed")
        assertEquals(listOf(log.state.value), saved)
    }
}
