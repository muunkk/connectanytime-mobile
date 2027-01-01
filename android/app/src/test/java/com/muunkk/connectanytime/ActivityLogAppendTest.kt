package com.muunkk.connectanytime

import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.random.Random

/** New lines are appended to activity.txt. Whatever happens to the file, the history must read as it did when
 *  every save replaced it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35])
class ActivityLogAppendTest {
    private val app get() = ApplicationProvider.getApplicationContext<ConnectApp>()
    private val file get() = File(app.filesDir, "activity.txt")
    private val temp get() = File(app.filesDir, "activity.tmp")
    private val opened = mutableListOf<ActivityLog>()
    private val pool = Executors.newCachedThreadPool()
    private var appends = 0
    /** Null writes everything; otherwise an append stops after this many bytes and throws. */
    private var appendLimit: Int? = null

    @After fun cleanUp() {
        opened.toList().forEach(::kill)
        pool.shutdownNow()
        temp.deleteRecursively()
        file.delete()
    }

    private fun kill(log: ActivityLog) {
        (ActivityLog::class.java.getDeclaredField("writes").apply { isAccessible = true }.get(log) as ExecutorService).shutdownNow()
        opened.remove(log)
    }

    private fun open(limit: Long = LOG_FILE_BYTES) = ActivityLog(app, limit, append = { file, bytes ->
        appends++
        val limit = appendLimit
        appendLog(file, if (limit == null) bytes else bytes.copyOf(minOf(limit, bytes.size)))
        if (limit != null) throw IOException("No space left on device")
    }).also(opened::add)

    private fun reopen(): List<String> = open().also(::kill).state.value

    /** How every version so far reads the file. */
    private fun oldReader() = if (file.exists()) file.readLines().takeLast(1500) else emptyList()
    private fun List<String>.text() = map { it.drop(15) } // without "MM-dd HH:mm:ss "
    /** Half of a surrogate pair is written as "?". */
    private fun List<String>.asWritten() = map { it.replace(Regex("\uD83C$"), "?") }
    private fun history(count: Int) = (0 until count).map { "12-28 00:00:00 old $it" }
    private fun ActivityLog.save(vararg messages: String) { messages.forEach(::add); flush() }

    @Test fun savesAppendOnlyTheNewLinesAndOlderVersionsReadTheFile() {
        file.writeText(history(1500).joinToString("\n")) // as older versions wrote it
        val log = open()
        assertEquals(history(1500), log.state.value)
        log.save("first") // replaces the older format once
        assertEquals(0, appends)
        val before = file.readBytes()
        log.save("é 日本語 🎉", "two\r\nlines\n\nand a gap")
        assertEquals(1, appends)
        val after = file.readBytes()
        assertTrue(before.contentEquals(after.copyOf(before.size)))
        assertEquals(listOf("é 日本語 🎉", "two", "lines", "", "and a gap"), String(after, before.size, after.size - before.size).lines().dropLast(1).text())
        assertEquals(log.state.value, oldReader())
        assertEquals(log.state.value, reopen())
        val again = open()
        again.save("after reopening")
        assertEquals(2, appends)
        assertEquals(again.state.value, oldReader())
        // An older version saves in its own format, which has no line ending at the end.
        file.writeText((oldReader() + "12-29 00:00:00 downgraded").takeLast(1500).joinToString("\n"))
        assertEquals("downgraded", reopen().text().last())
    }

    @Test fun anAppendCutAtAnyByteLosesOnlyItsUnfinishedLines() {
        val log = open()
        log.save("kept é", "kept too")
        val before = file.readBytes()
        val old = log.state.value
        log.save("one é", "日本\r\n🎉 four", "five")
        assertEquals(1, appends)
        val after = file.readBytes()
        val new = log.state.value.drop(old.size)
        for (length in before.size..after.size) {
            file.writeBytes(after.copyOf(length))
            var end = before.size
            val whole = new.takeWhile { end += it.toByteArray().size + 2; end <= length }
            val next = open()
            assertEquals("cut at $length", old + whole, next.state.value)
            next.save("next")
            assertEquals("cut at $length", (old + whole).text() + "next", oldReader().text())
            assertEquals("cut at $length", next.state.value, reopen())
            kill(next)
        }
    }

    @Test fun aFailedAppendIsReplacedByAFullRewriteAtOnce() {
        val log = open()
        log.save("one")
        appendLimit = 20
        log.save("two é", "three")
        assertEquals(listOf("one", "two é", "three"), oldReader().text())
        // Neither write works: the next save rewrites everything rather than adding to a broken line.
        assertTrue(temp.mkdir())
        log.save("four")
        appendLimit = null
        assertTrue(temp.delete())
        val tried = appends
        log.save("five")
        assertEquals(tried, appends)
        assertEquals(listOf("one", "two é", "three", "four", "five"), oldReader().text())
        assertEquals(log.state.value, reopen())
    }

    @Test fun aMissingChangedOrEmptyFileIsRewritten() {
        file.writeText("")
        val log = open()
        assertTrue(log.state.value.isEmpty())
        log.save("one")
        for (damage in listOf<() -> Unit>({ assertTrue(file.delete()) }, { file.writeText("") }, { file.writeBytes(file.readBytes().dropLast(3).toByteArray()) }, { file.appendText("x") })) {
            damage()
            log.save("more")
            assertEquals(log.state.value, oldReader())
        }
        assertEquals(0, appends)
    }

    @Test fun theFileIsBounded() {
        val limit = 200_000L
        val log = open(limit)
        var rewrites = 0
        repeat(400) { i ->
            val before = file.length()
            log.save(*Array(20) { "line $i $it" })
            if (file.length() < before) {
                rewrites++
                assertEquals(1500, file.readLines().size)
            }
            assertTrue(file.length() <= limit)
            assertEquals(log.state.value, oldReader())
        }
        assertTrue("$rewrites", rewrites in 1..3)
        assertEquals(log.state.value, reopen())
        // More kept text than the limit: every save replaces the file, as before.
        log.save(*Array(1500) { "é".repeat(100) })
        val tried = appends
        log.save("last")
        assertEquals(tried, appends)
        assertEquals(1500, file.readLines().size)
    }

    @Test fun anyFileOpensAsItAlwaysDid() {
        for (seed in 1..150) {
            val random = Random(seed)
            val width = listOf(1, 80, 400, 20_000)[seed % 4]
            val lines = List(random.nextInt(if (width > 400) 40 else 4000)) { "é🎉x ".repeat(width / 4 + 1).take(random.nextInt(width + 1)) }
            // Every version's format, without the empty last line that a file can't tell from no line.
            val end = listOf("\n", "\r\n")[seed / 4 % 2]
            file.writeText(lines.joinToString(end) + if (end == "\r\n" && lines.isNotEmpty()) end else "")
            assertEquals("seed $seed", oldReader(), reopen())
        }
        // Lines that end exactly at and around where the reader's blocks meet.
        for (shift in -3..3) {
            file.writeText((0 until 40).joinToString("") { "y".repeat(if (it == 39) 1022 + shift else 1022) + "\r\n" })
            assertEquals("shift $shift", oldReader(), reopen())
        }
    }

    @Test fun reopeningAcrossBlocksPreservesRowsAndTheNextSave() {
        fun checkFile(contents: String, rows: List<String>, append: Boolean) {
            file.writeText(contents)
            val before = appends
            // Exactly enough space for the timestamp, "next" and CRLF.
            val log = open(file.length() + 21)
            assertEquals(rows.takeLast(1500), log.state.value)
            log.save("next")
            assertEquals(before + (if (append) 1 else 0), appends)
            val saved = (rows + log.state.value.last()).takeLast(1500)
            assertEquals(saved, reopen())
            val expected = if (append) contents + saved.last() + "\r\n" else saved.joinToString("\r\n", postfix = "\r\n")
            assertEquals(expected, file.readText())
            kill(log)
        }

        val prefix = history(1501) + listOf("", "東京", "")
        val complete = prefix.joinToString("\r\n", postfix = "\r\n")
        for (shift in -2..2) {
            val row = "🎉" + "x".repeat(65_536 - 4 + shift)
            checkFile(complete + row + "\r\n", prefix + row, append = true)
            checkFile(prefix.joinToString("\n") + "\n" + row, prefix + row, append = false)
            // The last LF can be the very first byte of a block, with its CR still unread.
            checkFile(complete + "x".repeat(16_382 + shift) + "\r", prefix, append = false)
        }
        checkFile("\r\n".repeat(16_385), List(1500) { "" }, append = true)
    }

    @Test fun clearWaitsForAnAppendAndNothingOldComesBack() = clearDuring(1)
    @Test fun clearWaitsForACompactionAndNothingOldComesBack() = clearDuring(1500)

    private fun clearDuring(lines: Int) {
        file.writeText(history(1500).joinToString("\r\n", postfix = "\r\n"))
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun block() { if (writing.count > 0) { writing.countDown(); assertTrue(release.await(10, SECONDS)) } }
        val log = ActivityLog(app, append = { file, bytes -> block(); appendLog(file, bytes) }, replace = { file, all -> block(); replaceLog(file, all) }).also(opened::add)
        repeat(lines + 1) { log.add("old") }
        val saving = pool.submit { log.flush() }
        assertTrue(writing.await(5, SECONDS))
        val clearing = pool.submit { log.clear() }
        while (log.state.value.isNotEmpty()) Thread.sleep(1)
        assertFalse(clearing.isDone)
        release.countDown()
        saving.get(5, SECONDS)
        clearing.get(5, SECONDS)
        assertEquals(0L, file.length())
        assertFalse(temp.exists())
        assertTrue(reopen().isEmpty())
        log.save("new")
        assertEquals(listOf("new"), reopen().text())
    }

    @Test fun clearRemovesTheHistoryEvenWhenTheFileCannotBeReplaced() {
        val log = open()
        log.save("old")
        assertTrue(temp.mkdir())
        log.clear()
        assertFalse(file.exists())
        assertTrue(reopen().isEmpty())
        // A replacement cut short by a kill leaves old lines in the temporary file.
        log.save("old")
        temp.writeText("12-28 00:00:00 old")
        log.clear()
        assertFalse(temp.exists())
        assertTrue(reopen().isEmpty())
    }

    /** ActivityLog as it was when every save replaced the file. */
    private class RewritingLog(private val file: File) {
        val lines = ArrayDeque(if (file.exists()) file.readLines().takeLast(1500) else emptyList())
        private var pending = false
        fun add(message: String) {
            LogLines.filter(message)?.lineSequence()?.forEach {
                lines.addLast("12-29 00:00:00 $it")
                while (lines.size > 1500) lines.removeFirst()
            } ?: return
            pending = true
        }
        fun flush(works: Boolean) {
            if (pending && works) file.writeText(lines.joinToString("\n"))
            pending = false
        }
        fun clear(works: Boolean) { lines.clear(); pending = true; flush(works) }
    }

    @Test fun randomUseReadsTheSameAsReplacingTheFileEveryTime() {
        val other = File(app.filesDir, "rewriting.txt")
        var partial = 0
        for (seed in 1..60) {
            val random = Random(seed)
            file.delete(); other.delete(); temp.deleteRecursively()
            if (random.nextBoolean()) history(random.nextInt(1, 1501)).joinToString("\n").let { file.writeText(it); other.writeText(it) }
            val limit = listOf(2_000L, 60_000L, LOG_FILE_BYTES)[seed % 3]
            var log = open(limit)
            var main = RewritingLog(other)
            // Main's file, plus lines whose save failed: some of those may have reached this file.
            var unsaved = listOf<String>()
            fun restart() {
                kill(log)
                log = open(limit)
                val saved = RewritingLog(other).lines.toList().text()
                val got = log.state.value.text()
                val extra = (0..unsaved.size).firstOrNull { got == (saved + unsaved.take(it)).takeLast(1500) }
                assertTrue("seed $seed: ${got.takeLast(5)} is not ${saved.takeLast(5)} and part of ${unsaved.takeLast(5)}", extra != null)
                if (extra!! > 0) partial++
                other.writeText(log.state.value.joinToString("\n"))
                main = RewritingLog(other)
                unsaved = emptyList()
            }
            fun broken(works: Boolean, action: () -> Unit) {
                // An append alone failing is recovered from; both failing is what a failed save was.
                appendLimit = if (!works || random.nextInt(5) == 0) random.nextInt(0, 200) else null
                if (!works) assertTrue(temp.exists() || temp.mkdir())
                action()
                temp.deleteRecursively()
                appendLimit = null
            }
            repeat(120) {
                when (random.nextInt(12)) {
                    in 0..4 -> repeat(if (random.nextInt(8) == 0) random.nextInt(2500) else random.nextInt(1, 12)) {
                        val message = when (random.nextInt(12)) {
                            0 -> "  "
                            1 -> "sleep 5"
                            2 -> "a\r\nb \n\nc\rd\r\n"
                            3 -> "é 日本語 🎉 \uD83C"
                            4 -> "x".repeat(random.nextInt(400))
                            else -> "message ${random.nextInt()}"
                        }
                        log.add(message); main.add(message)
                        LogLines.filter(message)?.let { unsaved = unsaved + it.lines().asWritten() }
                    }
                    in 5..8 -> {
                        val works = random.nextInt(4) > 0
                        broken(works) { log.flush() }
                        main.flush(works)
                        if (works && other.exists() && other.readLines().text() == main.lines.toList().text().asWritten()) unsaved = emptyList()
                    }
                    9 -> if (random.nextInt(3) == 0) {
                        val works = random.nextBoolean()
                        broken(works) { log.clear() }
                        main.clear(works)
                        other.writeText("") // Main's history came back if this save failed; it no longer does.
                        unsaved = emptyList()
                        assertEquals(0L, file.length())
                    }
                    10 -> restart()
                    11 -> { file.delete(); if (other.delete()) unsaved = main.lines.toList().text().asWritten() }
                }
                assertEquals("seed $seed", main.lines.toList().text(), log.state.value.text())
                assertTrue(file.length() <= LOG_FILE_BYTES)
            }
            log.add("end"); main.add("end")
            log.flush(); main.flush(true)
            assertEquals("seed $seed", other.readLines().text(), oldReader().text())
            restart()
            kill(log)
        }
        assertTrue(partial > 0)
        assertTrue(appends > 100)
        other.delete()
    }
}
