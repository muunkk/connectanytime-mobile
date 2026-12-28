package com.muunkk.connectanytime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import org.junit.Assert.*
import org.junit.Test

class ChunkRelayTest {
    private val head = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Transfer-Encoding" to "chunked"))

    @Test fun everySplitForwardsTheSamePrefixBeforeWaitingForMore() {
        val wire = "03 ;ext=x\r\nabc\r\n1\r\nz\r\n0\r\nX: trailer\r\n\r\n"
        for (split in 1 until wire.length) {
            val expected = ByteArrayOutputStream()
            assertThrows(EOFException::class.java) {
                ProxyProtocol.body(wire.take(split).byteInputStream(), expected, head)
            }
            val out = ByteArrayOutputStream()
            val source = object : ByteArrayInputStream((wire + "NEXT").toByteArray()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos == 0) return super.read(b, off, split)
                    assertEquals(split, pos)
                    assertArrayEquals("split=$split", expected.toByteArray(), out.toByteArray())
                    return super.read(b, off, len)
                }
                override fun available(): Int = error("Probed socket")
            }
            val input = ProxyInput(source) {}
            input.body(out, head)
            assertEquals("3\r\nabc\r\n1\r\nz\r\n0\r\n\r\n", out.toString())
            assertEquals('N'.code, input.read())
        }
    }

    @Test fun uploadCombinesSmallChunksAndFinishesWithoutClosingTheSocket() {
        val wire = "1\r\na\r\n".repeat(100) + "0\r\n\r\n"
        val out = object : ByteArrayOutputStream() {
            var writes = 0
            override fun write(b: ByteArray, off: Int, len: Int) {
                writes++
                super.write(b, off, len)
            }
        }
        val remote = object : Socket() {
            override fun getOutputStream() = out
            override fun shutdownOutput() = error("Half-closed HTTP upload")
        }
        uploadProxyRequest(ProxyInput(wire.byteInputStream()) {}, remote, head)
        assertEquals(wire, out.toString())
        assertEquals(1, out.writes)
    }

    @Test fun truncationAndMalformedFramingPreserveTheAcceptedPrefix() {
        for (suffix in listOf("zz\r\n", "4\r\nxy", "1\r\nz!", "0\r\nx\r!")) {
            val wire = "1\r\na\r\n" + suffix
            val expected = ByteArrayOutputStream()
            val error = assertThrows(IOException::class.java) {
                ProxyProtocol.body(wire.byteInputStream(), expected, head)
            }
            val out = ByteArrayOutputStream()
            assertThrows(error.javaClass) { ProxyInput(wire.byteInputStream()) {}.body(out, head) }
            assertArrayEquals(expected.toByteArray(), out.toByteArray())
        }
    }

    @Test fun failedDrainIsNeverRetriedOrFollowedByAnotherRead() {
        val source = ("4000\r\n" + "a".repeat(16384) + "\r\n0\r\n\r\n").byteInputStream()
        val out = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                super.write(b, off, 1)
                throw IOException("partial write")
            }
        }
        var read = 0
        assertThrows(IOException::class.java) { ProxyInput(source) { read += it }.body(out, head) }
        assertEquals(1024, read)
        assertEquals("4", out.toString())
    }
}
