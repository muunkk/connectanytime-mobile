@file:Suppress("DEPRECATION")
package com.muunkk.connectanytime

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.ProviderException
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.time.Duration
import java.util.Collections
import java.util.Date
import java.util.PriorityQueue
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowVpnService

/** The real service and the real encrypted Store, in virtual time: JNI, the tunnel, the Keystore and
 *  the network list are stand-ins. The service's queue has its own thread, but only one of it and
 *  the test runs at a time: a call or pause that takes time hands over to the test until then.
 *  Nothing here waits for real time or leaves the machine. */
internal class StartWorld {
    enum class Server { Up, Dead, Silent, Refuses }
    data class Try(val at: Long, val network: Boolean, val result: Int)
    private class Item(val at: Long, val order: Long, val queued: Boolean, val run: () -> Unit)

    private val items = PriorityQueue<Item>(compareBy({ it.at }, { it.order }))
    private var order = 0L
    private val began = SystemClock.uptimeMillis()
    /** Since this world began. */
    val now get() = SystemClock.uptimeMillis() - began
    val app: ConnectApp = ApplicationProvider.getApplicationContext()

    var network = true
    var server = Server.Up
    /** Whether this app holds the phone's VPN. */
    var held = true
    /** How many of the next Keystore reads fail. */
    var keystoreFails = 0
    var keystoreReads = 0

    val tries = ArrayList<Try>()
    val logins = ArrayList<Long>()
    val states = ArrayList<Pair<Long, VpnState>>()
    /** Timers of the service that ran. */
    var timers = 0
    var physical: NetworkCallback? = null
    var vpns: NetworkCallback? = null

    val endRun = LinkedBlockingQueue<Int>()
    @Volatile var running = false
    var starting = false
    val started = Semaphore(0)
    private val reported = Semaphore(0)
    var link: NativeBridge.Callbacks? = null
    private var runs = 0
    var cancelled = false
    private var queue: VirtualQueue? = null
    var controller: ServiceController<ConnectVpnService>? = null
    val service get() = controller!!.get()
    private var startId = 0

    init {
        world = this
        Security.removeProvider(Keys.NAME)
        Security.addProvider(Keys())
        ConnectApp.mutableState.value = VpnState()
        app.log.clear()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        app.store.prefs.edit().clear().putString("user", "demo").putString("server", "192.0.2.1").commit()
        app.store.savePassword("stub")
        saveSession()
        keystoreReads = 0
    }
    fun saveSession() = app.store.saveSession(SavedSession("192.0.2.1", "demo", "https://192.0.2.1/", "saved", "192.0.2.1", "192.0.2.1"), 1L)
    fun close() {
        controller?.destroy()
        advance(1); advance(1)
        if (controller != null) kill()
        Security.removeProvider(Keys.NAME)
    }

