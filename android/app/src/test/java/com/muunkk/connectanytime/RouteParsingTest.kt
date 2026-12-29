package com.muunkk.connectanytime

import android.app.Application
import android.net.IpPrefix
import android.net.VpnService
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 35], application = Application::class)
class RouteParsingTest {
    private val cidr = "10.0.0.0/24"
    private val dotted = "10.0.0.7/255.255.255.0"
    private val v6 = "2001:db8::/64"

    @Test fun keepsFirstOccurrenceOfEachRawString() {
        val unique = listOf(cidr, v6, dotted, " $cidr ")
        assertEquals(unique.map(Prefix::parse), parseRoutes(unique + unique.reversed()))
        assertEquals(emptyList<Prefix>(), parseRoutes(emptyList()))
        assertThrows(IllegalArgumentException::class.java) {
            parseRoutes(listOf(cidr, cidr, "10.0.0.0/255.0.255.0", v6))
        }
    }

    @Test fun retainsDistinctRoutesWithEqualStringHashes() {
        val a = "2001:db8::Aa/128"
        val b = "2001:db8::BB/128"
        assertEquals(a.hashCode(), b.hashCode())
        val unique = listOf(a, b) + List(1024) { "10.${it / 256}.${it % 256}.0/24" }
        assertEquals(unique.map(Prefix::parse), parseRoutes(unique))
        assertEquals(unique.map(Prefix::parse), parseRoutes(unique + unique.reversed()))
        assertEquals(unique.map(Prefix::parse), parseRoutes(unique + unique.first()))
    }

    @Test @Config(sdk = [29, 32])
    fun legacyComplementReceivesAllEntries() {
        val raw = listOf(v6, cidr, v6, dotted, cidr)
        assertEquals(raw.map(Prefix::parse), parseRoutes(raw))
    }

    @Test fun builderPreservesRouteOrderAndExclusionOverrides() {
        val routes = VpnService.Builder::class.java.getDeclaredField("mRoutes").apply { isAccessible = true }
        fun build(includes: List<String>, excludes: List<String>, parse: (List<String>) -> List<Prefix>): List<*> {
            val builder = VpnService().Builder()
            fun Prefix.host() = InetAddress.getByName(text.substringBefore("/"))
            parse(includes.ifEmpty { listOf("0.0.0.0/0") }).forEach { builder.addRoute(it.host(), it.bits) }
            parse(excludes).forEach { builder.excludeRoute(IpPrefix(it.host(), it.bits)) }
            if (includes.isEmpty()) builder.addRoute(InetAddress.getByName("::"), 0)
            return routes.get(builder) as List<*>
        }
        fun check(includes: List<String>, excludes: List<String>, count: Int) {
            val baseline = build(includes, excludes) { it.map(Prefix::parse) }
            assertEquals(count, baseline.size)
            assertEquals(baseline, build(includes, excludes, ::parseRoutes))
        }
        check(emptyList(), emptyList(), 2)
        check(emptyList(), listOf(v6, "::/0", v6, "::/0"), 3)
        check(listOf(cidr, v6, dotted, cidr, "10.0.0.0/8", v6),
            listOf(dotted, "10.0.0.0/25", v6, cidr, dotted, v6), 4)
    }
}
