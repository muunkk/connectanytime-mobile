package com.muunkk.connectanytime

import org.junit.Assert.assertEquals
import org.junit.Test

class LogLineTest {
    private val prefix = "12-31 23:59:59 "
    private val stamp = Regex("""^(\d\d-\d\d) (\d\d:\d\d:\d\d) (.*)$""")

    private fun checkLine(raw: String) {
        val expected = stamp.find(raw)?.destructured?.let { (day, time, text) -> LogLine(day, time, text) }
            ?: LogLine(null, null, raw)
        assertEquals(raw, expected, ActivityRows(listOf(raw)).groups.single().second.single())
    }

    @Test fun stampShapeMatchesOriginalParser() {
        checkLine(prefix)
        checkLine("99-99 99:99:99   Connected 📶  ")
        for (i in prefix.indices) {
            checkLine(prefix.take(i))
            for (c in listOf('x', '0', '９', '٣', '\t')) {
                checkLine(prefix.replaceRange(i, i + 1, c.toString()) + "event")
            }
        }
    }

    @Test fun embeddedAndFinalLineBreaksMatchOriginalParser() {
        for (end in listOf("\n", "\r", "\r\n", "\u000B", "\u000C", "\u0085", "\u2028", "\u2029")) {
            checkLine(prefix + "event" + end)
            checkLine(prefix + "event" + end + "more")
        }
    }
}