    @Synchronized fun add(delay: Long, queued: Boolean, run: () -> Unit) {
        items.add(Item(now + delay, order++, queued, run))
        if (Thread.currentThread().name == "connectanytime.openconnect") reported.release()
    }
    /** The next item due by [until]. The queue's own wait while it's busy: nothing else of it runs. */
    @Synchronized private fun next(until: Long, queued: Boolean): Item? =
        items.filter { it.at <= until && (queued || !it.queued) }.minWithOrNull(compareBy({ it.at }, { it.order }))
    private fun advanceTo(at: Long) { if (at > now) ShadowSystemClock.advanceBy(Duration.ofMillis(at - now)) }
    private fun note() {
        shadowOf(Looper.getMainLooper()).idle()
        val state = ConnectApp.state.value
        if (states.lastOrNull()?.second != state) states.add(now to state)
    }
    /** Runs what's due in the next [ms]. */
    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val wait = queue?.wait
            val item = next(end, queued = wait == null)
            if (wait != null && (wait.done() || wait.until <= minOf(end, item?.at ?: Long.MAX_VALUE))) {
                if (!wait.done()) advanceTo(wait.until)
                queue!!.resume()
            } else {
                if (item == null) break
                synchronized(this) { items.remove(item) }
                advanceTo(item.at)
                if (item.queued) queue!!.work(item.run) else item.run()
            }
            if (starting && queue?.wait == null) { starting = false; check(started.tryAcquire(20, TimeUnit.SECONDS)) { "no run" } }
            note()
        }
        advanceTo(end); note()
    }
    /** On the queue's thread: takes [ms], or until [done]. */
    fun busy(ms: Long, done: () -> Boolean) { if (ms > 0 && !done()) queue!!.park(Wait(now + ms, done)) }
    class Wait(val until: Long, val done: () -> Boolean)
    /** The process it ran in is gone. Not an Exception, so the service can't handle it. */
    private class Killed : Error()
    /** Something the phone or the user does in [ms], also while the queue is busy. */
    fun later(ms: Long, run: () -> Unit) = add(ms, false, run)

    // ---- The phone and its user.
    /** [action] null: Android re-creates the service after its process was killed. */
    fun start(action: String?) {
        controller = Robolectric.buildService(ConnectVpnService::class.java).create()
        ConnectVpnService::class.java.getDeclaredField("queue").apply { isAccessible = true }.run {
            (get(service) as ExecutorService).shutdownNow()
            set(service, VirtualQueue().also { queue = it })
        }
        send(action)
        advance(0)
    }
    fun send(action: String?) = service.onStartCommand(action?.let(::Intent), 0, ++startId)
    /** The process dies: no onDestroy, and what it was doing is gone. */
    fun kill() {
        if (running) { running = false; runs++; endRun.put(-4); check(reported.tryAcquire(20, TimeUnit.SECONDS)) }
        synchronized(this) { items.removeAll { it.queued } }
        queue?.kill(); queue = null; starting = false
        // A dead process hears of nothing.
        runCatching {
            val watch = ConnectVpnService::class.java.getDeclaredField("startWatch").apply { isAccessible = true }.get(service)
            watch?.javaClass?.getDeclaredMethod("close")?.apply { isAccessible = true }?.invoke(watch)
        }
        physical = null; vpns = null; cancelled = false
        shadowOf(app.getSystemService(NotificationManager::class.java)).run { app.getSystemService(NotificationManager::class.java).cancelAll() }
        ConnectApp.mutableState.value = VpnState()
        controller = null
    }
    fun network(up: Boolean) {
        if (network == up) return
        network = up
        if (up) physical?.let(::tell) else physical?.onLost(NET)
        if (!up && running) endRunIn(EARLY_END)
    }
    fun stayConnected(on: Boolean) { app.store.prefs.edit().putBoolean("stayConnected", on).commit() }
    fun otherVpn() { held = false; vpns?.onAvailable(OTHER) }
    val connected get() = ConnectApp.state.value.connected
    val up get() = connected && running
    val status get() = ConnectApp.state.value.status
    val error get() = ConnectApp.state.value.error
    /** A call to the server is waiting for its answer. */
    var calling = false
    val stopped get() = shadowOf(service).isStoppedBySelf
    fun log() = app.log.state.value.map { it.drop(15) }
    fun notification(id: Int): Pair<String, String>? = app.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.id == id }?.notification?.extras?.let { "${it.getCharSequence(Notification.EXTRA_TITLE)}" to "${it.getCharSequence(Notification.EXTRA_TEXT)}" }

    // ---- OpenConnect.
    val reachable get() = network && server == Server.Up
    fun endRun(result: Int) {
        if (!running) return
        running = false; runs++
        endRun.put(result)
        check(reported.tryAcquire(20, TimeUnit.SECONDS))
    }
    fun endRunIn(ms: Long) { val id = runs; later(ms) { if (id == runs) endRun(-110) } }
    /** A call that gets [answer], or no answer for [silence]. */
    fun call(silence: Long, answer: () -> Int): Int {
        cancelled = false
        if (network && server == Server.Silent) { calling = true; try { busy(silence) { cancelled } } finally { calling = false } }
        return if (!network || cancelled || server == Server.Dead || server == Server.Silent) NativeBridge.UNREACHABLE else answer()
    }

    inner class VirtualQueue : AbstractExecutorService(), ScheduledExecutorService {
        private var dead = false
        private var shut = false
        /** What its thread is waiting for in the middle of a task, or null. */
        @Volatile var wait: Wait? = null
        private val tasks = LinkedBlockingQueue<() -> Unit>()
        private val go = Semaphore(0)
        private val handedOver = Semaphore(0)
        @Volatile private var failure: Throwable? = null
        private val thread = Thread({
            try { while (true) { tasks.take()(); handedOver.release() } }
            catch (_: Killed) { handedOver.release() }
            catch (e: Throwable) { failure = e; handedOver.release() }
        }, "test.queue").apply { isDaemon = true; start() }
        private fun untilHandedOver() {
            check(handedOver.tryAcquire(60, TimeUnit.SECONDS)) { "stuck: ${thread.stackTrace.take(12)}" }
            failure?.let { throw AssertionError(it) }
        }
        fun work(task: () -> Unit) { tasks.put(task); untilHandedOver() }
        fun resume() { wait = null; go.release(); untilHandedOver() }
        fun park(w: Wait) { wait = w; handedOver.release(); go.acquireUninterruptibly(); if (dead) throw Killed() }
        fun kill() { dead = true; if (wait != null) resume() else work { throw Killed() } }
        inner class Job<T>(call: Callable<T>, var at: Long, val every: Long?) : FutureTask<T>(call), ScheduledFuture<T> {
            fun go() {
                if (isCancelled) return
                timers++
                if (every == null) return run()
                if (runAndReset() && !shut) { at = now + every; put(every, ::go) }
            }
            override fun getDelay(unit: TimeUnit) = unit.convert(at - now, TimeUnit.MILLISECONDS)
            override fun compareTo(other: Delayed) = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
        }
        private fun put(delay: Long, run: () -> Unit) = add(delay, true) { if (!dead) run() }
        private fun <T> job(call: Callable<T>, delay: Long, every: Long?) = Job(call, now + delay, every).also { put(delay, it::go) }
        override fun execute(command: Runnable) = put(0, command::run)
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit) = job({ command.run() }, unit.toMillis(delay), null)
        override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit) = job(callable, unit.toMillis(delay), null)
        override fun scheduleWithFixedDelay(command: Runnable, initial: Long, delay: Long, unit: TimeUnit) =
            job({ command.run() }, unit.toMillis(initial), unit.toMillis(delay))
        override fun scheduleAtFixedRate(command: Runnable, initial: Long, period: Long, unit: TimeUnit) = scheduleWithFixedDelay(command, initial, period, unit)
        override fun shutdown() { shut = true }
        override fun shutdownNow() = emptyList<Runnable>().also { shut = true }
        override fun isShutdown() = shut
        override fun isTerminated() = shut
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = shut
    }

    // ---- Stand-ins.
    @Implements(VpnService::class)
    open class Vpn : ShadowVpnService() {
        @Implementation fun protect(socket: Int) = world.held
        @Implementation fun protect(socket: DatagramSocket) = world.held
    }
    @Implements(ConnectVpnService::class, isInAndroidSdk = false)
    class Service : Vpn() {
        @RealObject lateinit var service: ConnectVpnService
        private fun stopping() = try {
            ConnectVpnService::class.java.getDeclaredMethod("checkNotStopping").apply { isAccessible = true }.invoke(service); null
        } catch (e: java.lang.reflect.InvocationTargetException) { e.targetException }
        @Implementation fun pause(ms: Long) { world.busy(ms) { stopping() != null }; stopping()?.let { throw it } }
    }

    @Implements(NativeBridge::class, isInAndroidSdk = false)
    class Bridge {
        companion object { @JvmStatic @Implementation fun __staticInitializer__() {} }
        private var created = 0L
        @Implementation fun setNetwork(handle: Long) {}
        @Implementation fun create(s: ByteArray, u: ByteArray, p: ByteArray, cb: NativeBridge.Callbacks): Long { world.link = cb; return ++created }
        @Implementation fun abortBeforePassword(handle: Long) = true
        @Implementation fun connect(handle: Long): Int = world.run {
            val at = now
            call(20_000) { logins.add(at); server = Server.Up; 0 }.also { starting = it == 0 }
        }
        @Implementation fun resume(handle: Long, saved: Array<String>): Int = world.run {
            val at = now; val network = network
            call(30_000) { if (server == Server.Refuses) NativeBridge.SESSION_ENDED else 0 }.also { tries.add(Try(at, network, it)); starting = it == 0 }
        }
        @Implementation fun error(handle: Long) = "unreachable"
        @Implementation fun saved(handle: Long) = arrayOf("https://192.0.2.1/", "saved", "192.0.2.1", "192.0.2.1", "")
        @Implementation fun config(handle: Long) =
            arrayOf("192.0.2.9", "255.255.255.0", "", "192.0.2.1", "", "", "", "192.0.2.1", "", "", "", "1300")
        @Implementation fun run(handle: Long, fd: Int): Int { val w = world; w.running = true; w.started.release(); return w.endRun.take() }
        @Implementation fun command(handle: Long, command: Int) {
            val w = world
            if (!w.running) { if (command != NativeBridge.RECONNECT) w.cancelled = true }
            else if (command != NativeBridge.RECONNECT) w.later(0) { w.endRun(-4) }
            else if (w.reachable) w.link!!.onEvent(NativeBridge.RECONNECTED, config(handle))
            else w.endRunIn(EARLY_END)
        }
        @Implementation fun free(handle: Long) { if (!world.running) world.starting = false }
    }

    @Implements(VpnService.Builder::class)
    class Tun {
        @RealObject lateinit var self: VpnService.Builder
        @Implementation fun addRoute(a: InetAddress, n: Int) = self
        @Implementation fun addRoute(a: String, n: Int) = self
        @Implementation fun addAddress(a: InetAddress, n: Int) = self
        @Implementation fun addAddress(a: String, n: Int) = self
        @Implementation fun addDnsServer(a: String) = self
        @Implementation fun establish(): ParcelFileDescriptor? =
            if (world.held) ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_WRITE) else null
    }

    @Implements(ConnectivityManager::class)
    class Networks : ShadowConnectivityManager() {
        private fun listen(callback: NetworkCallback) { world.physical = callback; if (world.network) tell(callback) }
        @Implementation(minSdk = 31) override fun registerBestMatchingNetworkCallback(r: NetworkRequest, c: NetworkCallback, h: Handler) = listen(c)
        @Implementation override fun requestNetwork(r: NetworkRequest, c: NetworkCallback) = listen(c)
        @Implementation override fun registerNetworkCallback(r: NetworkRequest, c: NetworkCallback) {
            check(r.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && !r.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
            world.vpns = c
        }
        @Implementation override fun unregisterNetworkCallback(c: NetworkCallback) = world.run {
            if (physical === c) physical = null
            if (vpns === c) vpns = null
        }
        @Implementation override fun getActiveNetwork(): Network? = NET.takeIf { world.network }
        @Implementation override fun getAllNetworks(): Array<Network> = listOfNotNull(NET.takeIf { world.network }).toTypedArray()
        @Implementation override fun getNetworkCapabilities(network: Network?): NetworkCapabilities? = if (network != NET || !world.network) null
            else ShadowNetworkCapabilities.newInstance().apply {
                shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                for (c in listOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_VPN, NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    shadowOf(this).addCapability(c)
            }
    }

    /** Stands in for AndroidKeyStore, which the JVM lacks, so that [Store] really encrypts. */
    class Keys : Provider(NAME, 1.0, "test") {
        init { put("KeyStore.$NAME", Spi::class.java.name); put("KeyGenerator.AES", Generator::class.java.name) }
        companion object { const val NAME = "AndroidKeyStore"; val keys = HashMap<String, SecretKey>() }
        class Spi : KeyStoreSpi() {
            override fun engineGetKey(alias: String, password: CharArray?): Key? {
                world.keystoreReads++
                if (world.keystoreFails > 0) { world.keystoreFails--; throw ProviderException("Keystore busy") }
                return keys[alias]
            }
            override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) {}
            override fun engineDeleteEntry(alias: String) { keys.remove(alias) }
            override fun engineContainsAlias(alias: String) = alias in keys
            override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
            override fun engineGetCertificate(alias: String): Certificate? = null
            override fun engineGetCreationDate(alias: String): Date? = null
            override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<Certificate>?) {}
            override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>?) {}
            override fun engineSetCertificateEntry(alias: String, certificate: Certificate) {}
            override fun engineAliases() = Collections.enumeration(keys.keys)
            override fun engineSize() = keys.size
            override fun engineIsKeyEntry(alias: String) = alias in keys
            override fun engineIsCertificateEntry(alias: String) = false
            override fun engineGetCertificateAlias(certificate: Certificate): String? = null
            override fun engineStore(stream: java.io.OutputStream?, password: CharArray?) {}
        }
        class Generator : KeyGeneratorSpi() {
            override fun engineInit(random: SecureRandom?) {}
            override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {}
            override fun engineInit(size: Int, random: SecureRandom?) {}
            override fun engineGenerateKey(): SecretKey =
                SecretKeySpec(ByteArray(16).also { SecureRandom().nextBytes(it) }, "AES").also { keys["connectanytime"] = it }
        }
    }

    companion object {
        lateinit var world: StartWorld
        /** When OpenConnect gives up retrying a running VPN by itself. */
        private const val EARLY_END = 1_800_000L
        private val NET: Network by lazy { ShadowNetwork.newInstance(42) }
        private val OTHER: Network by lazy { ShadowNetwork.newInstance(43) }
        private fun tell(c: NetworkCallback) { c.onAvailable(NET); c.onLinkPropertiesChanged(NET, LinkProperties()) }
    }
}
