@file:Suppress("DEPRECATION") // ShadowNetworkInfo

package com.muunkk.connectanytime

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

/** Connect tapped with a saved session and a network, but the server can't be reached: the
 *  session is tried again between the login attempts, which are due 3 and 9 s in. The waits
 *  are real, as in OfflineConnectTest. Nothing leaves the machine: JNI is a stub. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RetrySessionTest.Bridge::class, RetrySessionTest.Sessions::class,
    OfflineConnectTest.Tun::class, StartupNetworkTest.Networks::class])
class RetrySessionTest {
    @Implements(Store::class, isInAndroidSdk = false)
    class Sessions {
        companion object { @Volatile var saved = SAVED; val newLogins = CopyOnWriteArrayList<Boolean>() }
        @RealObject lateinit var store: Store
        @Implementation fun password() = "stub"
        @Implementation fun session() = if (store.hasSession) saved else null
        @Implementation fun saveSession(s: SavedSession, loginAt: Long?) {
            newLogins.add(loginAt != null)
            store.prefs.edit().putString("session", "stub").commit()
        }
    }

    @Implements(NativeBridge::class, isInAndroidSdk = false)
    class Bridge {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
            val resumes = CopyOnWriteArrayList<Long>()
            val cookies = CopyOnWriteArrayList<String>()
            val logins = CopyOnWriteArrayList<Long>()
            val commands = CopyOnWriteArrayList<Int>()
            /** What the nth of each (from 0) returns. */
            @Volatile var resumed: (Int) -> Int = { 0 }
            @Volatile var loggedIn: (Int) -> Int = { NativeBridge.UNREACHABLE }
            @Volatile var canStop = true
            @Volatile var stopped = CountDownLatch(1)
            /** A server that says nothing: until this client is told to stop. */
            fun hang(): Int { assertTrue(stopped.await(30, TimeUnit.SECONDS)); return -1 }
        }
        @Implementation fun setNetwork(handle: Long) {}
        @Implementation fun create(s: ByteArray, u: ByteArray, p: ByteArray, cb: NativeBridge.Callbacks): Long {
            stopped = CountDownLatch(1)
            return 1L
        }
        @Implementation fun lookupCanStop() = canStop
        @Implementation fun resume(handle: Long, saved: Array<String>): Int {
            resumes.add(SystemClock.uptimeMillis()); cookies.add(saved[1])
            return resumed(resumes.size - 1)
        }
        @Implementation fun connect(handle: Long): Int {
            logins.add(SystemClock.uptimeMillis())
            return loggedIn(logins.size - 1)
        }
        @Implementation fun abortBeforePassword(handle: Long) = false
        @Implementation fun error(handle: Long) = "unreachable"
        @Implementation fun saved(handle: Long) = arrayOf("https://192.0.2.1/", "stub", "192.0.2.1", "", "")
        @Implementation fun config(handle: Long) =
            arrayOf("192.0.2.9", "255.255.255.0", "", "192.0.2.1", "", "", "", "192.0.2.1", "", "", "", "1300")
        @Implementation fun run(handle: Long, fd: Int): Int { stopped.await(); return -4 }
        @Implementation fun command(handle: Long, command: Int) {
            commands.add(command)
            if (command != NativeBridge.RECONNECT) stopped.countDown()
        }
        @Implementation fun free(handle: Long) {}
    }

    private val app = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val controller = Robolectric.buildService(ConnectVpnService::class.java).create()
    private val service = controller.get()
    private val networks = shadowOf(service.getSystemService(ConnectivityManager::class.java)) as StartupNetworkTest.Networks
    private val queue = ConnectVpnService::class.java.getDeclaredField("queue")
        .apply { isAccessible = true }.get(service) as ExecutorService
    private var tapped = 0L
    private val clock = Thread {
        var last = System.nanoTime() / 1_000_000
        try {
            while (true) {
                Thread.sleep(1)
                val now = System.nanoTime() / 1_000_000
                if (now > last) SystemClock.sleep(now - last)
                last = now
            }
        } catch (_: InterruptedException) {}
    }.apply { isDaemon = true }

    @Before fun online() {
        networks.clearAllNetworks()
        val wifi = ShadowNetwork.newInstance(42)
        networks.addNetwork(wifi, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true))
        networks.setNetworkCapabilities(wifi, ShadowNetworkCapabilities.newInstance().apply {
            for (c in listOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED)) shadowOf(this).addCapability(c)
        })
        with(Bridge) {
            resumes.clear(); cookies.clear(); logins.clear(); commands.clear()
            resumed = { NativeBridge.UNREACHABLE }; loggedIn = { NativeBridge.UNREACHABLE }; canStop = true
        }
        Sessions.saved = SAVED; Sessions.newLogins.clear()
        app.store.prefs.edit().clear().putString("user", "demo").putString("server", "192.0.2.1")
            .putString("session", "stub").commit()
        clock.start()
    }

    @After fun stop() {
        controller.destroy()
        val ended = queue.awaitTermination(5, TimeUnit.SECONDS)
        clock.interrupt(); clock.join()
        assertTrue(ended)
        val application: Application = app
        if (application is Configuration.Provider) {
            // Finish background SQLite startup before Robolectric switches SDKs.
            WorkManager.getInstance(application).getWorkInfosByTag("retry-test").get(10, TimeUnit.SECONDS)
        }
    }

    private fun send(action: String, id: Int = 1) { service.onStartCommand(Intent(action), 0, id) }
    private fun connect() { tapped = SystemClock.uptimeMillis(); send(ConnectVpnService.CONNECT) }
    private fun until(ms: Long, done: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return true
            Thread.sleep(1)
        }
        return done()
    }
    private fun elapsed() = SystemClock.uptimeMillis() - tapped
    private fun awaitConnected(ms: Long) = assertTrue(until(ms) { ConnectApp.state.value.connected })
    private fun awaitFailed(ms: Long) = assertTrue(until(ms) { ConnectApp.state.value.run { !busy && error != null } })
    /** [n] logins, when they're due without any rejoin in between. */
    private fun assertLoginsOnTime(n: Int) {
        val at = Bridge.logins.map { it - tapped }
        assertEquals("$at", n, at.size)
        at.zip(listOf(0L, 3_000L, 9_000L)).forEach { (t, due) -> assertTrue("$at", t in due - 10..due + 900) }
    }

    @Test fun rejoinsWithoutALoginOnceTheServerIsBack() {
        Bridge.resumed = { if (elapsed() < 1_200) NativeBridge.UNREACHABLE else 0 }
        connect()
        awaitConnected(5_000)
        assertEquals(1, Bridge.logins.size) // the one that never got through
        assertEquals(listOf(false), Sessions.newLogins) // still the old login's session
    }

    @Test fun rejoinsDuringTheSecondWait() {
        Bridge.resumed = { if (elapsed() < 5_000) NativeBridge.UNREACHABLE else 0 }
        connect()
        awaitConnected(12_000)
        assertEquals(2, Bridge.logins.size)
        assertEquals(listOf(false), Sessions.newLogins)
    }

    @Test fun aServerThatNeverAnswersDelaysNoLogin() {
        connect()
        awaitFailed(15_000)
        assertLoginsOnTime(3)
        assertTrue("${Bridge.resumes.size}", Bridge.resumes.size in 4..10)
        assertTrue(app.store.hasSession)
    }

    @Test fun aHungRejoinYieldsToTheLogin() {
        Bridge.resumed = { if (it == 0) NativeBridge.UNREACHABLE else Bridge.hang() }
        Bridge.loggedIn = { if (it == 0) NativeBridge.UNREACHABLE else 0 }
        connect()
        awaitConnected(6_000)
        assertLoginsOnTime(2)
        assertEquals(2, Bridge.resumes.size)
        assertEquals(listOf(NativeBridge.DETACH), Bridge.commands) // not logged out
        assertEquals(listOf(true), Sessions.newLogins)
    }

    @Test fun aLookupThatCannotStopIsNeverStarted() {
        Bridge.canStop = false
        Bridge.loggedIn = { if (it == 0) NativeBridge.UNREACHABLE else 0 }
        connect()
        awaitConnected(6_000)
        assertLoginsOnTime(2)
        assertEquals(1, Bridge.resumes.size)
    }

    @Test fun aSessionThatTurnsOutToHaveEndedLogsInOnTime() {
        Bridge.resumed = { if (it == 0) NativeBridge.UNREACHABLE else NativeBridge.SESSION_ENDED }
        Bridge.loggedIn = { if (it == 0) NativeBridge.UNREACHABLE else 0 }
        connect()
        awaitConnected(6_000)
        assertLoginsOnTime(2)
        assertEquals(2, Bridge.resumes.size) // not asked again once it has answered
        assertEquals(listOf(true), Sessions.newLogins)
    }

    private fun assertNoMoreRejoinsAfter(answer: Int) {
        Bridge.resumed = { answer }
        Bridge.loggedIn = { if (it == 0) NativeBridge.UNREACHABLE else 0 }
        connect()
        awaitConnected(6_000)
        assertLoginsOnTime(2)
        assertEquals(1, Bridge.resumes.size)
    }
    @Test fun anEndedSessionLogsInAsBefore() = assertNoMoreRejoinsAfter(NativeBridge.SESSION_ENDED)
    @Test fun anyOtherAnswerLogsInAsBefore() = assertNoMoreRejoinsAfter(-1)

    @Test fun anUnansweredCandidateIsTriedAgainAfterTheSavedKey() {
        Sessions.saved = SAVED.copy(candidate = "newer")
        Bridge.resumed = { listOf(NativeBridge.SESSION_ENDED, NativeBridge.UNREACHABLE, NativeBridge.SESSION_ENDED).getOrElse(it) { 0 } }
        connect()
        awaitConnected(3_000)
        assertEquals(listOf("stub", "newer", "stub", "newer"), Bridge.cookies)
        assertEquals(1, Bridge.logins.size)
    }

    @Test fun aWrongPasswordOrDeniedDuoEndsIt() {
        Bridge.loggedIn = { -1 }
        connect()
        awaitFailed(2_000)
        until(3_500) { false }
        assertEquals(1, Bridge.logins.size)
        assertEquals(1, Bridge.resumes.size)
    }

    @Test fun anAutomaticStartKeepsItsSchedule() {
        tapped = SystemClock.uptimeMillis()
        send(ConnectVpnService.AUTOMATIC)
        until(4_500) { false }
        assertEquals(1, Bridge.resumes.size)
        assertEquals(0, Bridge.logins.size)
    }

    private fun assertDisconnects() {
        connect()
        assertTrue(until(3_000) { Bridge.resumes.size == 2 })
        until(100) { false }
        send(ConnectVpnService.DISCONNECT, 2)
        queue.submit {}.get(1_500, TimeUnit.MILLISECONDS) // without waiting for the login due at 3 s
        until(3_500) { false }
        assertEquals(2, Bridge.resumes.size)
        assertEquals(1, Bridge.logins.size)
        assertFalse(ConnectApp.state.value.busy)
        assertFalse(app.store.hasSession)
    }
    @Test fun disconnectBetweenRejoins() = assertDisconnects()
    @Test fun disconnectDuringARejoin() {
        Bridge.resumed = { if (it == 0) NativeBridge.UNREACHABLE else Bridge.hang() }
        assertDisconnects()
    }

    private companion object {
        val SAVED = SavedSession("192.0.2.1", "demo", "https://192.0.2.1/", "stub", "192.0.2.1", "")
    }
}
