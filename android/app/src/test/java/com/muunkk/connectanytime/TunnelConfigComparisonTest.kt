package com.muunkk.connectanytime

import org.junit.Assert.*
import org.junit.Test

class TunnelConfigComparisonTest {
    private val installed = TunnelConfig.from(arrayOf(
        "10.0.0.2", "255.255.255.0", "", "10.0.0.1", "", "", "one.test two.test", "",
        "10.0.0.0/8\n192.168.0.0/16", "10.1.0.0/16\n10.2.0.0/16", "", "1370"
    ))

    @Test fun reorderedAndDuplicateRoutesKeepInterfaceAndLogReordering() {
        val next = installed.copy(
            includes = installed.includes.reversed(),
            excludes = installed.excludes + installed.excludes.first()
        )
        assertFalse(next.needsNewInterface(installed))
        assertEquals(listOf("split-include routes reordered", "split-exclude routes reordered"),
            next.changes(installed))
    }

    @Test fun replacingRouteWithDuplicateStillChangesMembership() {
        val next = installed.copy(excludes = List(2) { installed.excludes.first() })
        assertTrue(next.needsNewInterface(installed))
        assertEquals(listOf("split-exclude routes changed"), next.changes(installed))
    }

    @Test fun searchDomainWhitespaceIsIgnoredButPriorityMatters() {
        val spaced = installed.copy(domain = "  one.test\t  two.test\n")
        assertFalse(spaced.needsNewInterface(installed))
        assertTrue(spaced.changes(installed).isEmpty())

        val reversed = installed.copy(domain = "two.test one.test")
        assertTrue(reversed.needsNewInterface(installed))
        assertEquals(listOf("search domains reordered"), reversed.changes(installed))
    }
}
