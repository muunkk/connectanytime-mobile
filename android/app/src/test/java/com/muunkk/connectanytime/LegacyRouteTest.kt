package com.muunkk.connectanytime

import android.app.Application
import android.net.VpnService
import java.math.BigInteger
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// API 32 is the last release using complement and runs RouteInfo without a test stub.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class LegacyRouteTest {
    // Match the legacy service until #41 lands. Kotlin prefers the production
    // Prefix.inetAddress member over this fallback when both are present.
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    private val Prefix.inetAddress: InetAddress
        get() = InetAddress.getByName(text.substringBefore("/"))

    @Test fun builderAcceptsOppositeHalvesForSharedIpv4AndIpv6Keys() {
        // Reach the split-route index threshold with 64 pairs sharing their first 16 bits.
        val includes = mutableListOf<Prefix>()
        val excludes = mutableListOf<Prefix>()
        val expected = mutableListOf<Prefix>()
        repeat(64) { i ->
            val v6 = (0x2000 + i).toString(16)
            includes += Prefix.parse("32.$i.0.0/16")
            includes += Prefix.parse("$v6::/16")
            excludes += Prefix.parse("32.$i.0.0/17")
            excludes += Prefix.parse("$v6:8000::/17")
            expected += Prefix.parse("32.$i.128.0/17")
            expected += Prefix.parse("$v6::/17")
        }
        val routes = Prefix.complement(includes, excludes)
        assertEquals(expected, routes)
        val builder = VpnService().Builder()
        routes.forEach { builder.addRoute(it.inetAddress, it.bits) }
    }

    @Test fun builderAcceptsLegacyRoutesAfterAddressConversion() {
        val builder = VpnService().Builder()
        // Guard against a no-op Builder silently accepting every route.
        assertThrows(IllegalArgumentException::class.java) {
            builder.addRoute(InetAddress.getByName("10.0.0.1"), 24)
        }

        val includes = listOf(Prefix.parse("0.0.0.0/0"), Prefix.parse("fd00::/8"))
        val excludes = List(512) { Prefix.parse("10.${it * 71 % 256}.${it / 256 * 128}.0/24") } +
            Prefix.parse("fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff/128")
        val routes = Prefix.complement(includes, excludes)
        assertEquals(3592, routes.count { it.width == 32 })
        assertEquals(120, routes.count { it.width == 128 })
        for (route in routes) {
            val address = route.inetAddress
            assertEquals(route.width, address.address.size * 8)
            assertEquals(route.address, BigInteger(1, address.address))
            builder.addRoute(address, route.bits)
        }
    }
}
