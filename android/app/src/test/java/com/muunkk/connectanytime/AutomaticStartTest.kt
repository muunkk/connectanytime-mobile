package com.muunkk.connectanytime

import com.muunkk.connectanytime.StartWorld.Server
import java.io.File
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Starts nobody tapped for (after a restart, an update or a killed process, or from Always-on VPN)
 *  while the server can't be reached. They only ever present the saved session. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35], shadows = [StartWorld.Service::class, StartWorld.Vpn::class, StartWorld.Bridge::class,
    StartWorld.Tun::class, StartWorld.Networks::class])
class AutomaticStartTest {
    private val w = StartWorld()
    private val alwaysOn = "android.net.VpnService"
    private val starts = listOf(null, ConnectVpnService.AUTOMATIC, alwaysOn)
    @After fun close() = w.close()

    /** Another start in the same test, from a clean slate. */
    private fun again(action: String?, network: Boolean = true, server: Server = Server.Up) = w.run {
        if (controller != null) kill()
        held = true; keystoreFails = 0
        app.store.prefs.edit().remove("disconnected").remove("stayConnected").commit()
        saveSession()
        tries.clear(); logins.clear(); states.clear(); app.log.clear()
        this.network = network; this.server = server
        start(action)
    }
    /** Ms until the VPN is up, or null if it isn't within [limit]. */
    private fun untilUp(limit: Long): Long? {
        val from = w.now
        while (w.now - from < limit) { if (w.up) return w.now - from; w.advance(100) }
        return if (w.up) w.now - from else null
    }
    private fun assertOff(error: String?, session: Boolean) = w.run {
        assertEquals("Not connected", status)
        assertEquals(error, this.error)
        assertEquals(session, app.store.hasSession)
        assertTrue(stopped)
        assertNull(notification(Notices.ONGOING))
    }
    private fun assertStaysOff() = w.run {
        val before = tries.size
        network(true); server = Server.Up; held = true
        advance(3_600_000)
        assertEquals(before, tries.size)
        assertFalse(connected)
        assertEquals(emptyList<Long>(), logins)
    }

    @Test fun comesBackAfterAnyTimeWithNoNetwork() {
        for (action in starts) for (seconds in listOf(3, 12, 25, 40, 75, 3_600)) {
            again(action, network = false)
            w.advance(seconds * 1000L)
            assertFalse(w.connected)
            w.network(true)
            val back = untilUp(60_000)
            println("SDK ${android.os.Build.VERSION.SDK_INT}, no network for $seconds s: ${back ?: "never"} ms")
            assertNotNull("$action $seconds s", back)
            // The first tries keep their times; once waiting, the network's return starts one.
            assertTrue("$action $seconds s: $back", back!! <= if (seconds > 30) 2_100 else 5_100)
            assertEquals(emptyList<Long>(), w.logins)
            assertTrue(w.app.store.running)
            assertEquals("Connected", w.notification(Notices.ONGOING)?.first)
        }
    }

    @Test fun comesBackWhenTheServerDoes() {
        for (server in listOf(Server.Dead, Server.Silent)) for (seconds in listOf(12, 45, 75, 1_500)) {
            again(null, server = server)
            w.advance(seconds * 1000L)
            w.server = Server.Up
            val back = untilUp(120_000)
            println("SDK ${android.os.Build.VERSION.SDK_INT}, server $server for $seconds s: ${back ?: "never"} ms, ${w.tries.size} tries")
            assertTrue("$server $seconds s: $back", back != null && back <= 91_000)
            assertEquals(emptyList<Long>(), w.logins)
        }
    }

    @Test fun stopsAfterHalfAnHourOnlineAndKeepsTheSession() = w.run {
        server = Server.Dead
        start(null)
        advance(29 * 60_000)
        assertTrue(ConnectApp.state.value.busy)
        advance(3 * 60_000)
        assertOff("Couldn't reach the VPN server for 30 minutes. Tap Connect to try again.", session = true)
        assertStaysOff()
    }

    @Test fun timeOfflineDoesNotCountTowardsTheHalfHour() = w.run {
        network = false
        start(null)
        advance(8 * 3_600_000)
        network(true)
        assertNotNull(untilUp(2_100))
    }

