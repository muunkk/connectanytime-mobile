package com.muunkk.connectanytime

import java.math.BigInteger
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class PrefixContainsTest {
    @Test fun highBitAndHostBitsAtIpv4Boundaries() {
        val high = Prefix(BigInteger("ffffffff", 16), 32, 32)
        val low = Prefix(BigInteger.ZERO, 32, 32)
        assertTrue(high.copy(bits = 0).contains(low))
        assertFalse(high.copy(bits = 1).contains(low))
        assertTrue(high.copy(bits = 1).contains(Prefix(BigInteger("80000001", 16), 32, 32)))
        assertTrue(high.contains(high))
        assertFalse(high.contains(high.copy(address = high.address.clearBit(0))))
        assertFalse(high.contains(high.copy(bits = 31)))
        assertFalse(low.copy(bits = 0).contains(low.copy(width = 128)))
        assertFalse(low.copy(bits = 0, width = 128).contains(low))
    }

    @Test fun matchesMaskedNetworksForEveryPrefixLength() {
        val random = Random(88)
        for (width in listOf(32, 128)) {
            val allBits = BigInteger.ONE.shiftLeft(width).subtract(BigInteger.ONE)
            for (bits in 0..width) {
                val hostBits = width - bits
                val mask = allBits.shiftRight(hostBits).shiftLeft(hostBits)
                for (otherBits in 0..width) {
                    val prefix = Prefix(BigInteger(width, random), bits, width)
                    val matching = prefix.network.or(BigInteger(hostBits, random))
                    for (address in listOf(matching, BigInteger(width, random))) {
                        val other = Prefix(address, otherBits, width)
                        val expected = bits <= otherBits && other.network.and(mask) == prefix.network
                        assertEquals("$prefix contains $other", expected, prefix.contains(other))
                    }
                }
            }
        }
    }
}
