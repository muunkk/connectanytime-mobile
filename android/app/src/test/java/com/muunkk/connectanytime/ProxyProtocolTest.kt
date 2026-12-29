package com.muunkk.connectanytime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ProxyProtocolTest {
    private fun input(s: String) = ByteArrayInputStream(s.toByteArray(Charsets.ISO_8859_1))
    private fun socks(vararg bytes: Int): ProxyTarget = ProxyProtocol.socks(ByteArrayInputStream(bytes.map { it.toByte() }.toByteArray()), ByteArrayOutputStream())
    private fun http(s: String) = ProxyProtocol.http(input(s))
    @Test fun socksIpv4() { assertEquals(ProxyTarget("1.2.3.4", 443), socks(1, 0, 5, 1, 0, 1, 1, 2, 3, 4, 1, 187)) }
    @Test fun socksDomainIsUnresolved() {
        val bytes = byteArrayOf(1, 0, 5, 1, 0, 3, 11) + "example.org".toByteArray() + byteArrayOf(0, 80)
        assertEquals(ProxyTarget("example.org", 80), ProxyProtocol.socks(ByteArrayInputStream(bytes), ByteArrayOutputStream()))
    }
    @Test fun socksIpv6() {
        val address = ByteArray(16).also { it[0] = 0x20; it[1] = 1; it[15] = 1 }
        val target = ProxyProtocol.socks(ByteArrayInputStream(byteArrayOf(1, 0, 5, 1, 0, 4) + address + byteArrayOf(0, 80)), ByteArrayOutputStream())
        assertArrayEquals(address, InetAddress.getByName(target.host).address)
    }
    @Test fun socksRejectsBindAndUdp() {
        for (command in listOf(2, 3)) assertEquals(7, assertThrows(ProxyFailure::class.java) { socks(1, 0, 5, command, 0, 1) }.socksCode)
    }
    @Test fun socksRejectsAddressTypeAndReservedByte() {
        assertEquals(8, assertThrows(ProxyFailure::class.java) { socks(1, 0, 5, 1, 0, 9) }.socksCode)
        assertThrows(ProxyFailure::class.java) { socks(1, 0, 5, 1, 1, 1) }
    }
    @Test fun socksTruncatedAtEveryByte() {
        val valid = byteArrayOf(1, 0, 5, 1, 0, 1, 1, 2, 3, 4, 0, 80)
        for (n in valid.indices) assertThrows(EOFException::class.java) { ProxyProtocol.socks(ByteArrayInputStream(valid.copyOf(n)), ByteArrayOutputStream()) }
    }
    @Test fun socksNoAuthenticationOnly() {
        val out = ByteArrayOutputStream()
        assertThrows(EOFException::class.java) { ProxyProtocol.socks(ByteArrayInputStream(byteArrayOf(1, 2)), out) }
        assertArrayEquals(byteArrayOf(5, -1), out.toByteArray())
    }
    @Test fun socksSuccessReplyAndGreeting() {
        val out = ByteArrayOutputStream()
        ProxyProtocol.socks(ByteArrayInputStream(byteArrayOf(1, 0, 5, 1, 0, 1, 1, 2, 3, 4, 0, 80)), out)
        ProxyProtocol.socksReply(out, 0)
        assertArrayEquals(byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0), out.toByteArray())
    }
    @Test fun httpConnectAndIpv6() {
        assertEquals(ProxyTarget("example.org", 443), http("CONNECT example.org:443 HTTP/1.1\r\n\r\n").target)
        assertEquals(ProxyTarget("2001:db8::1", 443), http("CONNECT [2001:db8::1]:443 HTTP/1.1\r\n\r\n").target)
    }
    @Test fun absoluteUriRewritesHostAndPath() {
        val request = http("GET http://example.org:8080/a?q=b HTTP/1.1\r\nHost: attacker\r\n\r\n")
        assertEquals("GET /a?q=b HTTP/1.1", request.head.first)
        assertEquals(listOf("example.org:8080"), request.head.values("Host"))
    }
    @Test fun rawBrowserCharactersInPathAndQueryAreForwardedVerbatim() {
        val cases = listOf(
            Triple("http://fonts.googleapis.com/css?family=A|B", "/css?family=A|B", "fonts.googleapis.com"),
            Triple("http://example.org/?q=100%", "/?q=100%", "example.org"),
            Triple("http://example.org/?x={1}", "/?x={1}", "example.org"),
            Triple("http://example.org/a^b", "/a^b", "example.org"),
            Triple("http://example.org/a[1]", "/a[1]", "example.org"),
            Triple("http://example.org:8080?a|b", "/?a|b", "example.org:8080"),
            Triple("http://[2001:db8::1]/a|b", "/a|b", "[2001:db8::1]"))
        for ((target, path, host) in cases) {
            val request = http("GET $target HTTP/1.1\r\nHost: attacker\r\n\r\n")
            assertEquals(target, "GET $path HTTP/1.1", request.head.first)
            assertEquals(target, listOf(host), request.head.values("Host"))
        }
        assertEquals(ProxyTarget("2001:db8::1", 80), http("GET http://[2001:db8::1]/a|b HTTP/1.1\r\n\r\n").target)
    }
    @Test fun previouslyAcceptedTargetsForwardIdentically() {
        val cases = mapOf("http://example.org" to "/", "http://example.org?x=1" to "/?x=1", "http://example.org/a/b?c=d" to "/a/b?c=d",
            "http://example.org?" to "/?", "http://example.org?x=/y" to "/?x=/y", "http://example.org/a%20b?c=%41&d=/e?f" to "/a%20b?c=%41&d=/e?f",
            "http://example.org//a/../b" to "//a/../b", "http://example.org:8080/p;q=1" to "/p;q=1")
        for ((target, path) in cases) {
            assertEquals(target, "GET $path HTTP/1.1", http("GET $target HTTP/1.1\r\n\r\n").head.first)
        }
        for ((target, host) in listOf("http://example.org:80/x" to "example.org", "http://example.org:/x" to "example.org",
                "http://[::1]:8080/" to "[::1]:8080", "http://[2001:db8::1]/" to "[2001:db8::1]"))
            assertEquals(target, listOf(host), http("GET $target HTTP/1.1\r\n\r\n").head.values("Host"))
        assertEquals(ProxyTarget("::1", 8080), http("GET http://[::1]:8080/ HTTP/1.1\r\n\r\n").target)
        assertEquals(ProxyTarget("example.org", 80), http("GET http://example.org:/x HTTP/1.1\r\n\r\n").target)
    }
    @Test fun absoluteTargetRejectionsAreUnchanged() {
        for (target in listOf("http://example.org/a#b", "http://example.org#", "http://example.org?x#y", "http://example.org/a|b#c",
                "http://u@example.org/a|b", "http://u:p@example.org?x", "https://example.org/a|b", "ftp://example.org/", "HTTP://example.org/",
                "Http://example.org/", "http:example.org/", "http:/example.org/", "http:///a", "http://?x", "http://:80/",
                "http://example.org:0/a|b", "http://example.org:65536/", "http://example.org:x/", "http://exa|mple.org/",
                "http://example.org/a\tb", "http://example.org?a\tb", "http://example.org\t/", "http://"))
            assertThrows(target, ProxyFailure::class.java) { http("GET $target HTTP/1.1\r\n\r\n") }
    }
    @Test fun connectTargetsAreUnchanged() {
        val request = http("CONNECT example.org:443 HTTP/1.1\r\nHost: example.org:443\r\n\r\n")
        assertEquals(ProxyTarget("example.org", 443), request.target)
        assertTrue(request.connect)
        assertEquals("CONNECT example.org:443 HTTP/1.1", request.head.first)
        assertEquals(listOf("example.org:443"), request.head.values("Host"))
        for (target in listOf("example.org:443/", "example.org:443/a|b", "example.org:443?x", "example.org:443#x", "example.org:0",
                "example.org", "u@example.org:443", "example.org:443\t", "http://example.org:443"))
            assertThrows(target, ProxyFailure::class.java) { http("CONNECT $target HTTP/1.1\r\n\r\n") }
    }
    @Test fun pacEndpointAndOriginFormAreUnchanged() {
        for (request in listOf("GET /proxy.pac", "HEAD /proxy.pac", "GET /proxy.pac?x"))
            assertTrue(request, http("$request HTTP/1.1\r\n\r\n").origin)
        for (request in listOf("GET /proxy.pac#x", "GET /proxy.pac?x|y", "POST /proxy.pac", "GET /proxy.pac/", "GET /proxy.pac|x", "GET /a|b", "GET /a", "GET /proxy.pac\tx"))
            assertThrows(request, ProxyFailure::class.java) { http("$request HTTP/1.1\r\n\r\n") }
        val forwarded = http("GET http://example.org/proxy.pac HTTP/1.1\r\n\r\n")
        assertFalse(forwarded.origin)
        assertEquals("GET /proxy.pac HTTP/1.1", forwarded.head.first)
    }
    @Test fun nominatedHostIsRecreatedFromAbsoluteUri() {
        val h = http("GET http://example.org/ HTTP/1.1\r\nConnection: Host, X-Hop\r\nHost: attacker\r\nX-Hop: removed\r\n\r\n").head
        val out = ByteArrayOutputStream(); ProxyProtocol.writeHead(out, h)
        assertTrue(out.toString().contains("Host: example.org\r\n"))
        assertFalse(out.toString().contains("X-Hop:"))
    }
    @Test fun malformedChunkSizesAreRejected() {
        val h = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Transfer-Encoding" to "chunked"))
        for (size in listOf("+1", "-0", "xyz", "fffffffffffffffff"))
            assertThrows(ProxyFailure::class.java) { ProxyProtocol.body(input("$size\r\na\r\n0\r\n\r\n"), ByteArrayOutputStream(), h) }
    }
    @Test fun chunkSizeTrailingWhitespaceIsAccepted() {
        val h = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Transfer-Encoding" to "chunked"))
        for (size in listOf("3 ;x", "3 ", "3\t", "3\t;x", "3 \t ;x=y")) {
            val out = ByteArrayOutputStream()
            ProxyProtocol.body(input("$size\r\nabc\r\n0\r\n\r\n"), out, h)
            assertEquals(size, "3\r\nabc\r\n0\r\n\r\n", out.toString())
        }
    }
    @Test fun chunkSizeLeadingOrInnerWhitespaceStillRejected() {
        val h = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Transfer-Encoding" to "chunked"))
        for (size in listOf(" 3", "\t3", "", " ", " ;x", "3 3", "0x3", "3 x"))
            assertThrows(size, ProxyFailure::class.java) { ProxyProtocol.body(input("$size\r\nabc\r\n0\r\n\r\n"), ByteArrayOutputStream(), h) }
    }
    @Test fun malformedAndUnsupportedHttp() {
        for (target in listOf("/path", "https://example.org/", "http://u:p@example.org/", "http://example.org/#fragment"))
            assertThrows(ProxyFailure::class.java) { http("GET $target HTTP/1.1\r\n\r\n") }
        assertThrows(ProxyFailure::class.java) { http("CONNECT example.org HTTP/1.1\r\n\r\n") }
        assertThrows(ProxyFailure::class.java) { http("GET http://example.org/ HTTP/1.1\r\n folded: value\r\n\r\n") }
    }
    @Test fun httpTruncationDoesNotConsumeTunnelBytes() {
        val valid = "CONNECT example.org:443 HTTP/1.1\r\nHost: example.org\r\n\r\n"
        for (n in valid.indices) assertThrows(EOFException::class.java) { http(valid.take(n)) }
        val source = input(valid + "TLS")
        ProxyProtocol.http(source)
        assertEquals('T'.code, source.read())
    }
    @Test fun hopHeadersAndConnectionNominatedHeadersRemoved() {
        val h = ProxyProtocol.head(input("HTTP/1.1 200 OK\r\nConnection: X-Private, keep-alive\r\nX-Private: secret\r\nKeep-Alive: timeout=3\r\nProxy-Authorization: secret\r\nTE: trailers\r\nUpgrade: websocket\r\nEnd-To-End: kept\r\n\r\n"))
        assertEquals(listOf("End-To-End" to "kept"), h.cleaned())
        val out = ByteArrayOutputStream(); ProxyProtocol.writeHead(out, h)
        assertTrue(out.toString().contains("Connection: close\r\n"))
    }
    @Test fun ambiguousFramingRejected() {
        for (headers in listOf("Content-Length: 1\r\nContent-Length: 2", "Content-Length: -1", "Content-Length: 999999999999999999999999", "Transfer-Encoding: chunked\r\nContent-Length: 1", "Transfer-Encoding: gzip", "Connection: Content-Length\r\nContent-Length: 1"))
            assertThrows(ProxyFailure::class.java) { http("POST http://example.org/ HTTP/1.1\r\n$headers\r\n\r\n") }
    }
    @Test fun headerAndLineLimits() {
        assertThrows(ProxyFailure::class.java) { http("GET http://example.org/ HTTP/1.1\r\nX: ${"a".repeat(8193)}\r\n\r\n") }
        assertThrows(ProxyFailure::class.java) { http("GET http://example.org/ HTTP/1.1\r\n" + "X: a\r\n".repeat(102) + "\r\n") }
    }
    @Test fun chunkedBodyDropsTrailersAndLeavesNextRequest() {
        val h = http("POST http://example.org/ HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n").head
        val out = ByteArrayOutputStream(); ProxyProtocol.writeHead(out, h)
        assertTrue(out.toString().contains("Transfer-Encoding: chunked"))
        out.reset()
        val source = input("3;ext=a\r\nabc\r\n0\r\nX-Secret: gone\r\n\r\nNEXT")
        ProxyProtocol.body(source, out, h)
        assertEquals("3\r\nabc\r\n0\r\n\r\n", out.toString()); assertEquals('N'.code, source.read())
    }
    @Test fun fixedBodyLeavesNextRequestAndRejectsTruncation() {
        val h = ProxyProtocol.Head("POST / HTTP/1.1", listOf("Content-Length" to "3"))
        val source = input("abcNEXT"); val out = ByteArrayOutputStream()
        ProxyProtocol.body(source, out, h); assertEquals("abc", out.toString()); assertEquals('N'.code, source.read())
        assertThrows(EOFException::class.java) { ProxyProtocol.body(input("a"), out, h) }
    }
    @Test fun usbNamesAreAnchoredAndExcludeOtherNetworks() {
        listOf("usb0", "rndis0", "rndis12", "ncm0").forEach { assertTrue(it, usbTetherName(it)) }
        listOf("wlan0", "rmnet0", "tun0", "lo", "eth0", "bt-pan", "usb", "rndis0.1", "xusb0").forEach { assertFalse(it, usbTetherName(it)) }
    }
    @Test fun hotspotNeedsAndroidsTetherListAndNeverThePhonesOwnNetworks() {
        val none = emptySet<String>()
        // Android lists the hotspot: shared, whatever the Wi-Fi tether name.
        listOf("wlan1", "wlan0", "swlan0", "ap0", "softap0", "ap_br_wlan1", "ap_br_ap0", "ap_br_softap0", "wigig0").forEach {
            assertEquals(it, TetherLink.Hotspot, tetherLink(it, setOf(it), none))
        }
        // The phone's own networks: never shared, even if Android also lists them.
        assertNull(tetherLink("wlan0", setOf("wlan0"), setOf("wlan0")))
        assertNull(tetherLink("rndis0", setOf("rndis0"), setOf("rndis0")))
        // Hotspot off: Android's list no longer has it.
        assertNull(tetherLink("swlan0", setOf("rndis0"), none))
        assertNull(tetherLink("wlan1", emptySet(), none))
        // No list from Android: the hotspot is never guessed at, not even hotspot-only names
        // (also used by local-only hotspots such as Quick Share).
        listOf("wlan0", "wlan1", "swlan0", "ap0", "softap0", "ap_br_softap0").forEach { assertNull(it, tetherLink(it, null, none)) }
        // Listed, but not a Wi-Fi tether name (Bluetooth, Ethernet, mobile data): not shared.
        listOf("bt-pan", "eth0", "rmnet0", "tun0", "wlan", "xwlan0", "wlan0.1").forEach {
            assertNull(it, tetherLink(it, setOf(it), none))
        }
        // USB: by name when Android gives no list, as before; when it does, only if listed.
        assertEquals(TetherLink.Usb, tetherLink("rndis0", null, none))
        assertEquals(TetherLink.Usb, tetherLink("ncm0", setOf("ncm0", "wlan1"), none))
        assertNull(tetherLink("usb0", setOf("wlan1"), none))
        assertNull(tetherLink("usb0", null, setOf("usb0")))
    }
    @Test fun subnetFilterUsesActualPrefix() {
        fun ip(s: String) = InetAddress.getByName(s)
        assertTrue(sameSubnet(ip("192.168.42.129"), 25, ip("192.168.42.200")))
        assertFalse(sameSubnet(ip("192.168.42.129"), 25, ip("192.168.42.100")))
        assertFalse(sameSubnet(ip("192.168.42.1"), 24, ip("192.168.43.2")))
        assertFalse(sameSubnet(ip("192.168.42.1"), 0, ip("192.168.42.2")))
        assertFalse(sameSubnet(ip("192.168.42.1"), 24, ip("::1")))
        assertFalse(sameSubnet(ip("127.0.0.1"), 8, ip("127.0.0.2")))
    }
    @Test fun noVpnRefusesWithoutResolvingOrConnecting() {
        var registered = false
        assertThrows(ProxyFailure::class.java) { connectViaVpn(null, ProxyTarget("example.org", 80)) { registered = true } }
        assertFalse(registered)
    }
    @Test fun networkFailuresNeverFallBack() {
        var attempts = 0
        val vpn = object : ProxyNetwork {
            override fun resolve(host: String) = listOf(InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)))
            override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket { attempts++; throw ProxyFailure() }
        }
        assertThrows(ProxyFailure::class.java) { connectViaVpn(vpn, ProxyTarget("example.org", 80)) {} }; assertEquals(1, attempts)
        val noDns = object : ProxyNetwork {
            override fun resolve(host: String): List<InetAddress> = throw ProxyFailure()
            override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket = error("must not connect")
        }
        assertThrows(ProxyFailure::class.java) { connectViaVpn(noDns, ProxyTarget("example.org", 80)) {} }
    }
    @Test fun openSessionRetriesEvenWhenTheFailedSocketIsClosed() {
        val answers = listOf("192.0.2.1", "192.0.2.2", "192.0.2.3").map(InetAddress::getByName)
        val attempts = mutableListOf<InetAddress>()
        val registered = mutableListOf<Socket>()
        val vpn = object : ProxyNetwork {
            override fun resolve(host: String) = answers
            override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket {
                attempts.add(address)
                val socket = Socket().also(register)
                if (address == answers.last()) return socket
                socket.close()
                if (address == answers.first()) throw java.net.SocketException("Socket closed")
                throw ProxyFailure(2)
            }
        }
        connectViaVpn(vpn, ProxyTarget("test.invalid", 443), isClosed = { false }) { registered.add(it) }.use {
            assertEquals(answers, attempts)
            assertEquals(answers.size, registered.size)
            assertTrue(registered.take(2).all { it.isClosed })
            assertSame(registered.last(), it)
            assertFalse(it.isClosed)
        }
    }
    @Test fun cancellationAfterResolutionSkipsEvenTheFirstDestinationCheck() {
        var closed = false
        val vpn = object : ProxyNetwork {
            override fun resolve(host: String): List<InetAddress> {
                closed = true
                return listOf(InetAddress.getLoopbackAddress())
            }
            override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket = error("closed")
        }
        // A live session would reject loopback with code 2.
        assertEquals(1, assertThrows(ProxyFailure::class.java) {
            connectViaVpn(vpn, ProxyTarget("test.invalid", 443), isClosed = { closed }) {}
        }.socksCode)
    }
    @Test fun loopbackNetworkSeamPreservesHalfClose() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val response = executor.submit<String> { server.accept().use { peer ->
                    val body = peer.getInputStream().readBytes().toString(Charsets.UTF_8)
                    peer.getOutputStream().write("reply:$body".toByteArray()); peer.shutdownOutput(); body
                } }
                val vpn = object : ProxyNetwork {
                    override fun resolve(host: String): List<InetAddress> { assertEquals("phone-resolved.invalid", host); return listOf(InetAddress.getByName("203.0.113.1")) }
                    override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit) = Socket().also { register(it); it.connect(java.net.InetSocketAddress(server.inetAddress, port), 1000) }
                }
                connectViaVpn(vpn, ProxyTarget("phone-resolved.invalid", server.localPort)) {}.use { client ->
                    client.soTimeout = 2000
                    uploadProxyRequest(input("hello"), client, null)
                    assertEquals("reply:hello", client.getInputStream().readBytes().toString(Charsets.UTF_8))
                }
                assertEquals("hello", response.get(2, TimeUnit.SECONDS))
            } finally { executor.shutdownNow() }
        }
    }
    @Test fun destinationPolicyCoversIpv4Ipv6AndMappedAddresses() {
        val denied = listOf("127.0.0.1", "127.1.2.3", "0.0.0.0", "169.254.1.2", "224.0.0.1",
            "::1", "::", "fe80::1", "ff02::1")
        for (literal in denied) {
            val ip = InetAddress.getByName(literal)
            assertFalse(literal, allowedDestination(ip, false))
            if (ip.address.size == 4) {
                val mapped = ByteArray(16).also { it[10] = -1; it[11] = -1; ip.address.copyInto(it, 12) }
                assertFalse(literal, allowedDestination(java.net.Inet6Address.getByAddress(null, mapped, -1), false))
                assertFalse(literal, allowedDestination(InetAddress.getByAddress(mapped), false))
            }
        }
        for (literal in listOf("192.168.42.1", "10.0.0.8", "203.0.113.1", "2001:db8::1", "fd00::1", "::ffff:203.0.113.1")) {
            val ip = InetAddress.getByName(literal)
            assertTrue(literal, allowedDestination(ip, false))
            assertFalse(literal, allowedDestination(ip, true))
        }
    }
    @Test fun dnsRebindingIsRejectedBeforeConnect() {
        var attempted = false
        val vpn = object : ProxyNetwork {
            override fun resolve(host: String) = listOf(InetAddress.getByName("127.0.0.1"))
            override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket { attempted = true; error("local connect") }
        }
        assertEquals(2, assertThrows(ProxyFailure::class.java) { connectViaVpn(vpn, ProxyTarget("rebind.invalid", 1080)) {} }.socksCode)
        assertFalse(attempted)
    }
    @Test fun phonePeersAreRejectedEvenInsideSubnet() {
        val local = InetAddress.getByName("192.168.42.1")
        val otherPhoneAddress = InetAddress.getByName("192.168.42.3")
        assertFalse(allowedPeer(local, 24, local, false))
        assertFalse(allowedPeer(local, 24, otherPhoneAddress, true))
        assertTrue(allowedPeer(local, 24, otherPhoneAddress, false))
    }
    @Test fun obsTextRoundTripsLatin1ResponseAndUtf8Request() {
        val response = "HTTP/1.1 200 OK\r\nContent-Disposition: attachment; filename=\"café.txt\"\r\nX: \u00a0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val request = "GET http://example.org/ HTTP/1.1\r\nX-Name: café ☕\r\n\r\n".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        ProxyProtocol.writeHead(out, ProxyProtocol.head(ByteArrayInputStream(response)))
        assertTrue(out.toString("ISO-8859-1").contains("filename=\"café.txt\""))
        assertTrue(out.toString("ISO-8859-1").contains("X: \u00a0\r\n"))
        out.reset()
        ProxyProtocol.writeHead(out, ProxyProtocol.http(ByteArrayInputStream(request)).head)
        assertTrue(out.toString("UTF-8").contains("X-Name: café ☕\r\n"))
    }
    @Test fun obsTextDoesNotRelaxNamesControlsOrFraming() {
        for (bad in listOf("Nâmé: value", "X: a\u0000b", "X: a\u007fb", "X: a\nb", "X: a\rb"))
            assertThrows(ProxyFailure::class.java) { http("GET http://example.org/ HTTP/1.1\r\n$bad\r\n\r\n") }
        assertTrue(http("GET http://example.org/ HTTP/1.1\r\nX: a\tb\r\n\r\n").head.values("X").single().contains('\t'))
    }
    @Test fun http10IsForwardedWithoutUpgrade() {
        val out = ByteArrayOutputStream()
        ProxyProtocol.writeHead(out, http("GET http://example.org/ HTTP/1.0\r\n\r\n").head)
        assertTrue(out.toString().startsWith("GET / HTTP/1.0\r\n"))
        assertTrue(out.toString().contains("Connection: close\r\n"))
    }
    @Test fun socksDistinguishesDnsRefusedAndOtherFailures() {
        fun failure(resolve: () -> List<InetAddress>, error: java.io.IOException): Int {
            val vpn = object : ProxyNetwork {
                override fun resolve(host: String) = resolve()
                override fun connect(address: InetAddress, port: Int, register: (Socket) -> Unit): Socket = throw error
            }
            return assertThrows(ProxyFailure::class.java) { connectViaVpn(vpn, ProxyTarget("test.invalid", 80)) {} }.socksCode
        }
        val address = listOf(InetAddress.getByName("203.0.113.1"))
        assertEquals(4, failure({ throw java.net.UnknownHostException() }, java.io.IOException()))
        assertEquals(4, failure({ emptyList() }, java.io.IOException()))
        assertEquals(5, failure({ address }, java.net.ConnectException("Connection refused")))
        assertEquals(1, failure({ address }, java.net.ConnectException("Network is unreachable")))
        assertEquals(1, failure({ address }, java.net.SocketTimeoutException()))
        assertEquals(1, failure({ address }, java.io.IOException("other")))
    }
    @Test fun plainHttpUploadKeepsServerSideOpenUntilResponse() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val reply = executor.submit<Boolean> { server.accept().use { peer ->
                    peer.soTimeout = 200
                    val head = ProxyProtocol.head(peer.getInputStream())
                    ProxyProtocol.body(peer.getInputStream(), ByteArrayOutputStream(), head)
                    // Model a server that aborts on EOF before emitting its response.
                    assertThrows(java.net.SocketTimeoutException::class.java) { peer.getInputStream().read() }
                    peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                    true
                } }
                Socket(server.inetAddress, server.localPort).use { client ->
                    client.soTimeout = 2000
                    val request = http("POST http://example.org/ HTTP/1.1\r\nContent-Length: 3\r\n\r\n").head
                    ProxyProtocol.writeHead(client.getOutputStream(), request)
                    uploadProxyRequest(input("abc"), client, request)
                    val head = ProxyProtocol.head(client.getInputStream())
                    val out = ByteArrayOutputStream(); ProxyProtocol.body(client.getInputStream(), out, head)
                    assertEquals("OK", out.toString())
                }
                assertTrue(reply.get(3, TimeUnit.SECONDS))
            } finally { executor.shutdownNow() }
        }
    }

}
