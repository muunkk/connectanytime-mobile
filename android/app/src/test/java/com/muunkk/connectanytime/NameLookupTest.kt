package com.muunkk.connectanytime

import android.net.Network
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNetwork

/** DNS is a stub: nothing leaves the machine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], shadows = [NameLookupTest.Dns::class])
class NameLookupTest {
    @Implements(Network::class)
    class Dns : ShadowNetwork() {
        companion object { val asked = AtomicInteger(); @Volatile var answer: () -> Array<InetAddress> = { emptyArray() } }
        @Implementation fun getAllByName(host: String): Array<InetAddress> { asked.incrementAndGet(); return answer() }
    }
    private val network = ShadowNetwork.newInstance(42)
    private val loopback = arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    /** Whether a lookup called back, once its thread is done. */
    private fun answers(lookup: NameLookup): Boolean {
        val done = CountDownLatch(1); var called = false
        val answer = Dns.answer
        Dns.answer = { try { answer() } finally { done.countDown() } }
        lookup.start(network, "example.invalid") { called = true }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        Thread.getAllStackTraces().keys.filter { it.name == "connectanytime.lookup" }.forEach { it.join(5_000) }
        Dns.answer = answer
        return called
    }

    @Test fun onlyAnAnswerCounts() {
        val lookup = NameLookup()
        for (failure in listOf(UnknownHostException(), SecurityException())) { Dns.answer = { throw failure }; assertFalse(answers(lookup)) }
        Dns.answer = { emptyArray() }; assertFalse(answers(lookup))
        Dns.answer = { loopback }; assertTrue(answers(lookup))
    }

    @Test fun aStalledLookupDoesNotBlockOrPileUp() {
        val lookup = NameLookup(); val gate = CountDownLatch(1); val started = CountDownLatch(1); val answered = CountDownLatch(1)
        val before = Dns.asked.get()
        Dns.answer = { started.countDown(); gate.await(5, TimeUnit.SECONDS); loopback }
        lookup.start(network, "example.invalid", answered::countDown)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        repeat(20) { lookup.start(network, "example.invalid") { fail("a second lookup") } }
        assertEquals(1, answered.count)
        gate.countDown()
        assertTrue(answered.await(5, TimeUnit.SECONDS))
        assertEquals(1, Dns.asked.get() - before)
    }
}
