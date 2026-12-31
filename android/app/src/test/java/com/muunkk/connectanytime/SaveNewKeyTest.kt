package com.muunkk.connectanytime

import android.content.Intent
import android.net.VpnService
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.ProviderException
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject

/** The real service and Store, with stand-ins for JNI, the tunnel and Android's Keystore. A
 *  reconnect hands the server a new session key, and OpenConnect asks for it to be saved
 *  first. The app can be killed at any moment after that, with only the disk left. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ConnectApp::class, sdk = [35], shadows = [SaveNewKeyTest.Bridge::class, SaveNewKeyTest.Tun::class])
class SaveNewKeyTest {
    @Implements(NativeBridge::class, isInAndroidSdk = false)
    class Bridge {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
            lateinit var callbacks: NativeBridge.Callbacks
            @Volatile var cookie = ""
            @Volatile var candidate = ""
            var logins = 0
            val end = LinkedBlockingQueue<Int>()
        }
        @Implementation fun setNetwork(handle: Long) {}
        @Implementation fun create(s: ByteArray, u: ByteArray, p: ByteArray, cb: NativeBridge.Callbacks): Long { callbacks = cb; return 1 }
        @Implementation fun connect(handle: Long): Int { logins++; return 0 }
        @Implementation fun error(handle: Long) = ""
        @Implementation fun saved(handle: Long) = arrayOf("https://192.0.2.1/", cookie, "gateway", "192.0.2.1", candidate)
        @Implementation fun config(handle: Long) = arrayOf("192.0.2.9", "255.255.255.0", "", "", "", "", "", "192.0.2.1", "", "", "", "1300")
        @Implementation fun run(handle: Long, fd: Int): Int = end.take()
        @Implementation fun abortBeforePassword(handle: Long) = false
        @Implementation fun command(handle: Long, command: Int) { if (command != NativeBridge.RECONNECT) end.offer(-4) }
        @Implementation fun free(handle: Long) {}
    }
    @Implements(VpnService.Builder::class)
    class Tun {
        @RealObject lateinit var self: VpnService.Builder
        @Implementation fun addRoute(a: InetAddress, n: Int) = self
        @Implementation fun addRoute(a: String, n: Int) = self
        @Implementation fun addAddress(a: String, n: Int) = self
        @Implementation fun establish(): ParcelFileDescriptor? = ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_WRITE)
    }

    /** Android's Keystore, which can be stuck ([gate]) or failing. The encryption is real. */
    object Keystore {
        @Volatile var gate = CountDownLatch(0)
        @Volatile var failing = false
        @Volatile var key: SecretKey? = null
        fun use(): SecretKey? { gate.await(); if (failing) throw ProviderException("busy"); return key }
    }
    class FakeProvider : Provider("AndroidKeyStore", 1.0, "stand-in") {
        init { put("KeyStore.AndroidKeyStore", KeyStoreImpl::class.java.name); put("KeyGenerator.AES", Generator::class.java.name) }
    }
    class Generator : KeyGeneratorSpi() {
        override fun engineInit(r: SecureRandom?) {}
        override fun engineInit(p: AlgorithmParameterSpec?, r: SecureRandom?) {}
        override fun engineInit(n: Int, r: SecureRandom?) {}
        override fun engineGenerateKey(): SecretKey = SecretKeySpec(ByteArray(16) { it.toByte() }, "AES").also { Keystore.key = it }
    }
    class KeyStoreImpl : KeyStoreSpi() {
        override fun engineGetKey(a: String, p: CharArray?): Key? = Keystore.use()
        override fun engineLoad(s: InputStream?, p: CharArray?) {}
        override fun engineStore(s: OutputStream?, p: CharArray?) {}
        override fun engineDeleteEntry(a: String) { Keystore.key = null }
        override fun engineContainsAlias(a: String) = Keystore.key != null
        override fun engineGetCertificateChain(a: String): Array<Certificate>? = null
        override fun engineGetCertificate(a: String): Certificate? = null
        override fun engineGetCreationDate(a: String) = null
        override fun engineSetKeyEntry(a: String, k: Key, p: CharArray?, c: Array<Certificate>?) {}
        override fun engineSetKeyEntry(a: String, k: ByteArray, c: Array<Certificate>?) {}
        override fun engineSetCertificateEntry(a: String, c: Certificate) {}
        override fun engineAliases() = Collections.emptyEnumeration<String>()
        override fun engineSize() = 1
        override fun engineIsKeyEntry(a: String) = true
        override fun engineIsCertificateEntry(a: String) = false
        override fun engineGetCertificateAlias(c: Certificate) = null
    }

    private val app get() = ApplicationProvider.getApplicationContext<ConnectApp>()
    private lateinit var service: ServiceController<ConnectVpnService>
    /** What a new process would find. */
    private fun disk() = Store(app).session()?.let { it.cookie to it.candidate }

    @Before fun connect() {
        Security.addProvider(FakeProvider())
        Keystore.gate = CountDownLatch(0); Keystore.failing = false
        Bridge.end.clear(); Bridge.logins = 0; Bridge.cookie = "key1"; Bridge.candidate = ""
        app.store.prefs.edit().clear().putString("user", "demo").putString("server", "192.0.2.1").commit()
        app.store.savePassword("stub")
        service = Robolectric.buildService(ConnectVpnService::class.java).create()
        command(ConnectVpnService.CONNECT)
        waitFor("connected") { ConnectApp.state.value.connected }
        assertEquals("key1" to "", disk())
    }
    @After fun stop() {
        Keystore.gate.countDown(); Keystore.failing = false
        service.destroy()
        waitFor("stopped") { !ConnectApp.state.value.busy }
        Security.removeProvider("AndroidKeyStore")
    }
    private fun command(action: String) { service.get().onStartCommand(Intent(action), 0, 1) }
    private fun waitFor(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!done()) { check(System.nanoTime() < end) { "not $what" }; shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(2) }
    }
    /** OpenConnect's thread, about to send [candidate]. Returns (saved, how long it waited). */
    private fun reconnectWith(cookie: String, candidate: String): CompletableFuture<Pair<Boolean, Long>> {
        Bridge.cookie = cookie; Bridge.candidate = candidate
        val start = System.nanoTime()
        return CompletableFuture.supplyAsync { Bridge.callbacks.saveNewKey() to (System.nanoTime() - start) / 1_000_000 }
    }
    private fun <T> CompletableFuture<T>.soon() = get(10, TimeUnit.SECONDS)

    @Test fun theNewKeyIsOnDiskBesideTheAcceptedOneBeforeTheRequestGoes() {
        val loginAt = app.store.loginAt
        assertTrue(reconnectWith("key1", "key2").soon().first)
        assertEquals("key1" to "key2", disk())
        // Its answer never came to be saved, and the next reconnect has another new key.
        assertTrue(reconnectWith("key2", "key3").soon().first)
        assertEquals("key2" to "key3", disk())
        assertEquals(SavedSession("192.0.2.1", "demo", "https://192.0.2.1/", "key2", "gateway", "192.0.2.1", "key3"), Store(app).session())
        assertEquals(loginAt, app.store.loginAt)
        assertEquals(1, Bridge.logins)
    }

    @Test fun aStuckKeystoreHoldsUpOneReconnectForASecondAndNoStopAtAll() {
        Keystore.gate = CountDownLatch(1)
        val (saved, waited) = reconnectWith("key1", "key2").soon()
        assertFalse(saved)
        assertTrue("$waited ms", waited in 900..2_500)
        val (again, next) = reconnectWith("key1", "key2").soon()
        assertFalse(again)
        assertTrue("$next ms", next < 500)
        // Disconnect runs on the main thread, and a late save can't undo it.
        val start = System.nanoTime()
        command(ConnectVpnService.DISCONNECT)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 500)
        assertFalse(app.store.hasSession)
        waitFor("stopped") { !ConnectApp.state.value.busy }
        // It did without the Keystore, and nothing is left that would clear the session again.
        Keystore.gate.countDown()
        Thread.sleep(200)
        assertFalse(app.store.hasSession)
        assertEquals(0L, app.store.loginAt)
    }

    @Test fun aSaveThatIsOnlyLateStillReachesTheDisk() {
        Keystore.gate = CountDownLatch(1)
        assertFalse(reconnectWith("key1", "key2").soon().first)
        Keystore.gate.countDown()
        waitFor("saved") { disk() == "key1" to "key2" }
    }

    @Test fun aLateSaveNeverReplacesANewerSession() {
        val stuck = CountDownLatch(1)
        Keystore.gate = stuck
        assertFalse(reconnectWith("key1", "key2").soon().first)
        // Only that call is stuck. The answer comes, and the service saves it meanwhile.
        Keystore.gate = CountDownLatch(0)
        Bridge.cookie = "key2"; Bridge.candidate = ""
        Bridge.callbacks.onEvent(NativeBridge.RECONNECTED, null)
        waitFor("saved") { disk() == "key2" to "" }
        stuck.countDown()
        Thread.sleep(200)
        assertEquals("key2" to "", disk())
    }

    @Test fun aSaveThatFailsKeepsTheOldSessionAndTheRetrySavesIt() {
        Keystore.failing = true
        assertFalse(reconnectWith("key1", "key2").soon().first)
        Keystore.failing = false
        assertEquals("key1" to "", disk())
        assertTrue(reconnectWith("key1", "key2").soon().first)
        assertEquals("key1" to "key2", disk())
        assertFalse(app.log.state.value.any { "key1" in it || "key2" in it })
    }

    /** A start that goes on without its first save still has to leave the right server for a rejoin. */
    @Test fun aNewKeySavedAfterAFailedSaveKeepsTheServersNameAndAddress() {
        val rejoined = Store(app).session()!!.copy(dnsName = "gateway2", ip = "192.0.2.2")
        val save = ConnectVpnService::class.java.getDeclaredMethod("saveSession", SavedSession::class.java, Boolean::class.javaPrimitiveType)
        save.isAccessible = true
        Keystore.failing = true
        val failure = assertThrows(InvocationTargetException::class.java) { save.invoke(service.get(), rejoined, false) }
        assertTrue("${failure.cause}", failure.cause is ProviderException)
        Keystore.failing = false
        assertTrue(reconnectWith("key1", "key2").soon().first)
        assertEquals(rejoined.copy(candidate = "key2"), Store(app).session())
    }

    @Test fun aRunThatHasEndedSavesNothing() {
        val old = Bridge.callbacks
        command(ConnectVpnService.DISCONNECT)
        waitFor("stopped") { !ConnectApp.state.value.busy }
        Bridge.cookie = "other"
        command(ConnectVpnService.CONNECT)
        waitFor("connected again") { ConnectApp.state.value.connected }
        Bridge.candidate = "stale"
        CompletableFuture.supplyAsync { old.saveNewKey() }.soon()
        assertEquals("other" to "", disk())
    }

    @Test fun boundedSavePassesOnWhatTheSaveThrew() {
        val save = BoundedSave(waitMs = 100)
        assertThrows(ProviderException::class.java) { save.run { throw ProviderException("busy") } }
        val stuck = CountDownLatch(1)
        assertThrows(TimeoutException::class.java) { save.run { stuck.await() } }
        stuck.countDown()
        var ran = false
        waitFor("free") { runCatching { save.run { ran = true } }.isSuccess }
        assertTrue(ran)
    }
}
