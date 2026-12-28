package com.muunkk.connectanytime

import android.net.Network
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [29, 35])
class UnderlyingNetworkWritesTest {
    private val wifi = ShadowNetwork.newInstance(42)
    private val other = ShadowNetwork.newInstance(76)
    private val calls = mutableListOf<List<Network>>()
    private var success = true
    private val writes = UnderlyingNetworkWrites {
        calls.add(it.toList())
        success
    }

    @Test fun onlyMatchingNetworkAndIdentityAreSkipped() {
        val id = "42,wlan0,[192.168.1.1]"
        writes.update(wifi, id)
        repeat(120) { writes.update(ShadowNetwork.newInstance(42), id) }
        val changedGateway = "42,wlan0,[192.168.1.2]"
        writes.update(wifi, changedGateway)
        writes.update(other, changedGateway)
        assertEquals(listOf(listOf(wifi), listOf(wifi), listOf(other)), calls)
    }

    @Test fun failureInvalidatesPreviousSuccessAndRetriesUntilAccepted() {
        writes.update(wifi, "a")
        success = false
        writes.update(other, "b")
        writes.update(wifi, "a")
        success = true
        writes.update(wifi, "a")
        writes.update(wifi, "a")
        assertEquals(listOf(listOf(wifi), listOf(other), listOf(wifi), listOf(wifi)), calls)
    }

    @Test fun lossRestoreAndInterfaceOrWatchResetForceWrites() {
        writes.update(wifi, "a")
        writes.update(null, "offline")
        writes.update(wifi, "a")
        writes.reset()
        writes.update(wifi, "a")
        assertEquals(listOf(listOf(wifi), emptyList(), listOf(wifi), listOf(wifi)), calls)
    }
}
