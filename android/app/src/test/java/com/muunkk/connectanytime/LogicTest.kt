package com.muunkk.connectanytime

import java.math.BigInteger
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    @Test fun disconnectCancelsQueuedConnect() {
        val commands = CommandGeneration()
        commands.next() // Disconnect
        val queued = commands.next() // Connect while stopping
        commands.next() // Disconnect before the queue drains
        assertFalse(commands.isCurrent(queued))
    }
    @Test fun disconnectCancelsAlreadyPostedRestart() {
        val commands = CommandGeneration()
        commands.next()
        val posted = commands.next()
        assertTrue(commands.isCurrent(posted)) // queue posts restart
        commands.next()
        assertFalse(commands.isCurrent(posted)) // main executes restart
        val newer = commands.next()
        assertTrue(commands.isCurrent(newer))
        assertFalse(commands.isCurrent(posted))
    }
    @Test fun firstNetworkCallbackIsBaseline() {
        val baseline = NetworkBaseline()
        assertFalse(baseline.changed("wifi,wlan0,gateway"))
        assertFalse(baseline.changed("wifi,wlan0,gateway"))
        assertTrue(baseline.changed("cell,rmnet0,gateway"))
        assertTrue(baseline.changed("offline"))
        assertFalse(baseline.changed("offline"))
    }
    @Test fun firstOfflineCallbackIsAlsoBaseline() {
        val baseline = NetworkBaseline()
        assertFalse(baseline.changed("offline"))
        assertTrue(baseline.changed("wifi"))
    }

    @Test fun routesAcceptMasksAndNormalize() {
        assertEquals("10.0.0.0/8", Prefix.parse("10.1.2.3/255.0.0.0").text)
        assertEquals("192.168.1.0/24", Prefix.parse("192.168.1.4/24").text)
        assertEquals(128, Prefix.parse("2001:db8::5/64").width)
        assertEquals(64, Prefix.parse("2001:db8::5/64").bits)
        assertEquals(0, Prefix.parse("0.0.0.0/0").bits)
    }
    @Test fun routesRejectMalformedAndNoncontiguousMasks() {
        listOf("host.test/8", "1.2.3.256/24", "1.2.3.4/33", "1.2.3.4/-1",
            "10.0.0.0/255.0.255.0", "::1/129", "::ffff:192.0.2.1/128", "1.2.3/24").forEach {
            assertThrows(it, IllegalArgumentException::class.java) { Prefix.parse(it) }
        }
    }
    @Test fun complementCoversExactlyTheIncludedAddresses() {
        // Exhaustively check a /24: no gaps, overlaps or excluded destinations.
        val includes = listOf(Prefix.parse("10.0.0.0/24"))
        val excludes = listOf(Prefix.parse("10.0.0.64/26"), Prefix.parse("10.0.0.17/32"))
        val result = Prefix.complement(includes, excludes)
        for (i in 0..255) {
            val address = Prefix.parse("10.0.0.$i/32")
            val wanted = i !in 64..127 && i != 17
            assertEquals("address $i", if (wanted) 1 else 0, result.count { it.contains(address) })
        }
        assertTrue(Prefix.complement(includes, listOf(Prefix.parse("0.0.0.0/0"))).isEmpty())
        assertEquals(includes, Prefix.complement(includes, listOf(Prefix.parse("192.168.0.0/16"))))
    }
    private fun checkComplement(includes: List<Prefix>, excludes: List<Prefix>): List<Prefix> {
        val expected = excludes.fold(includes.distinct()) { routes, exclude ->
            routes.flatMap { it.subtract(exclude) }
        }
        val actual = Prefix.complement(includes, excludes)
        assertEquals("includes=$includes excludes=$excludes", expected, actual)
        return actual
    }

    @Test fun complementExhaustsEveryPrefixAndExclusionSetInFourAddresses() {
        for (width in listOf(32, 128)) {
            // All seven CIDRs in a /30 or /126, paired with their literal address sets.
            val blocks = listOf(0..3, 0..1, 2..3, 0..0, 1..1, 2..2, 3..3)
            val prefixes = blocks.map { block ->
                Prefix(BigInteger.valueOf(block.first.toLong()), width - Integer.numberOfTrailingZeros(block.count()), width)
            }
            for (mask in 0 until (1 shl blocks.size)) {
                val excluded = blocks.indices.filter { mask and (1 shl it) != 0 }
                val holes = excluded.map { prefixes[it] }
                for (i in blocks.indices) {
                    val routes = checkComplement(listOf(prefixes[i]), holes)
                    // Expand via the literal ranges, independently of contains and subtract.
                    val expected = blocks[i].filter { address -> excluded.none { address in blocks[it] } }
                    val actual = routes.flatMap { blocks[prefixes.indexOf(it)] }
                    assertEquals("width=$width include=$i mask=$mask", expected, actual)
                }
            }
        }
    }

    @Test fun complementHandlesFirstAndLastHostsAndBothSidesOfTheHighBit() {
        for (width in listOf(32, 128)) {
            val root = Prefix(BigInteger.ZERO, 0, width)
            val high = BigInteger.ONE.shiftLeft(width - 1)
            val halves = listOf(Prefix(BigInteger.ZERO, 1, width), Prefix(high, 1, width))
            val hosts = listOf(BigInteger.ZERO, high - BigInteger.ONE, high, high + high - BigInteger.ONE)
                .map { Prefix(it, width, width) }
            checkComplement(emptyList(), hosts)
            checkComplement(listOf(root), hosts.reversed())
            assertTrue(checkComplement(hosts, hosts.reversed()).isEmpty())
            assertTrue(checkComplement(listOf(root), hosts + halves).isEmpty())
            assertTrue(checkComplement(halves + hosts, listOf(root)).isEmpty())
            assertEquals(listOf(halves.first()), checkComplement(listOf(root), listOf(halves.last())))
            assertEquals(listOf(halves.last()), checkComplement(listOf(root), listOf(halves.first())))
        }
    }
    @Test fun complementPreservesOrderDuplicatesAndHostBitsLikeSequentialSubtraction() {
        val raw = Prefix(BigInteger.valueOf(17), 24, 32)
        val includes = listOf(Prefix.parse("::/0"), raw, Prefix.parse("0.0.0.0/25"),
            raw, raw.copy(address = BigInteger.ZERO), Prefix.parse("0.0.0.0/0"))
        val excludes = listOf(Prefix.parse("0.0.0.7/32"), Prefix.parse("ffff::1/128"),
            raw.copy(bits = 26), Prefix.parse("0.0.0.7/32"), Prefix.parse("0.0.0.128/25"))
        checkComplement(includes, emptyList())
        checkComplement(includes, listOf(Prefix.parse("::/0")))
        checkComplement(includes, excludes)
        checkComplement(includes, excludes.reversed())
        checkComplement(includes, excludes + Prefix.parse("0.0.0.0/0"))
    }
    @Test fun complementMatchesSequentialSubtractionForRandomNestedNetworks() {
        val random = Random(42)
        repeat(200) {
            val width = if (random.nextBoolean()) 32 else 128
            val base = BigInteger(width, random).shiftRight(16).shiftLeft(16)
            fun prefix() = Prefix(base.or(BigInteger(16, random)), width - random.nextInt(17), width)
            val includes = List(random.nextInt(5)) { prefix() } + Prefix(base, width - 16, width)
            val excludes = List(random.nextInt(20)) { prefix() }
            checkComplement(includes, excludes)
        }
    }
    @Test fun largeComplementsMatchSequentialSubtractionInOrder() {
        val random = Random(81)
        fun route(i: Int, bits: Int): Prefix {
            val width = if (i % 2 == 0) 32 else 128
            // Both families share high bits. Leave host bits set even on the shortest routes.
            val address = BigInteger.valueOf((i / 2).toLong()).shiftLeft(width - 15)
            return Prefix(address.or(BigInteger(width - 15, random)), bits, width)
        }
        for (size in listOf(127, 128, 257)) {
            val includes = List(size) { route(it, 15 + random.nextInt(4)) }
            val excludes = List(size) { route(it + size / 2, 16 + random.nextInt(4)) }
            checkComplement(includes + includes.first(), excludes + excludes.last())
            checkComplement(includes, excludes + route(size / 2, 13))
        }
    }

    @Test fun mixedWidthsMatchSequentialSubtractionInOrder() {
        // The same high 16 bits in both families, with noncanonical host bits.
        val includes = List(128) { i ->
            val width = if (i % 2 == 0) 32 else 128
            Prefix(BigInteger.valueOf((0x2000 + i / 2).toLong()).shiftLeft(width - 16).setBit(0), 17, width)
        }
        val holes = includes.map { it.copy(bits = 19) }
        val nested = holes.first().copy(bits = 18)
        val broad = Prefix.parse("32.0.0.0/8")
        val mixed = includes + includes.first() + Prefix.parse("2000::/15")
        checkComplement(mixed + broad, holes + nested + holes.first())
        checkComplement(mixed, holes + nested + broad)
        checkComplement(mixed, listOf(Prefix.parse("::/0")) + holes)
        checkComplement(mixed, holes + broad + Prefix.parse("::/0"))
    }

    @Test fun indexedExclusionsMatchSequentialSubtractionAtNetworkBoundaries() {
        val random = Random(709)
        for (width in listOf(32, 128)) {
            fun prefix(start: Long, hostBits: Int = 0) =
                Prefix(BigInteger.valueOf(start), width - hostBits, width)
            // The raw addresses 63 and 33 both start at 32. The wider rule must
            // hide all nested starts, including the apparent predecessor at 48.
            val broad = prefix(63, 5)
            val holes = listOf(prefix(33, 3), prefix(48), broad, broad, prefix(96), prefix(127))
            val boundaries = listOf(prefix(31), prefix(32), prefix(63), prefix(64),
                prefix(96, 5), prefix(127, 5), prefix(128), prefix(0, width))
            val includes = boundaries + boundaries.first() + List(128 - boundaries.size) { prefix(256L + it) }
            val other = Prefix(BigInteger.ZERO, 0, if (width == 32) 128 else 32)
            val excludes = holes + List(128 - holes.size) { other }
            checkComplement(includes.shuffled(random), excludes.shuffled(random))
            checkComplement(includes, listOf(other, prefix(0, width)) + excludes)
        }
    }

    @Test fun mixedWidthsRespectLastExclusionAtIndexLimits() {
        val broad = Prefix.parse("10.0.0.0/8")
        val unrelated = Prefix.parse("2001:db8::1/128")
        val last = Prefix.parse("192.168.1.1/32")
        // Consume most routes immediately so the sequential oracle stays cheap.
        for (count in listOf(127, 128, 129)) {
            val includes = List(count - 2) { Prefix.parse("10.0.0.$it/32") } + last + Prefix.parse("192.168.1.2/32")
            for (size in listOf(127, 128, 129, 16_383, 16_384, 16_385)) {
                val excludes = listOf(broad) + List(size - 2) { unrelated } + last
                checkComplement(includes + last, excludes)
            }
        }
        val includes = List(128) { Prefix.parse("192.168.0.$it/32") }
        val cover = Prefix.parse("192.0.0.0/8")
        assertTrue(checkComplement(includes, List(128) { unrelated } + cover).isEmpty())
        assertTrue(checkComplement(includes, listOf(cover) + List(128) { unrelated }).isEmpty())
    }

    @Test fun clusteredHostsStillCheckEachExclusion() {
        val includes = List(128) { Prefix.parse("10.0.0.$it/32") }
        val first = Prefix.parse("10.0.0.128/25")
        val excludes = List(127) { first } + Prefix.parse("10.0.0.127/32")
        checkComplement(includes + Prefix.parse("10.0.0.0/24"), excludes)
    }

    @Test fun redundantExclusionsPreserveLaterFamiliesAndOverlappingIncludes() {
        val includes = listOf("10.0.0.0/24", "10.0.0.128/25", "fd00::/124", "10.0.0.0/25").map(Prefix::parse)
        val hosts = listOf("10.0.0.200/32", "fd00::f/128", "10.0.0.65/32").map(Prefix::parse)
        val repeated = List(4096) { hosts[it % hosts.size] }
        val covering = listOf("10.0.0.64/26", "fd00::8/125", "10.0.0.128/25").map(Prefix::parse)

        // The final /25 removes the second include after its scratch list has filled.
        // The first and last includes independently contribute the same surviving /26.
        val expected = listOf("10.0.0.0/26", "fd00::/125", "10.0.0.0/26").map(Prefix::parse)
        assertEquals(expected, Prefix.complement(includes, repeated + covering))
        assertEquals(expected, Prefix.complement(includes, covering + repeated))
    }

    @Test fun complementMatchesSequentialSubtractionForScatteredExclusions() {
        val excludes = List(128) { Prefix.parse("10.${it * 71 % 256}.0.0/24") }
        checkComplement(listOf(Prefix.parse("0.0.0.0/0")), excludes)
    }
    @Test fun ipv6ComplementAlsoWorks() {
        val result = Prefix.complement(listOf(Prefix.parse("::/0")), listOf(Prefix.parse("2001:db8::/32")))
        assertEquals(32, result.size)
        assertTrue(result.none { it.contains(Prefix.parse("2001:db8::1/128")) })
        assertTrue(result.any { it.contains(Prefix.parse("fd00:ca::1/128")) })
    }
    @Test fun sanHostnameRules() {
        assertTrue(Hostnames.matches("VPN.Shanghai.NYU.EDU", "vpn.shanghai.nyu.edu"))
        assertTrue(Hostnames.matches("vpn.shanghai.nyu.edu", "*.shanghai.nyu.edu"))
        listOf(
            "shanghai.nyu.edu" to "*.shanghai.nyu.edu",
            "a.vpn.shanghai.nyu.edu" to "*.shanghai.nyu.edu",
            "vpn.shanghai.nyu.edu" to "v*.shanghai.nyu.edu",
            "vpn.nyu.edu.attacker.org" to "*.nyu.edu",
            "127.0.0.1" to "127.0.0.1",
            "::1" to "::1",
            "a..nyu.edu" to "*.nyu.edu",
            "nyu.edu" to "*.edu",
            "vpn.nyu.edu." to "vpn.nyu.edu",
            "vpn.nyu.edu" to "*.*.edu"
        ).forEach { (host, san) -> assertFalse("$host $san", Hostnames.matches(host, san)) }
    }
    @Test fun backoffCapsAndResetsOnlyAfterQuietTime() {
        val b = RejoinBackoff()
        val actual = (0..7).map { b.next(it * 10_000L) }
        assertEquals(listOf(0L, 5000L, 10000L, 20000L, 40000L, 60000L, 60000L, 60000L), actual)
        assertEquals(60000L, b.next(190_000))
        assertEquals(0L, b.next(310_001))
        b.reset()
        assertEquals(0L, b.next(310_002))
    }
    @Test fun automaticStartsNeverLoginAndDisconnectWins() {
        for (manual in listOf(false, true)) for (saved in listOf(false, true)) for (disconnected in listOf(false, true)) {
            val refusal = StartRule.refusal(manual, saved, disconnected)
            if (!manual && (!saved || disconnected)) assertNotNull(refusal)
            if (manual && !disconnected) assertNull(refusal)
            assertEquals(manual && !disconnected, StartRule.mayLogin(manual, disconnected))
        }
    }
    private val cfg = TunnelConfig("10.0.0.1", "255.255.255.0", "", listOf("10.0.0.2"),
        "nyu.edu", "192.0.2.1", emptyList(), emptyList(), emptyList(), 1400)
    @Test fun everyBuilderInputNeedsANewInterface() {
        assertTrue(cfg.needsNewInterface(null))
        assertFalse(cfg.needsNewInterface(cfg.copy()))
        listOf(cfg.copy(address = "10.0.0.3"), cfg.copy(mask = "255.255.0.0"),
            cfg.copy(address6 = "fd00::1/128"), cfg.copy(dns = listOf("10.0.0.3")),
            cfg.copy(dns = listOf("10.0.0.2", "10.0.0.4")), cfg.copy(domain = "shanghai.nyu.edu"),
            cfg.copy(includes = listOf("10.0.0.0/8")), cfg.copy(excludes = listOf("192.168.0.0/16")),
            cfg.copy(mtu = 1280)).forEach {
            assertTrue(it.toString(), it.needsNewInterface(cfg))
        }
    }
    @Test fun aReconnectThatChangesNothingTheInterfaceUsesKeepsIt() {
        val routes = cfg.copy(includes = listOf("10.0.0.0/8", "172.16.0.0/12"), excludes = listOf("10.1.0.0/16", "10.2.0.0/16"))
        listOf(
            cfg.copy(mtu = 1406), // larger MTU still fits
            cfg.copy(gateway = "192.0.2.2"), // not a Builder input
            cfg.copy(splitDns = listOf("nyu.edu")), // not a Builder input
            cfg.copy(domain = "  nyu.edu "), // same search domains
        ).forEach { assertFalse(it.toString(), it.needsNewInterface(cfg)) }
        val reordered = routes.copy(includes = routes.includes.reversed(), excludes = routes.excludes.reversed())
        assertFalse(reordered.needsNewInterface(routes))
        // DNS order is priority.
        val two = cfg.copy(dns = listOf("10.0.0.2", "10.0.0.3"))
        assertTrue(two.copy(dns = two.dns.reversed()).needsNewInterface(two))
        // An interface that set no MTU got Android's 1500.
        assertFalse(cfg.copy(mtu = 1500).needsNewInterface(cfg.copy(mtu = 0)))
        assertTrue(cfg.copy(mtu = 1406).needsNewInterface(cfg.copy(mtu = 0)))
    }
    @Test fun changesNameFieldsButNotTheirValues() {
        assertEquals(emptyList<String>(), cfg.changes(cfg.copy()))
        val next = cfg.copy(address = "10.9.9.9", gateway = "192.0.2.77", mtu = 1406,
            dns = listOf("10.0.0.2", "10.0.0.8"), includes = listOf("10.0.0.0/8"))
        val changes = next.changes(cfg)
        assertEquals(listOf("address changed", "DNS servers changed (1 → 2)", "server address changed",
            "split-include routes changed (0 → 1)", "MTU 1400 → 1406"), changes)
        val text = changes.joinToString()
        listOf("10.9.9.9", "192.0.2.77", "10.0.0.8", "10.0.0.0").forEach { assertFalse(it, text.contains(it)) }
        val two = cfg.copy(dns = listOf("10.0.0.2", "10.0.0.3"))
        assertEquals(listOf("DNS servers reordered"), two.copy(dns = two.dns.reversed()).changes(two))
    }
    @Test fun aSettingsChangeSwitchesInterfacesWithoutEndingTheRun() {
        val closed = mutableListOf<String>()
        val tuns = TunHandoff<String> { closed += it }
        tuns.install("a") // first login
        assertEquals("a", tuns.current())
        assertNull(tuns.take()) // nothing offered: OpenConnect keeps its fd
        tuns.offer("b") // reconnect brought new settings: b is established, a still in use
        assertEquals(emptyList<String>(), closed)
        assertEquals("b", tuns.take()) // OpenConnect's thread switches
        assertEquals(emptyList<String>(), closed) // a stays open until the switch is reported
        tuns.switched()
        assertEquals(listOf("a"), closed)
        assertEquals("b", tuns.current())
        tuns.switched()
        assertEquals(listOf("a"), closed)
    }
    @Test fun aSecondChangeBeforeTheSwitchReplacesTheFirst() {
        val closed = mutableListOf<String>()
        val tuns = TunHandoff<String> { closed += it }
        tuns.install("a")
        tuns.offer("b")
        tuns.offer("c") // b was never handed to OpenConnect
        assertEquals(listOf("b"), closed)
        assertEquals("c", tuns.take())
        assertNull(tuns.take()) // the second SWITCH_TUN finds nothing
        tuns.switched()
        assertEquals(listOf("b", "a"), closed)
    }
    @Test fun aSwitchBringsTheVpnUpOnlyIfNoNewerReconnectStarted() {
        val tuns = TunHandoff<String> { }
        tuns.install("a")
        tuns.offer("b") // RECONNECTED with new settings
        assertTrue(tuns.awaitPending()) // so the service doesn't say Connected yet
        assertEquals("b", tuns.take())
        assertTrue(tuns.switched()) // SWITCHED: Connected
        tuns.offer("c")
        tuns.reconnecting() // the next reconnect started before OpenConnect read SWITCH_TUN
        assertEquals("c", tuns.take()) // read during that reconnect
        assertFalse(tuns.switched()) // still Reconnecting…; the watchdog keeps going
        assertFalse(tuns.awaitPending()) // its RECONNECTED, nothing left to take: Connected
    }
    @Test fun aReconnectThatOvertakesAnOfferWaitsForIt() {
        val tuns = TunHandoff<String> { }
        tuns.install("a")
        tuns.offer("b")
        tuns.reconnecting() // a newer reconnect before the switch
        assertTrue(tuns.awaitPending()) // its RECONNECTED needs no new interface, but b isn't taken yet
        tuns.take()
        assertTrue(tuns.switched())
    }
    @Test fun stoppingWhileASwitchIsOfferedClosesItAndALateSwitchChangesNothing() {
        val closed = mutableListOf<String>()
        val tuns = TunHandoff<String> { closed += it }
        tuns.install("a")
        tuns.offer("b")
        tuns.closeAll() // Disconnect before OpenConnect took b
        assertEquals(listOf("a", "b"), closed)
        assertNull(tuns.take())
        assertFalse(tuns.switched())
        // A SWITCHED from a run that already ended, after the rejoin installed c:
        tuns.install("c")
        tuns.offer("d"); tuns.take()
        tuns.install("e") // that run ended; the rejoin built e
        closed.clear()
        assertFalse(tuns.switched()) // the stale report neither says Connected...
        assertEquals(emptyList<String>(), closed) // ...nor closes anything in use
        assertEquals("e", tuns.current())
    }
    @Test fun anAutomaticStartWhoseSessionWasRefusedSaysSo() {
        // 0.1.3's saved session after updating: refused, and an automatic start can't log in.
        assertTrue(StartRule.noticeEnded(refused = true, mayLogin = StartRule.mayLogin(manual = false, disconnected = false)))
        // Tapping Connect logs in instead, so no notice.
        assertFalse(StartRule.noticeEnded(refused = true, mayLogin = StartRule.mayLogin(manual = true, disconnected = false)))
        // No saved session to refuse: onStartCommand's refusal counting handles that.
        assertFalse(StartRule.noticeEnded(refused = false, mayLogin = false))
    }
    @Test fun aRunThatEndsBeforeSwitchingLeavesTheNewestInterface() {
        val closed = mutableListOf<String>()
        val tuns = TunHandoff<String> { closed += it }
        tuns.install("a")
        tuns.offer("b") // Android already routes through b
        assertEquals("b", tuns.idle()) // the rejoin runs on b, not on a's dead interface
        assertEquals(listOf("a"), closed)
        tuns.install("c") // the rejoin needed yet another interface
        assertEquals(listOf("a", "b"), closed)
        tuns.offer("d"); tuns.take(); tuns.offer("e")
        tuns.closeAll() // stop: everything goes, including what was retired but not reported
        assertEquals(setOf("a", "b", "c", "d", "e"), closed.toSet())
        assertNull(tuns.current())
    }
    @Test fun logDropsCountdownsAndEmptyLines() {
        assertNull(LogLines.filter("sleep 5s"))
        assertNull(LogLines.filter(" \n"))
        assertEquals("Reconnecting", LogLines.filter("Reconnecting\r\n"))
        assertEquals("Server limit Idle-Timeout: 300", LogLines.filter("Server limit Idle-Timeout: 300"))
    }

    @Test fun runStampTellsARestartOrUpdateFromACrash() {
        val now = RunStamp.of(12, 1000L)
        assertEquals(RunStamp.Cause.Reboot, RunStamp.cause(RunStamp.of(11, 1000L), now))
        assertEquals(RunStamp.Cause.Update, RunStamp.cause(RunStamp.of(12, 999L), now))
        assertEquals(RunStamp.Cause.Unexpected, RunStamp.cause(now, now))
        // A marker from a build before stamps existed: can't tell, so no "quit unexpectedly".
        assertEquals(RunStamp.Cause.Reboot, RunStamp.cause("", now))
    }

    @Test fun sessionSpanKeepsTheHourUnderADay() {
        assertEquals("0:00:00", SessionClock.span(0))
        assertEquals("0:14:07", SessionClock.span((14 * 60 + 7) * 1000L))
        assertEquals("2:14:07", SessionClock.span((2 * 3600 + 14 * 60 + 7) * 1000L))
        assertEquals("23:59:59", SessionClock.span(86_399_999))
        assertEquals("0:00:00", SessionClock.span(-5_000))
    }
    @Test fun sessionSpanIsInDaysFromADayOnLeavingOutZeroParts() {
        assertEquals("1d", SessionClock.span(86_400_000))
        assertEquals("1d 4h", SessionClock.span((86_400 + 4 * 3600) * 1000L))
        assertEquals("1d 14m", SessionClock.span((86_400 + 14 * 60) * 1000L))
        assertEquals("2d 23h 13m", SessionClock.span((2 * 86_400 + 23 * 3600 + 13 * 60 + 59) * 1000L))
    }
    @Test fun sessionSpokenSaysSecondsOnlyUnderAMinute() {
        assertEquals("42 seconds", SessionClock.spoken(42_000))
        assertEquals("2 hours, 14 minutes", SessionClock.spoken((2 * 3600 + 14 * 60 + 7) * 1000L))
        assertEquals("1 day, 1 minute", SessionClock.spoken((86_400 + 60) * 1000L))
    }
    @Test fun sessionEndsAtTheLimitThenCountsDownInTheLastHour() {
        val login = 1_800_000_000_000L
        val end = login + SessionClock.LIMIT_MS
        assertEquals(SessionClock.End.At(end), SessionClock.end(login, login))
        assertEquals(SessionClock.End.At(end), SessionClock.end(login, end - 3_600_000))
        assertEquals(SessionClock.End.InMinutes(59), SessionClock.end(login, end - 3_599_000))
        assertEquals(SessionClock.End.InMinutes(47), SessionClock.end(login, end - 47 * 60_000 - 30_000))
        assertEquals(SessionClock.End.InMinutes(1), SessionClock.end(login, end - 60_000))
        assertEquals(SessionClock.End.Soon, SessionClock.end(login, end - 59_000))
        assertEquals(SessionClock.End.Soon, SessionClock.end(login, end + 600_000))
    }
}
