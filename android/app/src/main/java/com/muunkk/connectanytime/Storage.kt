package com.muunkk.connectanytime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** [cookie] carries the STRAP key the server last accepted. [candidate] ("" if none)
 *  carries a newer key a reconnect presented without hearing back: try it only when
 *  [cookie] is refused. */
data class SavedSession(val server: String, val user: String, val url: String, val cookie: String, val dnsName: String, val ip: String,
                        val candidate: String = "") {
    fun native() = arrayOf(url, cookie, dnsName, ip)
    fun candidateNative() = arrayOf(url, candidate, dnsName, ip)
    fun json(): String = JSONObject().put("server", server).put("user", user).put("url", url).put("cookie", cookie)
        .put("dnsName", dnsName).put("ip", ip).put("candidate", candidate).toString()
    companion object {
        /** Sessions saved before 0.1.4 have no candidate. */
        fun fromJson(text: String) = JSONObject(text).let { j ->
            SavedSession(j.getString("server"), j.getString("user"), j.getString("url"), j.getString("cookie"),
                j.getString("dnsName"), j.getString("ip"), j.optString("candidate", ""))
        }
    }
    // Deliberately no credential-bearing toString (including crash diagnostics).
    override fun toString() = "SavedSession([private])"
}
enum class ProxySetup { Manual, Automatic }

