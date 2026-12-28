package com.muunkk.connectanytime

import org.junit.Assert.assertEquals
import org.junit.Test

class ActivityKeysTest {
    @Test fun evictionDistinguishesEqualOccurrencesAndSkippedSnapshots() {
        fun duplicate() = "01-01 00:00:00 Duplicate".toCharArray().concatToString()
        val retained = duplicate()
        val before = ActivityKeys(listOf(duplicate(), duplicate(), retained))
        val after = ActivityKeys(listOf(retained, duplicate(), duplicate()), before)
        assertEquals(before.first + 2, after.first)
        val replaced = ActivityKeys(listOf(duplicate()), after)
        assertEquals(after.first + 3, replaced.first)
    }
}
