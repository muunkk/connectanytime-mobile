package com.muunkk.connectanytime

import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.util.function.IntConsumer

/** Keep read-ahead, protocol detection and body forwarding on the same stream. */
internal class ProxyInput private constructor(private val socket: Metered) :
    PushbackInputStream(socket.buffered(1024), 1) {

    constructor(source: InputStream, onRead: IntConsumer) : this(Metered(source, onRead))

    companion object {
        // Raw CONNECT/SOCKS downloads never parse headers or need pushback.
        fun tunnel(source: InputStream, onRead: IntConsumer): InputStream = Metered(source, onRead)

        // Bytes a tunnel can read now. available() stays 0 so buffered wrappers never probe.
        fun queued(input: InputStream): Int = when (input) {
            is ProxyInput -> input.socket.queued()
            is Metered -> input.queued()
            else -> input.available()
        }
    }

    // Count below the buffer so read-ahead counts once. Drain before *every*
    // socket read, including bulk reads that bypass the input buffer.
    private class Metered(source: InputStream, val onRead: IntConsumer) : FilterInputStream(source) {
        var pending: ChunkOutput? = null

        override fun read(): Int {
            pending?.drain()
            return super.read().also { if (it >= 0) onRead.accept(1) }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            pending?.drain()
            return `in`.read(b, off, len).also { if (it > 0) onRead.accept(it) }
        }

        // Return a short read immediately without probing the socket for more.
        override fun available() = 0
        fun queued(): Int = `in`.available()
    }

    fun body(output: OutputStream, head: ProxyProtocol.Head) {
        if (!head.chunked()) return ProxyProtocol.body(this, output, head)
        val chunks = ChunkOutput(output)
        socket.pending = chunks
        try {
            ProxyProtocol.body(this, chunks, head)
        } finally {
            socket.pending = null
            // Also forward the accepted prefix if framing fails between socket reads.
            chunks.drain()
        }
    }

    // Protocol-level flushes between chunk parts can wait until the next socket
    // read. Never wait for another packet to fill this buffer.
    private class ChunkOutput(private val socket: OutputStream) : OutputStream() {
        private val buffer = ByteArray(1024)
        private var used = 0

        override fun write(b: Int) {
            if (used == buffer.size) drain()
            buffer[used++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > buffer.size - used) drain()
            if (len >= buffer.size) return socket.write(b, off, len)
            b.copyInto(buffer, used, off, off + len)
            used += len
        }

        fun drain() {
            if (used == 0) return
            val size = used
            used = 0 // A failed socket write may have sent a prefix. Never retry it.
            socket.write(buffer, 0, size)
            socket.flush()
        }
    }
}

// Wait on 1 KiB so quiet tunnels do not keep 16 KiB per direction. Forward short
// reads immediately and grow just once for sustained traffic.
internal fun InputStream.relayTunnel(output: OutputStream) {
    if (forwardTunnelPrefix(output)) copyTo(output, 16384)
}

// Return before allocating the bulk buffer so the small array can be reclaimed.
private fun InputStream.forwardTunnelPrefix(output: OutputStream): Boolean {
    val buffer = ByteArray(1024)
    var fullReads = 0
    while (fullReads < 8) {
        val count = read(buffer)
        if (count < 0) return false
        val queued = if (count == buffer.size) ProxyInput.queued(this) else 0
        if (queued > 0) forwardBurst(buffer, queued, output) else output.write(buffer, 0, count)
        if (count == buffer.size) fullReads++
    }
    return true
}

// Send a message larger than the small buffer in one write. Splitting it lets Nagle
// hold the tail for a round trip. Only this call keeps the larger array.
private fun InputStream.forwardBurst(prefix: ByteArray, queued: Int, output: OutputStream) {
    val burst = prefix.copyOf(minOf(prefix.size + queued, 16384))
    val count = read(burst, prefix.size, burst.size - prefix.size)
    output.write(burst, 0, prefix.size + maxOf(count, 0))
}
