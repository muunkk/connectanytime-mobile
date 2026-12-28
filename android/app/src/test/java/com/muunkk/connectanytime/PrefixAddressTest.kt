package com.muunkk.connectanytime

import java.math.BigInteger
import java.net.InetAddress
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class PrefixAddressTest {
    private fun checkConversion(prefix: Prefix) {
        // Reproduce the former route conversion independently of Prefix.text.
        val raw = prefix.network.toByteArray()
        val bytes = ByteArray(prefix.width / 8)
        val count = minOf(bytes.size, raw.size)
        raw.copyInto(bytes, bytes.size - count, raw.size - count)
        val host = InetAddress.getByAddress(bytes).hostAddress!!
        assertEquals("$host/${prefix.bits}", prefix.text)
        assertEquals(InetAddress.getByName(host), prefix.inetAddress)
    }

    @Test fun everyPrefixLengthWithAndWithoutHostBits() {
        val random = Random(42)
        for (width in listOf(32, 128)) {
            val max = BigInteger.ONE.shiftLeft(width) - BigInteger.ONE
            for (bits in 0..width) {
                for (value in listOf(BigInteger.ZERO, BigInteger.ONE, max, BigInteger(width, random))) {
                    val prefix = Prefix(value, bits, width)
                    checkConversion(prefix)
                    checkConversion(prefix.copy(address = prefix.network))
                }
            }
        }
    }

    @Test fun mixedFamiliesAndEmbeddedIpv4() {
        listOf(
            Prefix.parse("192.0.2.255/255.255.255.0"),
            Prefix.parse("8000:1234::ffff/65"),
            Prefix.parse("::c000:201/128"),
            Prefix(BigInteger("ffffc0000201", 16), 120, 128),
        ).forEach(::checkConversion)
    }
}
