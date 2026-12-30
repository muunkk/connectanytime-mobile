package com.muunkk.connectanytime

import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Random
import java.util.zip.DeflaterOutputStream

/** Updating from a patch: what it accepts, and that anything else ends in one full download. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class PatchUpdateTest {
    private lateinit var app: ConnectApp
    private val dir get() = File(app.noBackupFilesDir, "updates")
    private val base get() = File(app.cacheDir, "installed.apk")
    private val current = BuildConfig.VERSION_CODE

    private val old = ByteArray(3 shl 20).also { Random(1).nextBytes(it) }
    private val next = target(current + 1)

    /** A "release": its facts, a long equal copy, a copy with changes, new bytes, and the end of the old one. */
    private fun target(code: Int) = Recipe().apply {
        add("apk;code=$code;".toByteArray())
        copy(0, 1_600_000)
        copy(1_700_000, 400_000) { (it % 97 == 0) }
        add(ByteArray(5_000).also { Random(code.toLong()).nextBytes(it) })
        copy(100, 200_000)
    }

    /** Builds a patch step by step, and what it should make. */
    private inner class Recipe {
        private val steps = ByteArrayOutputStream(); private val changes = ByteArrayOutputStream(); private val added = ByteArrayOutputStream()
        private val made = ByteArrayOutputStream()
        private var at = 0
        val apk: ByteArray get() = made.toByteArray()
        fun step(take: Long, move: Long, run: Long) { listOf(take, move shl 1 xor (move shr 63), run).forEach { varint(steps, it) } }
        fun add(bytes: ByteArray) { step(bytes.size.toLong(), 0, 0); added.write(bytes); made.write(bytes) }
        fun copy(from: Int, length: Int, changed: ((Int) -> Boolean)? = null) {
            step(0, (from - at).toLong(), length.toLong() * 2 + if (changed == null) 1 else 0)
            for (i in 0 until length) {
                val by = if (changed?.invoke(i) == true) 7 else 0
                if (changed != null) changes.write(by)
                made.write(old[from + i] + by)
            }
            at = from + length
        }
        fun patch(size: Int = made.size()) = patch(size, steps.toByteArray(), changes.toByteArray(), added.toByteArray())
    }

    private fun varint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (v > 127) { out.write((v and 127 or 128).toInt()); v = v ushr 7 }
        out.write(v.toInt())
    }
    private fun number(v: Int) = ByteArray(4) { (v ushr 8 * it).toByte() }
    private fun zip(b: ByteArray) = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o).use { it.write(b) } }.toByteArray()
    private fun patch(size: Int, vararg streams: ByteArray): ByteArray {
        val zipped = streams.map(::zip)
        return "CAP1".toByteArray() + number(size) + zipped.map { number(it.size) }.reduce(ByteArray::plus) + zipped.reduce(ByteArray::plus)
    }

    /** What the fake GitHub serves, and what it was asked for. */
    private var feedJson = "[]"
    private val served = mutableMapOf<String, () -> Response>()
    private val requests = mutableListOf<String>()
    private val offsets = mutableListOf<Long>()
    private val inspected = mutableListOf<String>()
    private var facts: (ByteArray) -> ApkFacts? = { ApkFacts(app.packageName, versionOf(it), setOf("me")) }
    private var installedApk: () -> File? = { base }
    private var space: () -> Long = { Long.MAX_VALUE }

    private fun versionOf(b: ByteArray) = String(b, 0, 40, Charsets.ISO_8859_1).substringAfter("code=").substringBefore(';').toLong()
    private fun sha(b: ByteArray) = Updater.hex(MessageDigest.getInstance("SHA-256").digest(b))
    private fun url(name: String) = "https://github.com/${ReleaseFeed.REPO}/releases/download/v/$name"
    private fun ok(b: ByteArray) = { Response(200, null, b.inputStream()) }
    private fun apkName(code: Int) = "ConnectAnytime-0.9.$code-$code.apk"
    private fun patchName(code: Int, from: Int = current, installed: ByteArray = old) =
        "ConnectAnytime-0.9.$code-$code-from-$from-${sha(installed).take(16)}.patch"

    private fun asset(name: String, bytes: ByteArray) = JSONObject().put("name", name).put("size", bytes.size).put("state", "uploaded")
        .put("digest", "sha256:" + sha(bytes)).put("browser_download_url", url(name))
    private fun release(code: Int, vararg assets: JSONObject) = JSONObject().put("draft", false)
        .put("html_url", "https://github.com/${ReleaseFeed.REPO}/releases/tag/v$code").put("assets", JSONArray(assets.toList()))

    /** Publishes [code] with a patch; the patch comes first, as GitHub may list it. */
    private fun publish(code: Int = current + 1, apk: ByteArray = next.apk, patch: ByteArray? = next.patch(), name: String = patchName(code)) {
        served[url(apkName(code))] = ok(apk)
        patch?.let { served[url(name)] = ok(it) }
        feedJson = JSONArray(listOf(release(code, *listOfNotNull(patch?.let { asset(name, it) }, asset(apkName(code), apk)).toTypedArray()))).toString()
    }

    private val http = Http { url, _, _, offset ->
        requests += url.substringAfterLast('/')
        if (url == ReleaseFeed.API) Response(200, null, feedJson.byteInputStream())
        else { if (url.endsWith(".apk")) offsets += offset; served.getValue(url)() }
    }
    private fun updater() = Updater(app, http, { f -> f.readBytes().let { inspected += sha(it); facts(it) } }, { setOf("me") },
        Dispatchers.Unconfined, { 0L }, { installedApk() }, { space() })

    private val feed = ReleaseFeed.API.substringAfterLast('/')
    private val viaPatch = listOf(feed, patchName(current + 1))
    private val viaBoth = viaPatch + apkName(current + 1)
    private val whole = listOf(feed, apkName(current + 1))

    @Before fun reset() {
        app = ApplicationProvider.getApplicationContext()
        app.store.prefs.edit().clear().commit()
        app.log.clear()
        dir.deleteRecursively()
        base.writeBytes(old)
        served.clear(); requests.clear(); offsets.clear(); inspected.clear()
        installedApk = { base }; space = { Long.MAX_VALUE }
        facts = { ApkFacts(app.packageName, versionOf(it), setOf("me")) }
    }

    private fun assertReady(u: Updater, code: Int = current + 1, apk: ByteArray = next.apk) {
        val ready = u.state.value as UpdateState.Ready
        assertEquals(code, ready.release.versionCode)
        assertEquals(listOf(apkName(code)), dir.list()!!.toList()) // and nothing left over
        assertArrayEquals(apk, File(dir, apkName(code)).readBytes())
        assertEquals(ready.release, Release.parse(app.store.pendingUpdate!!))
        assertArrayEquals("the installed APK is only read", old, base.readBytes())
    }

    private fun check(expected: List<String>, setUp: () -> Unit) {
        reset(); publish(); setUp()
        val u = updater()
        u.check()
        assertEquals(expected, requests)
        assertReady(u)
    }

    @Test fun aPatchReplacesTheDownload() {
        val seen = mutableListOf<Float>()
        lateinit var u: Updater
        fun look() { (u.state.value as? UpdateState.Downloading)?.let { seen += it.progress } }
        publish()
        val bytes = next.patch()
        served[url(patchName(current + 1))] = {
            Response(200, null, object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int): Int { look(); return super.read(b, off, minOf(len, 700)) }
            })
        }
        facts = { look(); ApkFacts(app.packageName, versionOf(it), setOf("me")) }
        u = updater()
        u.check()
        assertEquals(viaPatch, requests)
        assertReady(u)
        assertNull(app.store.patchTried)
        assertTrue(app.log.state.value.last().contains("Downloaded update"))
        // The bar only moves forward: the patch fills most of it, then the rebuilding the rest.
        assertEquals(0f, seen.first())
        assertEquals(1f, seen.last())
        assertEquals(seen.sorted(), seen)
        assertTrue(seen.any { it > 0.4f && it < 0.6f } && seen.none { it > 1f })
        assertReady(updater()) // after a restart too
    }

    @Test fun withoutAMatchingPatchNothingChanges() {
        check(whole) { publish(patch = null) }
        check(whole) { publish(name = patchName(current + 1, from = current - 1)) }
        check(whole) { publish(name = patchName(current + 1, installed = next.apk)) } // same build, another APK
        val modified = File(app.cacheDir, "modified.apk").apply { writeBytes(old.clone().apply { this[lastIndex]++ }) }
        check(whole) { installedApk = { modified } }
        check(whole) { installedApk = { null } }
        check(whole) { installedApk = { File("/nowhere.apk") } }
        check(whole) { installedApk = { throw IllegalStateException() } }
    }

    @Test fun splitApksAreNotABase() {
        val info = ApplicationInfo().apply { sourceDir = "/data/app/base.apk" }
        assertEquals(File("/data/app/base.apk"), platformApk(info))
        info.splitSourceDirs = arrayOf("/data/app/split_config.arm64_v8a.apk")
        assertNull(platformApk(info))
        assertNull(platformApk(ApplicationInfo()))
    }

    @Test fun anyFailureEndsInOneFullDownload() {
        val name = url(patchName(current + 1))
        val good = next.patch()
        fun broken(after: Int, e: Throwable) = { Response(200, null, object : ByteArrayInputStream(good, 0, after) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it < 0) throw e }
        }) }
        for (code in listOf(204, 206, 403, 404, 416, 429, 500, 503)) check(viaBoth) { served[name] = { Response(code, null, null) } }
        for (e in listOf(SocketTimeoutException(), UnknownHostException(), InterruptedIOException(), IOException(),
            CancellationException(), IllegalStateException(), OutOfMemoryError())) {
            check(viaBoth) { served[name] = { throw e } }
            check(viaBoth) { served[name] = broken(good.size / 2, e) }
        }
        check(viaBoth) { served[name] = { Response(200, null, null) } }
        check(viaBoth) { served[name] = ok(good.copyOf(good.size - 1)) } // short
        check(viaBoth) { served[name] = ok(good.clone().apply { this[size / 2]++ }) } // damaged on the way
        // Damaged at the source, so GitHub's digest agrees with it.
        for (bad in listOf(good.copyOf(good.size - 1), good + byteArrayOf(0), ByteArray(100), good.clone().apply { this[size / 2]++ },
            next.patch(next.apk.size - 1), Recipe().apply { add(ByteArray(9)) }.patch(next.apk.size)))
            check(viaBoth) { publish(patch = bad) }
        // Nothing here may look like a download to resume: the APK is asked for from its start.
        assertTrue(offsets.all { it == 0L })
    }

    @Test fun aPatchThatFailsLateLeavesNothingToResume() {
        // The right size, but other bytes; and one that runs out after more than 1 MiB.
        val other = Recipe().apply { copy(0, next.apk.size - 5); add("wrong".toByteArray()) }.patch()
        val cut = Recipe().apply { copy(0, 2_000_000) }.patch(next.apk.size)
        for (bad in listOf(other, cut)) {
            check(viaBoth) { publish(patch = bad) }
            assertEquals(listOf(0L), offsets)
            assertEquals("only the real APK is ever read as one", setOf(sha(next.apk)), inspected.toSet())
        }
    }

    @Test fun aTamperedPatchGetsNoFurtherThanATamperedApk() {
        // Well formed, the listed size, and listed with its own right digest.
        val evil = Recipe().apply {
            val facts = "apk;code=${current + 1};evil".toByteArray()
            add(facts); copy(0, next.apk.size - facts.size)
        }
        val ends = listOf(null, evil.patch()).map { patch ->
            reset(); publish(patch = patch)
            served[url(apkName(current + 1))] = ok(evil.apk)
            val u = updater()
            u.check()
            assertEquals(if (patch == null) whole else viaBoth, requests)
            assertTrue("read as an APK before its digest matched", inspected.isEmpty())
            assertTrue(dir.list().isNullOrEmpty())
            assertNull(app.store.pendingUpdate)
            u.state.value
        }
        assertEquals(listOf(UpdateState.Failed(R.string.update_corrupt), UpdateState.Failed(R.string.update_corrupt)), ends)
    }

    @Test fun packageVersionAndSignerAreCheckedAsForADownload() {
        for (wrong in listOf(null, ApkFacts("com.example.other", current + 1L, setOf("me")), ApkFacts(app.packageName, current + 2L, setOf("me")),
            ApkFacts(app.packageName, current + 1L, setOf("you")))) {
            val ends = listOf(null, next.patch()).map { patch ->
                reset(); publish(patch = patch)
                facts = { wrong }
                val u = updater()
                u.check()
                assertEquals(if (patch == null) whole else viaPatch, requests) // the same APK isn't fetched again
                assertTrue(dir.list().isNullOrEmpty())
                assertEquals(sha(next.apk), app.store.rejectedUpdate)
                val asked = requests.size
                u.check()
                assertEquals(asked + 1, requests.size)
                u.state.value to app.store.rejectedBy
            }
            assertEquals(UpdateState.Failed(R.string.update_wrong_app) to Updater.REJECTED_BY_APP, ends[0])
            assertEquals(ends[0], ends[1])
        }
    }

    @Test fun lowSpaceSaysSoWithoutFetchingAnything() {
        publish()
        space = { next.apk.size * 2L - 1 }
        val u = updater()
        u.check()
        assertEquals(UpdateState.Failed(R.string.update_storage), u.state.value)
        assertEquals(listOf(feed), requests)
        space = { next.apk.size * 2L }
        u.check()
        assertEquals(viaPatch, requests.drop(1))
        assertReady(u)
    }

    @Test fun aBadPatchIsNotTriedAgainButALostConnectionIs() {
        publish(patch = Recipe().apply { add(ByteArray(9)) }.patch(next.apk.size))
        served[url(apkName(current + 1))] = { throw UnknownHostException() }
        val u = updater()
        repeat(2) { u.check(); assertEquals(UpdateState.Failed(R.string.update_offline), u.state.value) }
        assertEquals(viaBoth + whole, requests)
        served[url(apkName(current + 1))] = ok(next.apk)
        updater().apply { check(); assertReady(this) }
        assertEquals(viaBoth + whole + whole, requests)

        reset(); publish()
        served.keys.forEach { served[it] = { throw UnknownHostException() } }
        updater().check()
        publish()
        updater().apply { check(); assertReady(this) }
        assertEquals(viaBoth + viaPatch, requests)
    }

    @Test fun aPartOfTheWholeApkIsFinishedRatherThanPatched() {
        publish()
        val cut = 1_200_000
        served[url(patchName(current + 1))] = { throw SocketTimeoutException() }
        served[url(apkName(current + 1))] = { Response(200, null, object : ByteArrayInputStream(next.apk, 0, cut) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it < 0) throw IOException("dropped") }
        }) }
        val u = updater()
        u.check()
        val apk = next.apk
        served[url(apkName(current + 1))] = { Response(206, null, ByteArrayInputStream(apk, cut, apk.size - cut), "bytes $cut-${apk.lastIndex}/${apk.size}") }
        u.check()
        assertEquals(viaBoth + whole, requests)
        assertEquals(listOf(0L, cut.toLong()), offsets)
        assertReady(u)
    }

    /** The files and settings as they'd be found if the process were killed right now. */
    private inner class Killed {
        private val files = dir.listFiles().orEmpty().associate { it.name to it.readBytes() }
        private val prefs = app.store.prefs.all.toMap()
        fun restart(change: (MutableMap<String, ByteArray>) -> Unit = {}): Updater {
            dir.deleteRecursively(); dir.mkdirs()
            files.toMutableMap().also(change).forEach { (name, bytes) -> File(dir, name).writeBytes(bytes) }
            app.store.prefs.edit().clear().apply {
                prefs.forEach { (k, v) -> when (v) { is String -> putString(k, v); is Long -> putLong(k, v); is Int -> putInt(k, v); is Boolean -> putBoolean(k, v) } }
            }.commit()
            requests.clear()
            return updater()
        }
    }

    @Test fun killedAtAnyStageItUpdatesNextTime() {
        publish()
        val stages = mutableMapOf<String, Killed>()
        val patch = next.patch()
        served[url(patchName(current + 1))] = {
            stages["asking"] = Killed()
            Response(200, null, object : ByteArrayInputStream(patch) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos > 0) stages["fetching"] = Killed()
                    return super.read(b, off, minOf(len, 2_000))
                }
            })
        }
        facts = { stages.getOrPut("rebuilt") { Killed() }; ApkFacts(app.packageName, versionOf(it), setOf("me")) }
        updater().check()
        val done = Killed()
        assertEquals(setOf("asking", "fetching", "rebuilt"), stages.keys)
        val staging = "download.apk"

        for (stage in listOf("asking", "fetching")) stages.getValue(stage).restart().apply {
            assertEquals(UpdateState.Idle, state.value)
            check(); assertEquals(viaPatch, requests); assertReady(this)
        }
        // From here the patch has been tried, so if applying it is what killed the app, it won't again.
        for (part in listOf(0, 1, 70_000, 1_500_000, next.apk.size)) stages.getValue("rebuilt").restart { it[staging] = next.apk.copyOf(part) }.apply {
            assertEquals(UpdateState.Idle, state.value)
            assertTrue(dir.list().isNullOrEmpty())
            check(); assertEquals(whole, requests); assertReady(this)
        }
        // Renamed, but not yet remembered.
        stages.getValue("rebuilt").restart { it.remove(staging); it[apkName(current + 1)] = next.apk }.apply {
            assertEquals(UpdateState.Idle, state.value)
            check(); assertEquals(whole, requests); assertReady(this)
        }
        assertReady(done.restart())
    }

    @Test fun aNewerReleaseTakesOverFromOneInProgress() {
        val later = target(current + 2)
        publish()
        lateinit var u: Updater
        val patch = next.patch()
        served[url(patchName(current + 1))] = {
            publish(current + 2, later.apk, later.patch())
            u.check() // ignored: one is running
            Response(200, null, patch.inputStream())
        }
        u = updater()
        u.check()
        assertEquals(viaPatch, requests)
        assertReady(u)
        requests.clear()
        // Its patch and its download both fail: the ready one stays.
        val name = url(patchName(current + 2))
        val apk = served.getValue(url(apkName(current + 2)))
        served[name] = { throw IOException() }
        served[url(apkName(current + 2))] = { throw IOException() }
        u.check()
        assertReady(u)
        // The patch starts from the installed APK, not from the ready one.
        served[name] = ok(later.patch()); served[url(apkName(current + 2))] = apk
        requests.clear()
        u.check()
        assertEquals(listOf(feed, patchName(current + 2)), requests)
        assertReady(u, current + 2, later.apk)
    }

    @Test fun onlyPatchesListedLikeTheApkCount() {
        val name = patchName(current + 1)
        fun found(change: JSONObject.() -> Unit = {}, inRelease: JSONObject.() -> Unit = {}): Int {
            val json = JSONArray(listOf(release(current + 1, asset(name, next.patch()).apply(change), asset(apkName(current + 1), next.apk)).apply(inRelease))).toString()
            // Whatever it says, the patch is never taken for a release: older versions have this same rule.
            val release = ReleaseFeed.newest(json, current) ?: return -1
            assertEquals(apkName(current + 1), release.fileName)
            return ReleaseFeed.patches(json, release, current).size
        }
        assertEquals(1, found())
        assertEquals(-1, found(inRelease = { put("draft", true) }))
        assertEquals(0, found({ remove("digest") }))
        assertEquals(0, found({ put("digest", "sha256:xyz") }))
        assertEquals(0, found({ put("state", "starter") }))
        for (size in listOf(-1L, 0L, 19L, PatchedApk.maxPatch(next.apk.size.toLong()) + 1, 1L shl 40)) assertEquals(0, found({ put("size", size) }))
        for (bad in listOf("https://example.com/$name", url("../$name"), url("$name?x"), "http" + url(name).drop(5), url(name).replace("/v/", "/w/")))
            assertEquals(bad, 0, found({ put("browser_download_url", bad) }))
        for (bad in listOf(name.replace(".patch", ".apk"), "x$name", "$name.unproven", name.replace("-from-", "-to-"), name.replace("0.9.", "0.8.")))
            assertEquals(bad, 0, found({ put("name", bad); put("browser_download_url", url(bad)) }))
        // In another release than the APK.
        val apart = JSONArray(listOf(release(current, asset(name, next.patch())), release(current + 1, asset(apkName(current + 1), next.apk)))).toString()
        assertEquals(emptyList<Patch>(), ReleaseFeed.patches(apart, ReleaseFeed.newest(apart, current)!!, current))
        assertEquals(4L shl 20, PatchedApk.maxPatch(ReleaseFeed.MAX_APK))
    }

    /** What reading [patch] gives: the bytes, or null if it was refused. Never more than [size]. */
    private fun rebuilt(patch: ByteArray, size: Int = next.apk.size): ByteArray? {
        val out = ByteArrayOutputStream()
        return try {
            PatchedApk(base, patch, size.toLong()).use { p ->
                val buffer = ByteArray(64 * 1024)
                while (true) { val n = p.read(buffer); if (n < 0) break; out.write(buffer, 0, n); assertTrue(out.size() <= size) }
            }
            assertEquals(size, out.size())
            out.toByteArray()
        } catch (e: PatchedApk.Broken) { null }
    }

    @Test fun damagedPatchesAreRefusedOrCaughtByTheDigest() {
        val good = next.patch()
        assertArrayEquals(next.apk, rebuilt(good))
        val random = Random(2)
        fun damaged() = good.clone().apply {
            repeat(1 + random.nextInt(4)) { this[if (random.nextBoolean()) random.nextInt(60) else random.nextInt(size)] = random.nextInt().toByte() }
        }
        var refused = 0
        repeat(300) { if (rebuilt(damaged()) == null) refused++ } // rebuilt() allows no other error, and no extra byte
        assertTrue("$refused", refused > 200)
        repeat(15) {
            reset(); publish(patch = damaged())
            val u = updater()
            u.check()
            assertReady(u)
        }
        for (length in (0 until 200) + (200 until good.size step 97)) assertNull("cut at $length", rebuilt(good.copyOf(length)))
    }

    @Test fun hostileNumbersAreRefused() {
        val size = next.apk.size
        assertNull(rebuilt(next.patch(), size + 1))
        assertNull(rebuilt(ByteArray(0)))
        val good = next.patch()
        for (field in listOf(4, 8, 12, 16)) for (value in listOf(0, 1, -1, Int.MAX_VALUE, Int.MIN_VALUE, good.size))
            assertNull("$field=$value", rebuilt(good.clone().apply { number(value).copyInto(this, field) }))
        fun steps(vararg numbers: Long) = patch(size, ByteArrayOutputStream().also { o -> numbers.forEach { varint(o, it) } }.toByteArray(), ByteArray(0), ByteArray(0))
        val most = (1L shl 35) - 1
        val whole = size * 2L + 1
        for (bad in listOf(steps(), steps(0, 0, 0), steps(1), steps(0, 0), steps(size + 1L, 0, 0), steps(most, most, most), steps(1L shl 40, 0, 0),
            steps(0, 0, whole + 2), steps(0, 0, most), // more than the APK
            steps(0, 1, whole), steps(0, most, whole), steps(0, most - 1, whole), steps(0, (old.size - size + 1L) * 2, whole), // outside the base
            steps(0, 0, 3, 0, 5, 3), steps(1, 1, 0), // back past its start
            steps(0, 0, size * 2L), steps(size.toLong(), 0, 0))) // promises data that isn't there
            assertNull(rebuilt(bad))
        assertTrue(rebuilt(steps(0, (old.size - size) * 2L, whole)) != null) // the last bytes of the base are fine
        assertNull(rebuilt(patch(size, ByteArray(100) { -1 }, ByteArray(0), ByteArray(0))))
        // As many steps as bytes would take forever on a phone.
        val many = PatchedApk.MAX_STEPS + 1
        val ones = ByteArray(many * 3) { if (it % 3 == 0) 1 else 0 }
        assertNull(rebuilt(patch(many, ones, ByteArray(0), ByteArray(many)), many))
        assertEquals(many - 1, rebuilt(patch(many - 1, ones, ByteArray(0), ByteArray(many)), many - 1)!!.size)
        // Streams that inflate to far more than the APK: only what the steps ask for is read.
        val bomb = ByteArray(64 shl 20)
        assertArrayEquals(ByteArray(size), rebuilt(patch(size, ByteArrayOutputStream().also { o -> listOf(size.toLong(), 0L, 0L).forEach { varint(o, it) } }.toByteArray(), bomb, bomb)))
    }
}
