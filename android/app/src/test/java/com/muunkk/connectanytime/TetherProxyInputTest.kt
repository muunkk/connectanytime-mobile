package com.muunkk.connectanytime

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class TetherProxyInputTest {
    @Test fun pipelinedTunnelBytesSurviveParsingAndHalfCloseAndCountOnce() {
        val connect = "CONNECT example.org:443 HTTP/1.1\r\nHost: example.org:443\r\n\r\n".toByteArray()
        val socks = byteArrayOf(5, 1, 0, 5, 1, 0, 1, 8, 8, 8, 8, 1, -69)
        val payload = ByteArray(32768) { it.toByte() }
        for (prefix in listOf(connect, socks)) {
            val reads = mutableListOf<Int>()
            val input = PushbackInputStream(proxyInput((prefix + payload).inputStream()) { reads.add(it) })
            val first = input.read()
            if (first == 5) {
                assertEquals(443, ProxyProtocol.socks(input, ByteArrayOutputStream()).port)
            } else {
                input.unread(first)
                assertTrue(ProxyProtocol.http(input).connect)
            }
            assertTrue(reads.single() > prefix.size)
            val forwarded = ByteArrayOutputStream()
            val remote = object : Socket() {
                var halfClosed = false
                override fun getOutputStream() = forwarded
                override fun shutdownOutput() { halfClosed = true }
            }
            uploadProxyRequest(input, remote, null)
            assertTrue(remote.halfClosed)
            assertArrayEquals(payload, forwarded.toByteArray())
            assertEquals(prefix.size + payload.size, reads.sum())
        }
    }

    private fun socketPair(block: (Socket, Socket) -> Unit) {
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { listener ->
            Socket(loopback, listener.localPort).use { peer ->
                listener.accept().use { proxy ->
                    peer.soTimeout = 5000
                    proxy.soTimeout = 5000
                    block(peer, proxy)
                }
            }
        }
    }

    @Test fun loopbackTunnelForwardsBeforeFinAndKeepsUploadingAfterServerFin() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            socketPair { client, local ->
                socketPair { server, remote ->
                    val header = "CONNECT example.org:443 HTTP/1.1\r\n\r\n".toByteArray()
                    val first = byteArrayOf(22, 3, 1)
                    client.getOutputStream().write(header + first)
                    var up = 0
                    val input = PushbackInputStream(proxyInput(local.getInputStream()) { up += it })
                    input.unread(input.read())
                    assertTrue(ProxyProtocol.http(input).connect)
                    val upload = worker.submit { uploadProxyRequest(input, remote, null) }

                    // Neither peer sends more until these bytes arrive.
                    val received = DataInputStream(server.getInputStream())
                    assertArrayEquals(first, ByteArray(first.size).also { received.readFully(it) })
                    server.getOutputStream().write(42)
                    server.shutdownOutput()
                    var down = 0
                    val incoming = proxyInput(remote.getInputStream(), parse = false) { down += it }
                    incoming.copyTo(local.getOutputStream(), 16384)
                    local.shutdownOutput()
                    assertEquals(42, client.getInputStream().read())
                    assertEquals(-1, client.getInputStream().read())
                    assertEquals(1, down)

                    val tail = ByteArray(32769) { it.toByte() }
                    client.getOutputStream().write(tail)
                    client.shutdownOutput()
                    assertArrayEquals(tail, received.readBytes())
                    upload.get(5, TimeUnit.SECONDS)
                    assertEquals(header.size + first.size + tail.size, up)
                }
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun onlyProtocolParsingReadsAheadAndItsBufferIsBounded() {
        for (parse in listOf(true, false)) {
            var counted = 0
            val input = proxyInput(ByteArray(8192).inputStream(), parse) { counted += it }
            assertEquals(0, input.read())
            assertEquals(if (parse) 1024 else 1, counted)
        }
    }

    @Test fun bufferedPayloadReturnsWithoutWaitingForAnotherPacket() {
        val source = object : java.io.InputStream() {
            var sent = false
            override fun read(): Int = error("Expected a bulk socket read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                check(!sent) { "Waited for more data before returning the payload" }
                sent = true
                b[off] = 5
                b[off + 1] = 42
                return 2
            }
            override fun available(): Int = error("Probed the socket")
        }
        val input = proxyInput(source) {}
        assertEquals(5, input.read())
        val buffer = ByteArray(16384)
        assertEquals(1, input.read(buffer))
        assertEquals(42, buffer.first().toInt())
    }

    @Test fun interimResponseAndBodyShareOneMeteredRead() {
        val bytes = ("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nDATA").toByteArray()
        val reads = mutableListOf<Int>()
        val input = proxyInput(bytes.inputStream()) { reads.add(it) }
        assertEquals("HTTP/1.1 100 Continue", ProxyProtocol.head(input).first)
        val body = ByteArrayOutputStream()
        ProxyProtocol.body(input, body, ProxyProtocol.head(input))
        assertEquals("DATA", body.toString())
        assertEquals(-1, input.read())
        assertEquals(listOf(bytes.size), reads)
    }

    @Test fun truncatedAndOversizedLinesStillFailAcrossRefills() {
        fun line(size: Int) = ProxyProtocol.line(proxyInput("x".repeat(size).byteInputStream()) {})
        assertThrows(EOFException::class.java) { line(8192) }
        assertThrows(ProxyFailure::class.java) { line(8193) }
    }
}