class Store(private val context: Context) {
    val prefs = context.getSharedPreferences("connectanytime", Context.MODE_PRIVATE)
    var user: String
        get() = prefs.getString("user", "")!!
        set(v) { prefs.edit().putString("user", v.trim()).apply() }
    var server: String
        get() = prefs.getString("server", "vpn.shanghai.nyu.edu")!!
        set(v) { prefs.edit().putString("server", v.trim()).apply() }
    /** Whether sharing has ever been up, so the Mac may still have its proxies set. */
    var sharedBefore: Boolean
        get() = prefs.getBoolean("sharedBefore", false)
        set(v) { prefs.edit().putBoolean("sharedBefore", v).apply() }
    /** Hotspot sharing was turned on in the app, where its warning is shown: the widget may then flip it directly. */
    var hotspotExplained: Boolean
        get() = prefs.getBoolean("hotspotExplained", false)
        set(v) { prefs.edit().putBoolean("hotspotExplained", v).apply() }
    /** Whether the hotspot has shared, so an iPhone may still have the proxy set. */
    var sharedHotspotBefore: Boolean
        get() = prefs.getBoolean("sharedHotspotBefore", false)
        set(v) { prefs.edit().putBoolean("sharedHotspotBefore", v).apply() }
    /** Share over USB tethering. The key predates hotspot sharing, which has its own. */
    var shareWithTether: Boolean
        get() = prefs.getBoolean("shareWithTether", false)
        set(v) { prefs.edit().putBoolean("shareWithTether", v).apply() }
    /** Share over the Wi-Fi hotspot, where anyone who joins can use it: separate, and off by default. */
    var shareOverHotspot: Boolean
        get() = prefs.getBoolean("shareOverHotspot", false)
        set(v) { prefs.edit().putBoolean("shareOverHotspot", v).apply() }
    var proxySetup: ProxySetup
        get() = runCatching { ProxySetup.valueOf(prefs.getString("proxySetup", null).orEmpty()) }.getOrDefault(ProxySetup.Manual)
        set(v) { prefs.edit().putString("proxySetup", v.name).apply() }
    internal var directRanges: List<Ipv4Range>
        get() = parseDirectRanges(prefs.getString("directRanges", null) ?: "192.168.68.0/22")
            ?: listOf(Ipv4Range.parse("192.168.68.0/22")!!)
        set(v) {
            val text = v.joinToString(",")
            require(parseDirectRanges(text) != null)
            prefs.edit().putString("directRanges", text).apply()
        }
    val sharing: Boolean get() = shareWithTether || shareOverHotspot
    internal fun shares(link: TetherLink) = if (link == TetherLink.Usb) shareWithTether else shareOverHotspot
    /** Check GitHub for a newer release when the app opens (Updater.checkIfDue). */
    var autoUpdate: Boolean
        get() = prefs.getBoolean("autoUpdate", true)
        set(v) { prefs.edit().putBoolean("autoUpdate", v).apply() }
    /** The last check that worked (found nothing newer, or a verified download). */
    var lastUpdateCheck: Long
        get() = prefs.getLong("lastUpdateCheck", 0)
        set(v) { prefs.edit().putLong("lastUpdateCheck", v).apply() }
    /** When a check last found nothing newer; 0 once one did. Only this says "up to date". */
    var upToDateAt: Long
        get() = prefs.getLong("upToDateAt", 0)
        set(v) { prefs.edit().putLong("upToDateAt", v).apply() }
    var feedEtag: String?
        get() = prefs.getString("feedEtag", null)
        set(v) { prefs.edit().putString("feedEtag", v).apply() }
    /** The digest of a release Android or the app refused, so it isn't downloaded again. */
    var rejectedUpdate: String?
        get() = prefs.getString("rejectedUpdate", null)
        set(v) { prefs.edit().putString("rejectedUpdate", v).apply() }
    /** Who rejected [rejectedUpdate]: Updater.REJECTED_BY_APP or REJECTED_BY_ANDROID. */
    var rejectedBy: String?
        get() = prefs.getString("rejectedBy", null)
        set(v) { prefs.edit().putString("rejectedBy", v).apply() }
    // The updater's markers are written with commit() but never throw: it shares the VPN's process.
    /** The verified download waiting to be installed, as Release.json. */
    var pendingUpdate: String?
        get() = prefs.getString("pendingUpdate", null)
        set(v) { prefs.edit().apply { if (v == null) remove("pendingUpdate") else putString("pendingUpdate", v) }.commit() }
    /** The installer session of the current attempt, or Updater.NO_SESSION. */
    var installSession: Int
        get() = prefs.getInt("installSession", Updater.NO_SESSION)
        set(v) { prefs.edit().putInt("installSession", v).commit() }
    /** The build that started an install, so the updated app can say it worked. */
    /** Clears [updatingFrom] without waiting for the disk: BootReceiver runs on the main thread. */
    fun clearUpdatingFrom() { prefs.edit().remove("updatingFrom").apply() }
    var updatingFrom: String?
        get() = prefs.getString("updatingFrom", null)
        set(v) { prefs.edit().apply { if (v == null) remove("updatingFrom") else putString("updatingFrom", v) }.commit() }
    var stayConnected: Boolean
        get() = prefs.getBoolean("stayConnected", true)
        set(v) { prefs.edit().putBoolean("stayConnected", v).apply() }
    var disconnected: Boolean
        get() = prefs.getBoolean("disconnected", false)
        set(v) { check(prefs.edit().putBoolean("disconnected", v).commit()) }
    var running: Boolean
        get() = prefs.getBoolean("running", false)
        set(v) { check(prefs.edit().putBoolean("running", v).commit()) }
    /** The boot and install the run marker was set under (see RunStamp). */
    var runStamp: String
        get() = prefs.getString("runStamp", "")!!
        set(v) { check(prefs.edit().putString("runStamp", v).commit()) }
    val hasSession get() = prefs.contains("session")
    val hasPassword get() = prefs.contains("password")
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (ks.getKey("connectanytime", null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("connectanytime", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
    /** [also] goes in the same commit, so it's saved with the value or not at all. */
    @Synchronized private fun write(name: String, value: String, also: (android.content.SharedPreferences.Editor) -> Unit = {}) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(name.toByteArray()) }
        val encrypted = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString(name, Base64.encodeToString(encrypted, Base64.NO_WRAP)).also(also).commit())
    }
    private fun read(name: String): String? {
        val value = prefs.getString(name, null) ?: return null
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        // A 12-byte nonce and a 16-byte tag at least; shorter is truncated, not a Keystore fault.
        require(bytes.size >= 28) { "Truncated ciphertext" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            updateAAD(name.toByteArray())
        }
        return cipher.doFinal(bytes.copyOfRange(12, bytes.size)).toString(Charsets.UTF_8)
    }
    fun clearPassword() { check(prefs.edit().remove("password").commit()) }
    // This key is not auth-bound; prefs are credential-encrypted and this app is
    // not direct-boot aware (API 29+). There is no locked-user/authentication
    // retry state here. Invalid keys/ciphertext are unusable saved credentials.
    @Synchronized internal fun <T> recover(name: String, reader: (String) -> String? = ::read, decode: (String) -> T): T? = try {
        reader(name)?.let(decode)
    } catch (e: Exception) {
        // Discard only what can never be read (see CredentialFailure). Anything else, such
        // as the Keystore being busy right after boot, is rethrown and the data kept, as
        // iOS leaves a Keychain item it couldn't read. Never delete the key here: a lost
        // key comes back from getKey as null, a new one is made, and the old data then
        // fails its tag check, which is handled. Deleting it on a hiccup would cost both
        // the session and the password.
        if (!CredentialFailure.isPermanent(e)) throw e
        check(prefs.edit().remove(name).apply { if (name == "session") remove("loginAt") }.commit())
        (context.applicationContext as? ConnectApp)?.log?.add(context.getString(if (name == "session") R.string.discarded_session else R.string.discarded_password))
        null
    }
    fun password(): String? = recover("password") { it }
    /** User-initiated, so a key that's present but permanently broken is replaced here
     *  (and only here): the session under the old key then fails its tag check and goes. */
    @Synchronized fun savePassword(value: String) = try {
        write("password", value)
    } catch (e: java.security.InvalidKeyException) {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("connectanytime") }
        write("password", value)
    }
    fun session(): SavedSession? = recover("session") { SavedSession.fromJson(it) }
    /** [loginAt] after a login: saved with the session in one commit, so a session never
     *  carries another login's time. Null on rejoins, which keep theirs. */
    fun saveSession(s: SavedSession, loginAt: Long? = null) =
        write("session", s.json()) { e -> loginAt?.let { e.putLong("loginAt", it) } }
    fun clearSession() { check(prefs.edit().remove("session").remove("loginAt").commit()) }
    /** When the saved session's login was (ms since the epoch), or 0: written at each login,
     *  not on rejoining, and cleared with the session. A session saved by an older version has none,
     *  so the Session section stays hidden for it. Not secret, so in plain preferences. */
    val loginAt: Long get() = prefs.getLong("loginAt", 0L)
    /** The Session section shows the time left rather than the duration. */
    var sessionShowsRemaining: Boolean
        get() = prefs.getBoolean("sessionShowsRemaining", false)
        set(v) { prefs.edit().putBoolean("sessionShowsRemaining", v).apply() }
}