    @Test fun anEndedSessionEndsItAndSaysSo() {
        for (offline in listOf(0L, 12_000L, 40_000L, 3_600_000L)) {
            again(null, network = offline == 0L, server = Server.Refuses)
            w.advance(offline)
            w.network(true)
            w.advance(20_000)
            assertOff(StartRule.REFUSAL, session = false)
            assertEquals("VPN session ended", w.notification(Notices.ENDED)?.first)
            assertEquals(1, w.tries.count { it.result == NativeBridge.SESSION_ENDED })
            assertStaysOff()
        }
    }

    @Test fun aBusyKeystoreIsAskedAgain() {
        for (action in starts) {
            again(action)
            assertEquals(0L, untilUp(1_000))
            w.kill(); w.keystoreFails = 1; w.tries.clear()
            w.start(action)
            assertFalse(w.connected)
            assertNotNull(untilUp(2_100))
            assertEquals(1, w.tries.size)
            assertEquals(emptyList<Long>(), w.logins)
        }
    }

    @Test fun aKeystoreThatKeepsFailingStopsItAndKeepsTheSession() = w.run {
        val error = "Couldn't read your saved login. Try again, or save your password again if this keeps happening."
        val stored = app.store.prefs.getString("session", null)
        keystoreFails = Int.MAX_VALUE
        start(null)
        advance(60_000)
        assertOff(error, session = true)
        assertTrue("$keystoreReads", keystoreReads in 2..5)
        assertEquals(stored, app.store.prefs.getString("session", null))
        assertEquals(0, tries.size)

        // The same once it's waiting, also with no network, where nothing else would stop it.
        kill(); network = false; keystoreFails = 0
        start(null)
        advance(3_600_000)
        assertTrue(ConnectApp.state.value.busy)
        keystoreReads = 0; keystoreFails = Int.MAX_VALUE
        advance(600_000)
        assertOff(error, session = true)
        assertTrue("$keystoreReads", keystoreReads in 2..5)
        assertEquals(stored, app.store.prefs.getString("session", null))
    }

    /** The server has answered: a session that can't be saved again just now is still good. */
    @Test fun aBusyKeystoreAfterTheServerAnsweredKeepsTheConnection() {
        for (offline in listOf(0L, 60_000L)) {
            again(null, network = false)
            w.advance(offline)
            // While the server takes its time: the next Keystore call is the one that saves.
            w.later(0) { w.network(true) }
            w.server = Server.Silent
            w.later(6_000) { w.server = Server.Up; w.keystoreFails = 1 }
            w.advance(60_000)
            assertTrue("offline $offline: ${w.log()}", w.up)
            assertTrue(w.app.store.hasSession)
            assertEquals(1, w.tries.count { it.result == 0 })
            assertEquals(emptyList<Long>(), w.logins)
        }
    }

    @Test fun startsAgainAfterEveryKill() = w.run {
        network = false
        for (seconds in listOf(1, 8, 20, 35, 90, 400)) { start(null); advance(seconds * 1000L); kill() }
        start(null)
        advance(35_000)
        network(true)
        assertNotNull(untilUp(2_100))
        repeat(8) { kill(); start(null); assertNotNull(untilUp(1_000)) }
        assertEquals(emptyList<Long>(), logins)
    }

    @Test fun aFlappingNetworkIsNoLoop() = w.run {
        network = false
        start(null)
        advance(40_000)
        tries.clear()
        repeat(300) { network(it % 2 == 0); advance(1_000) }
        assertFalse(connected)
        val flapping = tries.size
        assertTrue("$flapping", flapping <= 30)
        network(false); network(true)
        assertNotNull(untilUp(2_100))
        assertEquals(emptyList<Long>(), logins)
    }

    private val stops: List<Pair<String, () -> Unit>> = listOf(
        "Disconnect" to { w.app.store.disconnected = true; w.send(ConnectVpnService.DISCONNECT); Unit },
        "revoked" to { w.service.onRevoke() },
        "another VPN" to { w.otherVpn() },
        "Stay Connected off" to { w.stayConnected(false) },
    )
    /** Ms after the start: the first try, between tries, the last one, and all along the wait. */
    @Test fun stopsAtOnceInEveryPhase() {
        for (server in listOf(null, Server.Dead, Server.Silent)) for ((name, stop) in stops)
            for (at in listOf(1L, 2_000L, 12_000L, 29_999L, 30_001L, 33_000L, 47_000L, 600_000L)) {
                again(null, network = server != null, server = server ?: Server.Up)
                val label = "$name at $at, ${server ?: "no network"}"
                w.later(at, stop)
                w.advance(at)
                w.advance(0)
                assertEquals(label, "Not connected", w.status)
                assertNull(label, w.error)
                assertNull(label, w.notification(Notices.ONGOING))
                assertTrue(label, w.stopped)
                assertEquals(label, name != "Disconnect", w.app.store.hasSession)
                if (at == 47_000L || at == 1L) assertStaysOff()
            }
    }

