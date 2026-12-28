package com.muunkk.connectanytime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityRowsTest {
    private val old = "11-11 23:59:00 Old"
    private val new = "11-12 08:00:00 New"

    @Test fun rollingWindowReusesRowsAndRegroupsUnstampedLinesWithoutChangingPriorGroups() {
        val first = ActivityRows(listOf("evicted", old, "no stamp"))
        val next = ActivityRows(listOf(old, "no stamp", new), first)
        assertEquals(listOf("11-12", "11-11"), next.groups.map { it.first })
        assertEquals(listOf("New", "no stamp"), next.groups.first().second.map { it.text })
        assertSame(first.groups.first().second.single(), next.groups.first().second.last())
        assertSame(first.groups.last().second.first(), next.groups.last().second.single())
        assertEquals(listOf(null, "11-11"), first.groups.map { it.first })
        assertEquals("evicted", first.groups.last().second.last().text)
    }

    @Test fun repeatedRowsDoNotCauseFalseMatchesAfterEviction() {
        val first = ActivityRows(listOf(old, "lost", old, "kept"))
        val lines = listOf(old, "kept", new, new)
        val next = ActivityRows(lines, first)
        assertEquals(ActivityRows(lines).groups, next.groups)
        assertEquals(listOf("New", "New", "kept", "Old"), next.groups.flatMap { it.second }.map { it.text })
    }

    @Test fun clearDropsPreviousRowsAndAppendingStartsFresh() {
        val first = ActivityRows(listOf(old))
        val cleared = ActivityRows(emptyList(), first)
        assertTrue(cleared.groups.isEmpty())
        val next = ActivityRows(listOf(new), cleared)
        val appended = ActivityRows(listOf(new, "tail"), next)
        assertEquals(ActivityRows(listOf(new, "tail")).groups, appended.groups)
        assertSame(next.groups.single().second.single(), appended.groups.last().second.single())
    }
}