/** Whether a failed read means the stored value can never be decrypted or parsed. */
object CredentialFailure {
    fun isPermanent(e: Throwable) = e is javax.crypto.AEADBadTagException ||
        e is android.security.keystore.KeyPermanentlyInvalidatedException ||
        e is IllegalArgumentException || e is org.json.JSONException
}

internal fun replaceLog(file: File, snapshot: List<String>) {
    // Replace atomically, so a killed process cannot leave a half-written log.
    val temp = File(file.parentFile, "activity.tmp")
    temp.bufferedWriter().use { writer -> snapshot.forEach { writer.write(it); writer.write(EOL) } }
    check(temp.renameTo(file))
}

internal fun appendLog(file: File, bytes: ByteArray) = FileOutputStream(file, true).use { it.write(bytes) }

private const val KEEP = 1500
/** The file may hold older lines too, until it would pass this size and is rewritten with only the kept ones. */
internal const val LOG_FILE_BYTES = 1L shl 20
/** Ends every line, including the last, so an append cut short can be told from a whole one. Versions that
 *  rewrote the file on every save wrote "\n" between lines and nothing after the last. All of them read both. */
private const val EOL = "\r\n"

/** activity.txt: new lines are appended, and the whole file is replaced when that isn't safe or it's full. */
private class LogFile(
    private val file: File,
    private val append: (File, ByteArray) -> Unit,
    private val replace: (File, List<String>) -> Unit,
    private val limit: Long,
) {
    /** The file's size, or 0 when only a full rewrite is safe. */
    private var bytes = 0L

    /** Reads back from the end only as far as the kept lines, so a longer file doesn't take longer to open. */
    fun read(): ArrayDeque<String> {
        val lines = ArrayDeque<String>()
        if (!file.exists()) return lines
        val newline = '\n'.code.toByte()
        RandomAccessFile(file, "r").use { input ->
            val size = input.length()
            var at = size
            val blockSize = 16_384L
            var data = ByteArray(minOf(size, blockSize).toInt())
            var carry = 0
            var readingTail = true
            while (at > 0 && lines.size < KEEP) {
                // The unprocessed prefix sits at the right. Grow only for a long line.
                if (carry > data.size / 2 && at > data.size - carry) {
                    val larger = ByteArray(Math.toIntExact(minOf(at + carry, data.size * 2L)))
                    data.copyInto(larger, larger.size - carry, data.size - carry)
                    data = larger
                }
                // A full buffer always grows above, so every read advances toward offset zero.
                val count = minOf(at, blockSize, (data.size - carry).toLong()).toInt()
                val start = data.size - carry - count
                at -= count
                input.seek(at)
                input.readFully(data, start, count)
                var first = start
                if (at > 0) {
                    // Search only new bytes. Keep the first LF with the preceding line.
                    while (first < start + count && data[first] != newline) first++
                    if (first == start + count) { carry += count; continue }
                    first++
                }
                var end = data.size
                if (readingTail) {
                    var lf = data.lastIndex
                    while (lf >= start && data[lf] != newline) lf--
                    // An LF at the left edge needs the previous block to identify CRLF.
                    if (at > 0 && lf == start) { carry += count; continue }
                    if (lf > start && data[lf - 1] == '\r'.code.toByte()) {
                        end = lf + 1
                        // An unfinished append requires a rewrite on the next save.
                        if (end == data.size) bytes = size
                    }
                    readingTail = false
                }
                if (first < end) {
                    val text = String(data, first, end - first, Charsets.UTF_8)
                    prependLines(text, lines)
                }
                carry = first - start
                data.copyInto(data, data.size - carry, start, first)
            }
        }
        return lines
    }

    private fun prependLines(text: String, lines: ArrayDeque<String>) {
        var end = if (text.endsWith('\n')) text.lastIndex else text.length
        while (lines.size < KEEP) {
            val lf = text.lastIndexOf('\n', end - 1)
            if (end > lf + 1 && text[end - 1] == '\r') end--
            lines.addFirst(text.substring(lf + 1, end))
            if (lf < 0) break
            end = lf
        }
    }

    /** Saves [lines], the last [added] of which aren't in the file yet. [cleared]: nothing older may stay in it. */
    fun save(lines: List<String>, added: Int, cleared: Boolean) {
        val size = bytes
        bytes = 0 // Until a write below succeeds.
        if (!cleared && added <= lines.size && size > 0 && file.length() == size) {
            val data = lines.takeLast(added).joinToString("") { it + EOL }.toByteArray()
            if (size + data.size <= limit) try {
                append(file, data)
                check(file.length() == size + data.size)
                bytes = size + data.size
                return
            } catch (_: Exception) {
                // It may have written part of a line. Replace the file.
            }
        }
        try {
            replace(file, lines)
            bytes = file.length()
        } catch (_: Exception) {
            // The next add retries the full history, including adds during this write.
            if (cleared) {
                File(file.parentFile, "activity.tmp").delete()
                file.delete()
            }
        }
    }
}

