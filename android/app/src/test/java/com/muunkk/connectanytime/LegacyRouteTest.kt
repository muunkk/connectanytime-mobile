package com.muunkk.connectanytime

import android.app.Application
import android.net.RouteInfo
import android.net.VpnService
import java.math.BigInteger
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class, shadows = [LegacyRouteTest.RouteStub::class])
class LegacyRouteTest {
    // SDK 29 constructs RouteInfo with Android-only Inet4Address.ANY after validating
    // the route. Stub storage only and keep VpnService.Builder.addRoute real.
    @Implements(value = RouteInfo::class, callThroughByDefault = false)
    class RouteStub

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
            val address = InetAddress.getByName(route.text.substringBefore("/"))
            assertEquals(route.width, address.address.size * 8)
            assertEquals(route.address, BigInteger(1, address.address))
            builder.addRoute(address, route.bits)
        }
    }
}