    @Test fun stopsAtOnceWhileTheKeystoreIsBusy() {
        for ((name, stop) in stops) {
            again(null)
            w.kill(); w.tries.clear(); w.keystoreFails = Int.MAX_VALUE
            w.start(null)
            w.later(5_000, stop)
            w.advance(5_000)
            assertEquals(name, "Not connected", w.status)
            assertEquals(name, name != "Disconnect", w.app.store.hasSession)
            assertEquals(0, w.tries.size)
        }
    }

    /** Android tells a service without an interface nothing, and lists other profiles' VPNs too. */
    @Test fun onlyLosingTheVpnToAnotherAppStopsIt() = w.run {
        network = false
        start(alwaysOn)
        advance(40_000)
        assertNotNull(vpns)
        val seen = vpns!!
        seen.onAvailable(org.robolectric.shadows.ShadowNetwork.newInstance(77))
        advance(60_000)
        assertTrue(ConnectApp.state.value.busy)
        held = false // a VPN that leaves this app out isn't reported: the next try finds out
        advance(61_000)
        assertOff("VPN consent is needed. Open ConnectAnytime.", session = true)
        assertNull(vpns)
    }

    @Test fun aRunningVpnOutlivesStayConnected() = w.run {
        network = false
        start(null)
        advance(60_000)
        network(true)
        assertNotNull(untilUp(2_100))
        stayConnected(false)
        advance(10_000)
        assertTrue(up)
        assertNull(vpns)
        kill()
        start(null)
        assertFalse(ConnectApp.state.value.busy)
    }

    @Test fun startsWithNothingToRejoinStayAsTheyWere() = w.run {
        app.store.clearSession()
        for (action in listOf(ConnectVpnService.AUTOMATIC, alwaysOn)) {
            start(action)
            assertEquals(StartRule.REFUSAL, error)
            assertTrue(stopped)
            advance(600_000)
            kill()
        }
        saveSession(); app.store.disconnected = true
        start(alwaysOn)
        assertEquals(StartRule.REFUSAL, error)
        kill()
        app.store.disconnected = false; stayConnected(false)
        start(null)
        assertFalse(ConnectApp.state.value.busy)
        assertEquals(0, tries.size)
        // Always-on is Android's own setting, so it still starts with Stay Connected off.
        kill(); network = false
        start(alwaysOn)
        advance(60_000)
        network(true)
        assertNotNull(untilUp(2_100))
        assertEquals(emptyList<Long>(), logins)
    }

    /** The launcher shortcut can still say Connect. That's a tap, so it may log in, once. */
    @Test fun connectDuringTheWaitDoesWhatItDoesWhenOff() {
        for ((server, logins) in listOf(Server.Up to 0, Server.Refuses to 1)) {
            again(null, server = Server.Dead)
            w.advance(200_000)
            w.server = server; w.tries.clear()
            w.send(ConnectVpnService.CONNECT)
            w.advance(0)
            assertTrue("$server", w.up)
            assertEquals(1, w.tries.size)
            assertEquals(logins, w.logins.size)
            // Its own network watch is gone, so this is one VPN with one watchdog.
            w.advance(600_000)
            assertTrue(w.up)
            assertEquals(logins, w.logins.size)
        }
        // Tapped while a try hangs, whose session turns out to have ended.
        again(null, server = Server.Silent)
        w.advance(100_000)
        while (!w.calling) w.advance(100)
        w.send(ConnectVpnService.CONNECT)
        w.later(100) { w.server = Server.Refuses }
        w.advance(60_000)
        assertTrue(w.up)
        assertEquals(1, w.logins.size)
        // Unreachable: it fails and stays off, as a tap does.
        again(null, server = Server.Dead)
        w.advance(100_000)
        w.send(ConnectVpnService.CONNECT)
        w.advance(20_000)
        assertOff("unreachable", session = true)
        assertStaysOff()
    }

