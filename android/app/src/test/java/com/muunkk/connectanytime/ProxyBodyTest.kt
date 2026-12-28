package com.muunkk.connectanytime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.SocketException
import org.junit.Assert.*
import org.junit.Test

class ProxyBodyTest {
    private val chunked = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Transfer-Encoding" to "chunked"))

    private class RecordingOutput : ByteArrayOutputStream() {
        val flushes = mutableListOf<Int>()
        override fun flush() { flushes += size() }
    }

    @Test fun absentAndZeroLengthsFlushOnceWithoutConsumingInput() {
        for (headers in listOf(emptyList(), listOf("Content-Length" to "0"))) {
            val input = "NEXT".byteInputStream()
            val out = RecordingOutput()
            ProxyProtocol.body(input, out, ProxyProtocol.Head("GET / HTTP/1.1", headers))
            assertEquals(listOf(0), out.flushes)
            assertEquals('N'.code, input.read())
        }
    }

    @Test fun fixedBodiesBoundTheBufferAndFlushOnlyAfterTheLastByte() {
        for (size in listOf(1, 128, 16384, 16385, 65536)) {
            val payload = ByteArray(size) { it.toByte() }
            val input = object : ByteArrayInputStream(payload + 'N'.code.toByte()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    assertEquals(minOf(size, 16384), b.size)
                    return super.read(b, off, minOf(len, 997))
                }
            }
            val head = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Content-Length" to size.toString()))
            val out = RecordingOutput()
            ProxyProtocol.body(input, out, head)
            assertArrayEquals(payload, out.toByteArray())
            assertEquals(listOf(size), out.flushes)
            assertEquals('N'.code, input.read())
        }
    }

    @Test fun largeDeclaredLengthDoesNotOverflowOrFlushOnEarlyEof() {
        val head = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Content-Length" to Long.MAX_VALUE.toString()))
        val out = RecordingOutput()
        assertThrows(EOFException::class.java) { ProxyProtocol.body("x".byteInputStream(), out, head) }
        assertEquals("x", out.toString())
        assertTrue(out.flushes.isEmpty())
    }

    @Test fun fragmentedChunksReuseOneBufferPerBodyAndFlushAtEachBoundary() {
        fun transfer(): ByteArray {
            val wire = "000A \t;x=y\r\n0123456789\r\n1\r\nz\r\n0\r\nX: end\r\n\r\nNEXT"
            val buffers = mutableSetOf<ByteArray>()
            val input = object : ByteArrayInputStream(wire.toByteArray()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    buffers += b
                    return super.read(b, off, minOf(3, len))
                }
            }
            val out = RecordingOutput()
            ProxyProtocol.body(input, out, chunked)
            assertEquals("a\r\n0123456789\r\n1\r\nz\r\n0\r\n\r\n", out.toString())
            assertEquals(listOf(13, 15, 19, 21, 26), out.flushes)
            assertEquals('N'.code, input.read())
            return buffers.single()
        }
        assertNotSame(transfer(), transfer())
    }

    @Test fun chunkSizeLimitsAndPaddingPreserveCanonicalOutput() {
        val wire = "0".repeat(8191) + "B\r\nhello world\r\n0000\t;end\r\n\r\nNEXT"
        val input = wire.byteInputStream()
        val out = RecordingOutput()
        ProxyProtocol.body(input, out, chunked)
        assertEquals("b\r\nhello world\r\n0\r\n\r\n", out.toString())
        assertEquals('N'.code, input.read())

        val truncated = RecordingOutput()
        assertThrows(EOFException::class.java) {
            ProxyProtocol.body("0007FFFFFFFFFFFFFFF\r\n".byteInputStream(), truncated, chunked)
        }
        assertEquals("7fffffffffffffff\r\n", truncated.toString())
    }

    @Test fun invalidSizesNeverForwardEvenAPartialSize() {
        for (size in listOf("", " ;x", "+1", "-0", " 1", "1 2", "aZ", "1;bad\u007f",
            "8000000000000000", "000ffffffffffffffff", "10000000000000000", "0".repeat(8193))) {
            val out = RecordingOutput()
            assertThrows(ProxyFailure::class.java) {
                ProxyProtocol.body("1\r\nx\r\n$size\r\n\r\n".byteInputStream(), out, chunked)
            }
            assertEquals("1\r\nx\r\n", out.toString())
            assertEquals(listOf(4, 6), out.flushes)
        }
    }

    @Test fun trailerBudgetIncludesFinalEmptyLineAndPerLineLimitStillApplies() {
        val fullLine = "x".repeat(8192)
        val prefix = "$fullLine\r\n".repeat(3)
        val exact = prefix + "y".repeat(8182)
        val out = RecordingOutput()
        ProxyProtocol.body("0\r\n$exact\r\n\r\n".byteInputStream(), out, chunked)
        assertEquals("0\r\n\r\n", out.toString())
        for (trailers in listOf(exact + "y", fullLine + "x")) {
            val rejected = RecordingOutput()
            assertThrows(ProxyFailure::class.java) {
                ProxyProtocol.body("0\r\n$trailers\r\n\r\n".byteInputStream(), rejected, chunked)
            }
            assertEquals("0\r\n", rejected.toString())
            assertTrue(rejected.flushes.isEmpty())
        }
    }

    @Test fun truncatedSecondChunkDoesNotFlushPartialPayload() {
        val out = RecordingOutput()
        assertThrows(EOFException::class.java) {
            ProxyProtocol.body("1\r\nx\r\n3\r\nab".byteInputStream(), out, chunked)
        }
        assertEquals("1\r\nx\r\n3\r\nab", out.toString())
        assertEquals(listOf(4, 6), out.flushes)
    }

    @Test fun malformedDelimiterFailsAfterPayloadFlush() {
        val out = RecordingOutput()
        assertThrows(ProxyFailure::class.java) {
            ProxyProtocol.body("1\r\nx!\n".byteInputStream(), out, chunked)
        }
        assertEquals(listOf(4), out.flushes)
        assertEquals("1\r\nx", out.toString())
    }

    @Test fun disconnectDuringPayloadPropagatesWithoutReadingDelimiter() {
        val failure = SocketException("reset")
        val input = "1\r\nx\r\n0\r\n\r\n".byteInputStream()
        val out = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (size() == 3) throw failure
                super.write(b, off, len)
            }
        }
        assertSame(failure, assertThrows(SocketException::class.java) { ProxyProtocol.body(input, out, chunked) })
        assertEquals('\r'.code, input.read())
    }
}