/** Single process, shared by the activity and service. One file write per burst. */
class ActivityLog internal constructor(
    context: Context,
    limit: Long = LOG_FILE_BYTES,
    append: (File, ByteArray) -> Unit = ::appendLog,
    replace: (File, List<String>) -> Unit = ::replaceLog,
) {
    private val disk = LogFile(File(context.filesDir, "activity.txt"), append, replace, limit)
    private val writes = Executors.newSingleThreadScheduledExecutor()
    private val lines = disk.read()
    private val mutable = MutableStateFlow(lines.toList())
    val state = mutable.asStateFlow()
    private var pending = false
    // Since the last snapshot for the disk.
    private var added = 0
    private var cleared = false

    // 'this' orders mutations and notifications. A collector can call flush inline,
    // so release the lines lock before publishing and never take 'this' in flush.
    @Synchronized fun add(message: String) {
        synchronized(lines) {
            LogLines.filter(message)?.lineSequence()?.forEach {
                lines.addLast(SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()) + " " + it)
                added++
                while (lines.size > KEEP) lines.removeFirst()
            } ?: return
            if (!pending) {
                pending = true
                writes.schedule({ flush() }, 1, TimeUnit.SECONDS)
            }
        }
        mutable.value = lines.toList()
    }

    // Serialize from snapshot through rename, even for a forced flush with no new lines.
    private val diskLock = Any()
    fun flush() {
        synchronized(diskLock) {
            val fresh: Int
            val wipe: Boolean
            val snapshot = synchronized(lines) {
                if (!pending) return
                pending = false
                fresh = added
                added = 0
                wipe = cleared
                cleared = false
                lines.toList()
            }
            disk.save(snapshot, fresh, wipe)
        }
    }

    fun clear() {
        synchronized(this) {
            synchronized(lines) {
                lines.clear()
                cleared = true
                pending = true
            }
            mutable.value = emptyList()
        }
        flush()
    }
}