    @Test fun saysItIsWaitingAndNeverThatTrafficIsInTheVpn() = w.run {
        network = false
        start(ConnectVpnService.AUTOMATIC)
        assertEquals("Connecting…" to "Approve Duo on your phone if it asks.", notification(Notices.ONGOING))
        for (step in 0 until 40) {
            advance(100_000)
            assertEquals(Phase.Connecting, ConnectApp.state.value.phase())
            assertEquals("Connecting…" to "Waiting to reach the VPN server. Traffic isn’t using the VPN yet.", notification(Notices.ONGOING))
        }
        network(true)
        advance(2_000)
        assertEquals("Connected", notification(Notices.ONGOING)?.first)
        assertEquals(listOf(Phase.Connecting, Phase.Connecting, Phase.Connected), states.map { it.second.phase() })
        // From here on it's any other VPN: a drop is "Reconnecting…".
        network(false); endRun(-110); advance(1_000)
        assertEquals("Reconnecting…", status)
        assertTrue(log().none { "Back up" in it })
    }

    @Test fun hoursOfflineCostAboutATryAMinute() {
        for ((name, ms) in listOf("10 min" to 600_000L, "1 h" to 3_600_000L, "8 h" to 28_800_000L)) {
            again(null, network = false)
            w.app.log.clear(); w.tries.clear(); w.timers = 0
            val start = w.now
            w.kill(); w.start(null); w.advance(start + ms - w.now)
            println("SDK ${android.os.Build.VERSION.SDK_INT}, offline $name: ${w.tries.size} tries, ${w.timers} timers, ${w.log().size} log lines")
            assertTrue(w.connected.not() && ConnectApp.state.value.busy)
            assertTrue("$name ${w.tries.size}", w.tries.size <= ms / 60_000 + 6)
            assertTrue("$name ${w.timers}", w.timers <= ms / 10_000 + ms / 60_000 + 20)
        }
    }

    /** Whatever happens, an automatic start never logs in, and is up soon after it can be. */
    @Test fun randomSequences() {
        val dump = System.getenv("AUTOMATIC_START_TRACE")?.let(::File)
        for (seed in 0 until (System.getenv("AUTOMATIC_START_SEEDS")?.toInt() ?: 60)) {
            val r = Random(seed)
            val steps = StringBuilder()
            var ended = false; var taps = 0; var refusals = 0; var reachableMs = 0L; var upMs = 0L
            again(starts[r.nextInt(3)], network = r.nextInt(3) == 0, server = if (r.nextInt(3) == 0) Server.Dead else Server.Up)
            fun pass(ms: Long) {
                val end = w.now + ms
                while (w.now < end) {
                    val step = minOf(500, end - w.now)
                    w.advance(step)
                    if (w.reachable) { reachableMs += step; if (w.up) upMs += step }
                }
            }
            repeat(14) {
                val event = r.nextInt(26)
                steps.append(event).append(' ')
                val wait = if (r.nextInt(3) == 0) r.nextLong(400_000) else r.nextLong(40_000)
                when (event) {
                    in 0..5 -> w.network(false)
                    in 6..10 -> w.network(true)
                    11, 12 -> w.server = Server.Dead
                    13 -> w.server = Server.Silent
                    in 14..17 -> w.server = Server.Up
                    18, 19, 20 -> if (!ended) { w.kill(); w.start(null) }
                    21 -> if (!ended) { w.kill(); w.keystoreFails = r.nextInt(1, 4); w.start(null) }
                    22 -> if (r.nextInt(3) == 0) { w.server = Server.Refuses; ended = true }
                    23 -> if (r.nextInt(4) == 0) { w.send(ConnectVpnService.DISCONNECT); ended = true }
                    24 -> if (r.nextInt(4) == 0 && !w.connected) { w.stayConnected(false); ended = true }
                    25 -> if (r.nextInt(3) == 0) { taps++; w.send(ConnectVpnService.CONNECT) }
                }
                pass(wait)
            }
            refusals = w.tries.count { it.result == NativeBridge.SESSION_ENDED }
            w.keystoreFails = 0; w.network(true); if (w.server != Server.Refuses) w.server = Server.Up
            val back = untilUp(130_000)
            dump?.appendText("$seed\t${android.os.Build.VERSION.SDK_INT}\tended=$ended\ttaps=$taps\tlogins=${w.logins.size}\trefusals=$refusals\treachable=$reachableMs\tup=$upMs\tback=${back ?: "never"}\tsession=${w.app.store.hasSession}\terror=${w.error}\t$steps\n")
            if (dump != null) continue
            if (taps == 0) assertEquals("seed $seed", emptyList<Long>(), w.logins)
            if (taps == 0 && !ended) assertTrue("seed $seed ($steps): $back ${w.log().takeLast(8)}", back != null && back <= 91_000)
        }
    }
}
