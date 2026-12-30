package com.muunkk.connectanytime

import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** The phone's interfaces as one scan found them. On Android each NetworkInterface lookup is a full scan. */
internal interface InterfaceScan {
    /** The interface that has [address], as NetworkInterface.getByInetAddress. */
    fun nameOf(address: InetAddress): String?
    /** Whether [name] has exactly this address and prefix, and is up now. */
    fun has(name: String, address: InetAddress, prefix: Int): Boolean
}

internal object PhoneInterfaces {
    private val shared = SharedScan { read() }
    fun scan(): InterfaceScan = shared.get()

    private fun read(): InterfaceScan {
        val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        return object : InterfaceScan {
            override fun nameOf(address: InetAddress) =
                all.firstOrNull { iface -> iface.inetAddresses.asSequence().any { it == address } }?.name
            override fun has(name: String, address: InetAddress, prefix: Int) =
                all.firstOrNull { it.name == name }?.let { iface -> iface.isUp && iface.interfaceAddresses.any {
                    it.address == address && it.networkPrefixLength.toInt() == prefix } } == true
        }
    }
}

/**
 * Lets callers that ask at the same time share one [load].
 * A caller only gets a scan that started after it asked, and no result is kept for later callers.
 */
internal class SharedScan<T>(private val load: () -> T) {
    private val scanning = Any()
    private var next: FutureTask<T>? = null

    fun get(): T {
        var first = false
        val scan = synchronized(this) {
            next ?: FutureTask { synchronized(this) { next = null }; load() }.also { next = it; first = true }
        }
        // The first to ask waits out a scan already running, which is too old for it, then scans.
        if (first) synchronized(scanning) { scan.run() }
        return try { scan.get() } catch (e: ExecutionException) {
            // A failed scan answers nobody. It fails one check, as it would alone; the others scan for themselves.
            if (first) throw e.cause ?: e else load()
        }
    }
}
