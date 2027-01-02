package com.muunkk.connectanytime

import android.app.Application
import android.net.VpnService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RouteCancellationTest {
    private val includes = List(130) { Prefix.parse("10.0.$it.0/24") }
    private val excludes = List(130) { Prefix.parse("10.0.$it.128/25") }

    // Inspect the real Builder without establishing a VPN.
    private fun routes(builder: VpnService.Builder) =
        builder.javaClass.getDeclaredField("mRoutes").apply { isAccessible = true }.get(builder) as List<*>

    private fun cancelAfter(count: Int) {
        val builder = VpnService().Builder()
        val stopped = IllegalStateException("stopped")
        val thrown = assertThrows(IllegalStateException::class.java) {
            builder.addSplitRoutes(includes, excludes) {
                if (routes(builder).size >= count) throw stopped
            }
        }
        assertSame(stopped, thrown)
        assertEquals(count, routes(builder).size)
    }

    @Test fun stopDuringIncludes() = cancelAfter(64)

    @Test fun stopBeforeFirstExclusion() = cancelAfter(includes.size)

    @Test fun stopDuringExclusions() = cancelAfter(includes.size + 64)

    @Test fun uninterruptedBuildPreservesRouteOrderAndExclusions() {
        val expected = VpnService().Builder()
        includes.forEach { expected.addRoute(it.inetAddress, it.bits) }
        excludes.forEach { expected.excludeRoute(android.net.IpPrefix(it.inetAddress, it.bits)) }
        val actual = VpnService().Builder()
        actual.addSplitRoutes(includes, excludes) {}
        assertEquals(routes(expected), routes(actual))
    }
}
