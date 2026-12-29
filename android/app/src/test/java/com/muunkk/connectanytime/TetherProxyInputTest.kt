package com.muunkk.connectanytime

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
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
            val input = ProxyInput((prefix + payload).inputStream()) { reads.add(it) }
            val first = input.read()
            if (first == 5) {
                assertEquals(443, ProxyProtocol.socks(input, ByteArrayOutputStream()).port)
            } else {
                input.unread(first)
                assertTrue(ProxyProtocol.http(input).connect)
            }
            assertTrue(reads.single() > prefix.size)
            val prefetched = reads.single() - prefix.size
            val forwarded = object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (size() == 0) {
                        // The first write can block. Offer the prefetched payload before reading more.
                        assertEquals(1, reads.size)
                        assertEquals(prefetched, len)
                    }
                    super.write(b, off, len)
                }
            }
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

    @Test fun connectHandoffPreservesEveryOffsetInTheSecondBuffer() {
        val start = "CONNECT example.org:443 HTTP/1.1\r\nX-Pad: "
        val end = "\r\n\r\n"
        val payload = ByteArray(2049) { (it * 31).toByte() }
        for (remaining in 0 until 1024) {
            val header = start.padEnd(2048 - remaining - end.length, 'x') + end
            val wire = header.toByteArray() + payload
            var counted = 0
            val input = ProxyInput(wire.inputStream()) { counted += it }
            input.unread(input.read())
            assertTrue(ProxyProtocol.http(input).connect)
            assertEquals(2048, counted)
            val received = ByteArray(payload.size)
            if (remaining > 0) {
                // Return the buffered prefix before attempting another socket read.
                assertEquals(remaining, input.read(received))
                assertEquals(2048, counted)
            }
            DataInputStream(input).readFully(received, remaining, received.size - remaining)
            assertArrayEquals("remaining=$remaining", payload, received)
            assertEquals(-1, input.read())
            assertEquals(wire.size, counted)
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

    @Test fun chunkUploadStreamsBeforeEachPauseAndCompletesWithoutFin() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            socketPair { client, local ->
                socketPair { server, remote ->
                    val input = ProxyInput(local.getInputStream()) {}
                    val head = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Transfer-Encoding" to "chunked"))
                    val upload = worker.submit { uploadProxyRequest(input, remote, head) }
                    val received = DataInputStream(server.getInputStream())
                    fun send(part: String, expected: String) {
                        client.getOutputStream().write(part.toByteArray())
                        val bytes = ByteArray(expected.length)
                        received.readFully(bytes)
                        assertEquals(expected, bytes.toString(Charsets.US_ASCII))
                    }
                    // Wait for the previous chunk during an incomplete size line, then
                    // pause during a bulk read, before its CRLF and during trailers.
                    send("1\r\na\r\n40", "1\r\na\r\n")
                    send("00\r\n", "4000\r\n")
                    send("b".repeat(2048), "b".repeat(2048))
                    send("c".repeat(14336) + "\r", "c".repeat(14336))
                    send("\n0\r\nX: t", "\r\n0\r\n")
                    send("\r\n\r\n", "\r\n")
                    upload.get(5, TimeUnit.SECONDS)
                    assertFalse(remote.isOutputShutdown)
                }
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun stalledChunkRelaysForwardBothPrefixesAndReportEitherPeerFin() {
        val workers = Executors.newFixedThreadPool(2)
        try {
            for (clientFirst in listOf(true, false)) socketPair { client, local ->
                socketPair { server, remote ->
                    val headers = listOf("Transfer-Encoding" to "chunked")
                    val upload = workers.submit {
                        uploadProxyRequest(ProxyInput(local.getInputStream()) {}, remote,
                            ProxyProtocol.Head("POST / HTTP/1.1", headers))
                    }
                    val download = workers.submit {
                        ProxyInput(remote.getInputStream()) {}.body(local.getOutputStream(),
                            ProxyProtocol.Head("HTTP/1.1 200 OK", headers))
                    }
                    val request = "4000\r\nabc".toByteArray()
                    val response = "a\r\nxyz".toByteArray()
                    client.getOutputStream().write(request)
                    server.getOutputStream().write(response)
                    // Neither side sends more bytes or FIN until both prefixes arrive.
                    assertArrayEquals(request, server.getInputStream().readNBytes(request.size))
                    assertArrayEquals(response, client.getInputStream().readNBytes(response.size))

                    val first = if (clientFirst) upload else download
                    val other = if (clientFirst) download else upload
                    (if (clientFirst) client else server).shutdownOutput()
                    val failure = assertThrows(ExecutionException::class.java) { first.get(3, TimeUnit.SECONDS) }
                    assertTrue(failure.cause is EOFException)
                    // Session teardown closes both sockets on a truncated body.
                    local.close()
                    remote.close()
                    val cancelled = assertThrows(ExecutionException::class.java) { other.get(3, TimeUnit.SECONDS) }
                    assertTrue(cancelled.cause is SocketException)
                }
            }
        } finally { workers.shutdownNow() }
    }

    @Test fun tunnelUsesOneSmallBufferThroughHandshakeThenReusesOneBulkBuffer() {
        val payload = ByteArray(1024 * 1024 + 17) { (it xor (it shr 12)).toByte() }
        val buffers = mutableListOf<ByteArray>()
        val source = object : FilterInputStream(payload.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                buffers.add(b)
                return super.read(b, off, len)
            }
        }
        val output = ByteArrayOutputStream()
        var counted = 0
        ProxyInput.tunnel(source) { counted += it }.relayTunnel(output)
        assertArrayEquals(payload, output.toByteArray())
        assertEquals(payload.size, counted)
        assertEquals(1024, buffers.first().size)
        assertEquals(16384, buffers.last().size)
        // Eight waits on the small buffer, each followed by a temporary burst array.
        val prefix = buffers.take(16).chunked(2)
        prefix.forEach { assertSame(buffers.first(), it.first()) }
        prefix.forEach { (_, burst) -> assertEquals(1, buffers.count { it === burst }) }
        buffers.drop(16).forEach { assertSame(buffers.last(), it) }
    }

    @Test fun queuedMessagesLeaveTheTunnelInOneWrite() {
        // 1,024 bytes has nothing queued behind it and must not wait for another read.
        val sizes = listOf(700, 1024, 1150, 1750, 2030, 3300, 6500, 16384)
        for (upload in listOf(true, false)) {
            val pending = ArrayDeque(sizes)
            var left = 0
            val writes = mutableListOf<Int>()
            val source = object : InputStream() {
                override fun read(): Int = error("Unexpected single-byte read")
                override fun available() = left
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left == 0) {
                        // The peer sends each message only after the previous one arrives.
                        assertEquals(sizes.take(sizes.size - pending.size), writes)
                        left = pending.removeFirstOrNull() ?: return -1
                    }
                    return minOf(left, len).also { left -= it }
                }
            }
            val out = object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) { writes.add(len) }
            }
            var counted = 0
            val input = if (upload) ProxyInput(source) { counted += it } else ProxyInput.tunnel(source) { counted += it }
            input.relayTunnel(out)
            assertEquals(sizes, writes)
            assertEquals(sizes.sum(), counted)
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
                    val input = ProxyInput(local.getInputStream()) { up += it }
                    input.unread(input.read())
                    assertTrue(ProxyProtocol.http(input).connect)
                    val upload = worker.submit { uploadProxyRequest(input, remote, null) }

                    // Neither peer sends more until these bytes arrive.
                    val received = DataInputStream(server.getInputStream())
                    assertArrayEquals(first, ByteArray(first.size).also { received.readFully(it) })
                    server.getOutputStream().write(42)
                    server.shutdownOutput()
                    var down = 0
                    val incoming = ProxyInput.tunnel(remote.getInputStream()) { down += it }
                    incoming.relayTunnel(local.getOutputStream())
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

    @Test fun socketCloseCancelsUploadRefillAfterPipelinedBytesAreForwarded() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            socketPair { client, local ->
                val header = "CONNECT example.org:443 HTTP/1.1\r\n\r\n".toByteArray()
                val payload = ByteArray(1025) { it.toByte() }
                val wire = header + payload
                val refill = CountDownLatch(1)
                var counted = 0
                val source = object : FilterInputStream(local.getInputStream()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (counted == wire.size) refill.countDown()
                        return super.read(b, off, len)
                    }
                }
                client.getOutputStream().write(wire)
                val input = ProxyInput(source) { counted += it }
                input.unread(input.read())
                assertTrue(ProxyProtocol.http(input).connect)
                val forwarded = ByteArrayOutputStream()
                val upload = worker.submit { input.relayTunnel(forwarded) }
                assertTrue(refill.await(3, TimeUnit.SECONDS))
                local.close()
                val failure = assertThrows(ExecutionException::class.java) { upload.get(3, TimeUnit.SECONDS) }
                assertTrue(failure.cause is SocketException)
                assertArrayEquals(payload, forwarded.toByteArray())
                assertEquals(wire.size, counted)
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun tunnelAndFixedDownloadsForwardShortReadsBeforeCancellation() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            for (tunnel in listOf(true, false)) socketPair { server, remote ->
                val waiting = CountDownLatch(1)
                var counted = 0
                val source = object : FilterInputStream(remote.getInputStream()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (counted == 3) waiting.countDown()
                        return super.read(b, off, len)
                    }
                }
                val out = ByteArrayOutputStream()
                server.getOutputStream().write(byteArrayOf(1, 2, 3))
                val download = worker.submit {
                    if (tunnel) ProxyInput.tunnel(source) { counted += it }.relayTunnel(out)
                    else {
                        val head = ProxyProtocol.Head("HTTP/1.1 200 OK", listOf("Content-Length" to "32768"))
                        ProxyProtocol.body(ProxyInput(source) { counted += it }, out, head)
                    }
                }
                assertTrue(waiting.await(3, TimeUnit.SECONDS))
                assertArrayEquals(byteArrayOf(1, 2, 3), out.toByteArray())
                remote.close()
                val failure = assertThrows(ExecutionException::class.java) { download.get(3, TimeUnit.SECONDS) }
                assertTrue(failure.cause is SocketException)
                assertEquals(3, counted)
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun chunkAndTunnelBackpressureStopRefillsUntilWriteIsCancelled() {
        checkBlockedWrite(tunnel = false)
        checkBlockedWrite(tunnel = true)
        // Fail partway through the last temporary burst and the first bulk write.
        checkBlockedWrite(tunnel = true, beforeWrite = 7 * 16384)
        checkBlockedWrite(tunnel = true, beforeWrite = 8 * 16384)
    }

    private fun checkBlockedWrite(tunnel: Boolean, beforeWrite: Int = 0) {
        val worker = Executors.newSingleThreadExecutor()
        val writing = CountDownLatch(1)
        val cancel = CountDownLatch(1)
        val out = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (size() < beforeWrite) return super.write(b, off, len)
                if (tunnel) super.write(b, off, 17)
                writing.countDown()
                check(cancel.await(5, TimeUnit.SECONDS))
                throw SocketException("closed")
            }
        }
        try {
            val head = ProxyProtocol.Head("HTTP/1.1 200 OK", listOf("Transfer-Encoding" to "chunked"))
            val payload = ByteArray(10 * 16384) { (it xor (it shr 10)).toByte() }
            val source = if (tunnel) payload.inputStream()
                else ("4000\r\n" + "a".repeat(16384) + "\r\n0\r\n\r\n").byteInputStream()
            val expectedRead = beforeWrite + if (tunnel) 16384 else 1024
            var counted = 0
            val download = worker.submit {
                if (tunnel) ProxyInput.tunnel(source) { counted += it }.relayTunnel(out)
                else ProxyInput(source) { counted += it }.body(out, head)
            }
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            assertEquals(expectedRead, counted)
            cancel.countDown()
            val failure = assertThrows(ExecutionException::class.java) { download.get(3, TimeUnit.SECONDS) }
            assertTrue(failure.cause is SocketException)
            assertEquals(expectedRead, counted)
            if (tunnel) assertArrayEquals(payload.copyOf(beforeWrite + 17), out.toByteArray())
        } finally {
            cancel.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun onlyProtocolParsingReadsAheadAndItsBufferIsBounded() {
        for (parse in listOf(true, false)) {
            var counted = 0
            val source = ByteArray(8192).inputStream()
            val input = if (parse) ProxyInput(source) { counted += it }
                else ProxyInput.tunnel(source) { counted += it }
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
        val input = ProxyInput(source) {}
        assertEquals(5, input.read())
        val buffer = ByteArray(16384)
        assertEquals(1, input.read(buffer))
        assertEquals(42, buffer.first().toInt())
    }

    @Test fun interimResponseAndBodyShareOneMeteredRead() {
        val bytes = ("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nDATA").toByteArray()
        val reads = mutableListOf<Int>()
        val input = ProxyInput(bytes.inputStream()) { reads.add(it) }
        assertEquals("HTTP/1.1 100 Continue", ProxyProtocol.head(input).first)
        val body = ByteArrayOutputStream()
        ProxyProtocol.body(input, body, ProxyProtocol.head(input))
        assertEquals("DATA", body.toString())
        assertEquals(-1, input.read())
        assertEquals(listOf(bytes.size), reads)
    }

    @Test fun truncatedAndOversizedLinesStillFailAcrossRefills() {
        fun line(size: Int) = ProxyProtocol.line(ProxyInput("x".repeat(size).byteInputStream()) {})
        assertThrows(EOFException::class.java) { line(8192) }
        assertThrows(ProxyFailure::class.java) { line(8193) }
    }
}
