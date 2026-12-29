package com.muunkk.connectanytime

import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** The updater's steps, with a fake GitHub and fake APK facts; runs each step to completion. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdaterTest {
    private lateinit var app: ConnectApp
    private val dir get() = File(app.noBackupFilesDir, "updates")
    private val feedCache get() = File(app.noBackupFilesDir, "release-feed-v2.json")
    private val current = BuildConfig.VERSION_CODE

    /** What the fake GitHub serves. */
    private var apks = mutableMapOf<String, ByteArray>()
    private var feedJson = "[]"
    private var feedCode = 200
    private var downloadCode = 200
    private var served = mutableMapOf<String, ByteArray>() // URL -> bytes actually sent (may differ from apks)
    private val requests = mutableListOf<Pair<String, String?>>()
    /** What "Android" reads from an APK, by its bytes. */
    private var facts: (ByteArray) -> ApkFacts? = { ApkFacts(app.packageName, versionOf(it), setOf("me")) }
    private var installed: Set<String>? = setOf("me")

    private fun versionOf(bytes: ByteArray) = String(bytes).substringAfter("code=").substringBefore(';').toLong()
    private fun apk(code: Int, extra: String = "") = "apk;code=$code;$extra".toByteArray()
    private fun sha(b: ByteArray) = Updater.hex(MessageDigest.getInstance("SHA-256").digest(b))
    private fun url(name: String) = "https://github.com/${ReleaseFeed.REPO}/releases/download/v/$name"

    private fun publish(vararg releases: Pair<Int, ByteArray>, name: (Int) -> String = { "0.9.$it" }) {
        val list = JSONArray()
        for ((code, bytes) in releases) {
            val file = "ConnectAnytime-${name(code)}-$code.apk"
            served[url(file)] = bytes; apks[url(file)] = bytes
            list.put(JSONObject().put("draft", false).put("html_url", "https://github.com/${ReleaseFeed.REPO}/releases/tag/v$code")
                .put("assets", JSONArray().put(JSONObject().put("name", file).put("size", bytes.size).put("state", "uploaded")
                    .put("digest", "sha256:" + sha(bytes)).put("browser_download_url", url(file)))))
        }
        feedJson = list.toString()
    }

    private val replies = ArrayDeque<Response>()
    private val offsets = mutableListOf<Long>()
    private var connectionFailure: IOException? = null
    private val http = Http { url, _, etag, offset ->
        requests += url to etag
        if (url == ReleaseFeed.API) {
            if (etag != null && etag == "\"e-${feedJson.hashCode()}\"") Response(304, etag, null)
            else Response(feedCode, "\"e-${feedJson.hashCode()}\"", feedJson.byteInputStream())
        } else {
            offsets += offset
            connectionFailure?.let { throw it }
            replies.removeFirstOrNull() ?: Response(downloadCode, null, served[url]?.inputStream())
        }
    }

    private var now = 1_000_000L
    private fun updater() = Updater(app, http, { f -> facts(f.readBytes()) }, { installed }, Dispatchers.Unconfined, { now })

    @Before fun reset() {
        app = ApplicationProvider.getApplicationContext()
        app.store.prefs.edit().clear().commit()
        app.log.clear()
        dir.deleteRecursively()
        feedCache.delete()
        File(app.noBackupFilesDir, "release-feed.json").delete()
    }

    @Test fun nothingNewerIsUpToDate() {
        publish(current to apk(current))
        val u = updater()
        u.check()
        assertTrue(u.state.value is UpdateState.UpToDate)
        assertTrue(app.store.upToDateAt > 0 && app.store.lastUpdateCheck > 0)
        // And after a restart it still says so.
        assertTrue(updater().state.value is UpdateState.UpToDate)
    }

    @Test fun newerReleaseDownloadsVerifiesAndIsReady() {
        publish(current + 1 to apk(current + 1))
        val u = updater()
        u.check()
        val ready = u.state.value as UpdateState.Ready
        assertEquals(current + 1, ready.release.versionCode)
        assertTrue(File(dir, ready.release.fileName).isFile)
        assertEquals(listOf(ready.release.fileName), dir.list()!!.toList())
        assertEquals(ready.release, Release.parse(app.store.pendingUpdate!!))
        assertTrue(app.log.state.value.last().contains("Downloaded update"))
        // Survives a restart.
        assertEquals(ready, updater().state.value)
    }

    @Test fun corruptOrOversizedDownloadsAreDeletedAndRetried() {
        publish(current + 1 to apk(current + 1))
        val link = served.keys.single()
        served[link] = apk(current + 1, "tampered")
        val u = updater()
        u.check()
        assertEquals(UpdateState.Failed(R.string.update_corrupt), u.state.value)
        assertTrue(dir.list().isNullOrEmpty())
        // Not "up to date" afterwards, and the next opening tries again.
        assertEquals(0L, app.store.lastUpdateCheck)
        assertFalse(updater().state.value is UpdateState.UpToDate)
        served[link] = apks[link]!! + "more".toByteArray()
        u.check()
        assertEquals(UpdateState.Failed(R.string.update_corrupt), u.state.value)
        assertTrue(dir.list().isNullOrEmpty())
    }

    @Test fun wrongPackageVersionOrSignerIsRejectedOnce() {
        publish(current + 1 to apk(current + 1))
        installed = setOf("someone else")
        val u = updater()
        u.check()
        assertEquals(UpdateState.Failed(R.string.update_wrong_app), u.state.value)
        assertTrue(dir.list().isNullOrEmpty())
        assertTrue(app.log.state.value.last().contains("different signing certificate"))
        val downloads = requests.count { it.first != ReleaseFeed.API }
        u.check()
        assertEquals(downloads, requests.count { it.first != ReleaseFeed.API })
        assertEquals(UpdateState.Failed(R.string.update_wrong_app), u.state.value)

        reset(); installed = setOf("me")
        publish(current + 1 to apk(current + 1))
        facts = { ApkFacts("com.example.other", versionOf(it), setOf("me")) }
        updater().apply { check(); assertEquals(UpdateState.Failed(R.string.update_wrong_app), state.value) }

        reset()
        publish(current + 1 to apk(current + 5))
        facts = { ApkFacts(app.packageName, versionOf(it), setOf("me")) }
        updater().apply { check(); assertEquals(UpdateState.Failed(R.string.update_wrong_app), state.value) }
    }

    @Test fun signerRules() {
        assertTrue(Updater.signedAlike(setOf("a"), setOf("a")))
        assertTrue(Updater.signedAlike(setOf("a"), setOf("old", "a"))) // rotation history
        assertFalse(Updater.signedAlike(setOf("a"), setOf("b")))
        assertFalse(Updater.signedAlike(setOf("a", "b"), setOf("a")))
        assertFalse(Updater.signedAlike(emptySet(), setOf("a")))
        // Unreadable: Android's installer still enforces the same signer.
        assertTrue(Updater.signedAlike(null, setOf("a")))
        assertTrue(Updater.signedAlike(setOf("a"), null))
    }

    @Test fun aFailedNewerDownloadKeepsTheReadyOne() {
        publish(current + 1 to apk(current + 1))
        val u = updater()
        u.check()
        val ready = u.state.value as UpdateState.Ready
        publish(current + 1 to apk(current + 1), current + 2 to apk(current + 2))
        downloadCode = 500
        u.check()
        assertEquals(ready, u.state.value)
        assertTrue(File(dir, ready.release.fileName).isFile)
        downloadCode = 200
        u.check()
        assertEquals(current + 2, (u.state.value as UpdateState.Ready).release.versionCode)
        assertEquals(1, dir.list()!!.size)
    }

    @Test fun aRepublishedReleaseThatFailsKeepsTheVerifiedFile() {
        publish(current + 1 to apk(current + 1))
        val u = updater()
        u.check()
        val ready = u.state.value as UpdateState.Ready
        // Same name and build, new bytes; its download breaks.
        publish(current + 1 to apk(current + 1, "rebuilt"))
        served[served.keys.single()] = "broken".toByteArray()
        u.check()
        assertEquals(ready, u.state.value)
        val kept = File(dir, ready.release.fileName)
        assertEquals(ready.release.sha256, sha(kept.readBytes()))
    }

    @Test fun restoreDropsStaleOrMissingDownloads() {
        val old = Release("0.0.1", current, url("x"), 3, sha("abc".toByteArray()), "p")
        dir.mkdirs(); File(dir, old.fileName).writeBytes("abc".toByteArray())
        app.store.pendingUpdate = old.json()
        assertEquals(UpdateState.Idle, updater().state.value)
        assertNull(app.store.pendingUpdate)
        assertTrue(dir.list().isNullOrEmpty())

        val newer = Release("9.0", current + 1, url("y"), 3, sha("abc".toByteArray()), "p")
        app.store.pendingUpdate = newer.json()
        assertEquals(UpdateState.Idle, updater().state.value) // file missing
        assertNull(app.store.pendingUpdate)
    }

    @Test fun releaseListIsRevalidatedWithItsEtag() {
        publish(current to apk(current))
        val u = updater()
        u.check(); u.check()
        assertNull(requests[0].second)
        assertEquals("\"e-${feedJson.hashCode()}\"", requests[1].second)
        assertTrue(u.state.value is UpdateState.UpToDate)
    }

    @Test fun monorepoRequestsIgnoreTheLegacyFeedAndEtag() {
        publish(5 to apk(5), name = { "0.1.4" })
        File(app.noBackupFilesDir, "release-feed.json").writeText(
            feedJson.replace(ReleaseFeed.REPO, "muunkk/connectanytime-android"),
        )
        app.store.feedEtag = "\"legacy-etag\""
        publish(current + 1 to apk(current + 1))
        val monorepoApi = "https://api.github.com/repos/muunkk/connectanytime-mobile/releases?per_page=20"
        val freshApkUrl = "https://github.com/muunkk/connectanytime-mobile/releases/download/v/ConnectAnytime-0.9.${current + 1}-${current + 1}.apk"
        val u = updater()

        u.check()
        assertEquals(monorepoApi to null, requests.first())
        val ready = u.state.value as UpdateState.Ready
        assertEquals(current + 1, ready.release.versionCode)
        assertEquals(freshApkUrl, ready.release.apkUrl)

        u.check()
        assertEquals(listOf(monorepoApi to null, freshApkUrl to null, monorepoApi to "\"e-${feedJson.hashCode()}\""), requests)
        assertEquals(ready, u.state.value)
    }

    @Test fun rateLimitsAndBadListsSayWhy() {
        feedCode = 403
        updater().apply { check(); assertEquals(UpdateState.Failed(R.string.update_busy), state.value) }
        feedCode = 200; feedJson = "{\"message\":\"x\"}"
        updater().apply { check(); assertEquals(UpdateState.Failed(R.string.update_bad_feed), state.value) }
        // A bad list isn't cached for the next 304.
        assertFalse(feedCache.exists())
    }

    private fun readyUpdater(): Pair<Updater, Release> {
        publish(current + 1 to apk(current + 1))
        val u = updater()
        u.check()
        return u to (u.state.value as UpdateState.Ready).release
    }

    @Test fun installCommitsOneSessionAndRemembersIt() {
        val (u, release) = readyUpdater()
        u.install()
        assertEquals(UpdateState.Installing(release), u.state.value)
        val first = app.store.installSession
        assertNotEquals(Updater.NO_SESSION, first)
        assertEquals(BuildConfig.BUILD_DESCRIPTION, app.store.updatingFrom)
        // The second tap of a double tap is ignored: Android may be installing already.
        now += 2_000
        u.install()
        assertEquals(first, app.store.installSession)
        // While Android is still working on it with no confirmation (a silent install), Try
        // again leaves it alone; long after, it replaces the attempt.
        now += 60_000
        u.install()
        assertEquals(first, app.store.installSession)
        now += 200_000
        u.install()
        val second = app.store.installSession
        assertNotEquals(first, second)
        u.onStatus(first, PackageInstaller.STATUS_FAILURE_ABORTED, null, null)
        assertEquals(UpdateState.Installing(release), u.state.value)
        assertEquals(second, app.store.installSession)
    }

    @Test fun installerAnswers() {
        val (u, release) = readyUpdater()
        u.install()
        var session = app.store.installSession
        // Confirmation: held for the activity; with the app in the background, a notification too.
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        u.onStatus(session, PackageInstaller.STATUS_PENDING_USER_ACTION, null, confirm)
        assertEquals(confirm, u.confirmation.value)
        val notices = shadowOf(app.getSystemService(NotificationManager::class.java))
        assertTrue(notices.allNotifications.any { it.extras.getString("android.title")!!.startsWith("Finish installing") })
        assertEquals(confirm, u.takeConfirmation())
        assertNull(u.takeConfirmation())
        assertFalse(notices.allNotifications.any { it.extras.getString("android.title")!!.startsWith("Finish installing") })

        // Cancelled: ready again, markers cleared.
        u.onStatus(session, PackageInstaller.STATUS_FAILURE_ABORTED, null, null)
        assertEquals(UpdateState.Ready(release, R.string.update_cancelled), u.state.value)
        assertEquals(Updater.NO_SESSION, app.store.installSession)
        assertNull(app.store.updatingFrom)

        // A transient failure keeps the file, and so does INCOMPATIBLE (also a policy block,
        // which can pass); a different signer (CONFLICT) is dropped for good.
        now += 60_000
        u.install(); session = app.store.installSession
        u.onStatus(session, PackageInstaller.STATUS_FAILURE_STORAGE, "full", null)
        assertEquals(UpdateState.Ready(release, R.string.update_refused), u.state.value)
        now += 60_000
        u.install(); session = app.store.installSession
        u.onStatus(session, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, "user restricted", null)
        assertEquals(UpdateState.Ready(release, R.string.update_refused), u.state.value)
        assertNull(app.store.rejectedUpdate)
        now += 60_000
        u.install(); session = app.store.installSession
        u.onStatus(session, PackageInstaller.STATUS_FAILURE_CONFLICT, "signatures", null)
        assertEquals(UpdateState.Failed(R.string.update_refused), u.state.value)
        assertTrue(dir.list().isNullOrEmpty())
        assertEquals(release.sha256, app.store.rejectedUpdate)
    }

    @Test fun aRestartDuringAnInstallFindsIt() {
        val (u, release) = readyUpdater()
        u.install()
        // The session is still open in Android, so a new process shows it as installing.
        assertEquals(UpdateState.Installing(release), updater().state.value)
        // Once Android has dropped it, it's ready again.
        app.packageManager.packageInstaller.abandonSession(app.store.installSession)
        assertEquals(UpdateState.Ready(release), updater().state.value)
        assertNull(app.store.updatingFrom)
    }

    @Test fun aLateAnswerAboutAReplacedReleaseLeavesTheNewOneAlone() {
        val (u, old) = readyUpdater()
        u.install()
        val session = app.store.installSession
        // The process dies; Android drops the session before its answer is delivered.
        app.packageManager.packageInstaller.abandonSession(session)
        val fresh = updater()
        assertEquals(UpdateState.Ready(old), fresh.state.value)
        // A newer release is downloaded before that answer arrives.
        publish(current + 2 to apk(current + 2))
        fresh.check()
        val newer = (fresh.state.value as UpdateState.Ready).release
        assertEquals(current + 2, newer.versionCode)
        assertEquals(Updater.NO_SESSION, app.store.installSession)
        fresh.onStatus(session, PackageInstaller.STATUS_FAILURE_CONFLICT, "signatures", null)
        assertEquals(UpdateState.Ready(newer), fresh.state.value)
        assertNull(app.store.rejectedUpdate)
        assertTrue(File(dir, newer.fileName).isFile)
    }

    @Test fun aDamagedCachedListIsDroppedSoTheNextCheckFetchesItAgain() {
        publish(current to apk(current))
        val u = updater()
        u.check()
        val feed = feedCache
        feed.writeText(feed.readText().take(10))
        u.check()
        assertEquals(UpdateState.Failed(R.string.update_bad_feed), u.state.value)
        assertFalse(feed.exists())
        assertNull(app.store.feedEtag)
        u.check()
        assertTrue(u.state.value is UpdateState.UpToDate)
    }

    @Test fun anUnexpectedErrorDoesNotCrash() {
        publish(current + 1 to apk(current + 1))
        facts = { throw IllegalStateException("boom") }
        val u = updater()
        u.check()
        // Not blamed on the connection.
        assertEquals(UpdateState.Failed(R.string.update_error), u.state.value)
        // An Error escapes the step and reaches the scope's handler, not the process.
        facts = { throw AssertionError("worse") }
        u.check()
        assertEquals(UpdateState.Failed(R.string.update_error), u.state.value)
        assertTrue(app.log.state.value.last().contains("AssertionError"))
    }

    @Test fun tryAgainAtTheRetryWindowWorksAfterSlowVerification() {
        val (u, _) = readyUpdater()
        facts = {
            now += 1_000
            ApkFacts(app.packageName, versionOf(it), setOf("me"))
        }
        u.install()
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        u.onStatus(app.store.installSession, PackageInstaller.STATUS_PENDING_USER_ACTION, null, confirm)
        assertEquals(confirm, u.takeConfirmation())
        now += Updater.RETRY_AFTER - 1_000
        u.install()
        assertEquals(confirm, u.takeConfirmation())
    }

    @Test fun aSlowPreparationDoesNotUseUpTheSilentInstallGrace() {
        val (u, _) = readyUpdater()
        var slow = true
        facts = {
            if (slow) { slow = false; now += 180_000 } // only the first verification stalls
            ApkFacts(app.packageName, versionOf(it), setOf("me"))
        }
        u.install()
        val session = app.store.installSession
        // Just committed, no confirmation: Android may be installing silently. Try again
        // (already due, counted from when Installing was shown) must leave that session alone.
        u.install()
        assertEquals(session, app.store.installSession)
    }

    @Test fun tryAgainShowsAnOpenConfirmationAgain() {
        val (u, _) = readyUpdater()
        u.install()
        val session = app.store.installSession
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        u.onStatus(session, PackageInstaller.STATUS_PENDING_USER_ACTION, null, confirm)
        assertEquals(confirm, u.takeConfirmation())
        now += 60_000
        u.install()
        assertEquals(session, app.store.installSession) // same attempt, not a new one
        assertEquals(confirm, u.takeConfirmation())
    }

    private val notices get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private fun confirmNotice() = notices.allNotifications.firstOrNull { it.extras.getString("android.title")!!.startsWith("Finish installing") }

    @Test fun theNotificationOpensTheConfirmationItself() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val (u, _) = readyUpdater()
        u.install()
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL").setPackage("com.android.packageinstaller")
        u.onStatus(app.store.installSession, PackageInstaller.STATUS_PENDING_USER_ACTION, null, confirm)
        val tap = shadowOf(confirmNotice()!!.contentIntent)
        assertTrue(tap.isActivityIntent)
        assertEquals(confirm.action, tap.savedIntent.action)
        assertEquals("update-confirm", confirmNotice()!!.channelId)
        // Tapped (Android removes it): the app doesn't open the confirmation a second time.
        app.getSystemService(NotificationManager::class.java).cancel(Notices.CONFIRM_INSTALL)
        assertNull(u.takeConfirmation())
    }

    @Test fun withNotificationsOffTheAppStillOpensTheConfirmation() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        notices.setNotificationsEnabled(false)
        val (u, _) = readyUpdater()
        u.install()
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        u.onStatus(app.store.installSession, PackageInstaller.STATUS_PENDING_USER_ACTION, null, confirm)
        assertNull(confirmNotice())
        assertEquals(confirm, u.takeConfirmation())
    }

    @Test fun anAnswerForAFreshProcessIsStillHeard() {
        val (u, release) = readyUpdater()
        u.install()
        val session = app.store.installSession
        // The process dies; Android drops the session and starts a new process to say so.
        app.packageManager.packageInstaller.abandonSession(session)
        val fresh = updater()
        assertEquals(UpdateState.Ready(release), fresh.state.value)
        fresh.onStatus(session, PackageInstaller.STATUS_FAILURE_CONFLICT, "signatures do not match", null)
        assertEquals(UpdateState.Failed(R.string.update_refused), fresh.state.value)
        assertEquals(Updater.REJECTED_BY_ANDROID, app.store.rejectedBy)
        assertTrue(app.log.state.value.last().contains("signatures do not match"))
        // And it isn't downloaded again, with Android's reason.
        val downloads = requests.count { it.first != ReleaseFeed.API }
        fresh.check()
        assertEquals(downloads, requests.count { it.first != ReleaseFeed.API })
        assertEquals(UpdateState.Failed(R.string.update_refused), fresh.state.value)
    }

    @Test fun aFailedCheckIsRetriedNextOpening() {
        publish(current to apk(current))
        val u = updater()
        u.checkIfDue()
        assertTrue(u.state.value is UpdateState.UpToDate)
        val asked = requests.size
        u.checkIfDue() // just checked
        assertEquals(asked, requests.size)
        // A newer release whose download fails, soon after that success.
        publish(current + 1 to apk(current + 1))
        downloadCode = 500
        u.check()
        assertTrue(u.state.value is UpdateState.Failed)
        downloadCode = 200
        updater().checkIfDue()
        assertTrue(app.store.pendingUpdate != null)
        // Off means off.
        reset(); requests.clear(); app.store.autoUpdate = false
        updater().checkIfDue()
        assertTrue(requests.isEmpty())
    }

    private val cut = 1024 * 1024 + 13 // Stop partway through an output buffer.
    private val large by lazy { apk(current + 1) + ByteArray(cut + 8192) { it.toByte() } }
    private val staging get() = File(dir, "download.apk")

    private fun transfer(from: Int = 0, until: Int = large.size, failure: Exception = IOException("dropped")): Response {
        val body = object : ByteArrayInputStream(large, from, until - from) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos == until && until < large.size) throw failure
                return super.read(b, off, len)
            }
        }
        return if (from == 0) Response(200, null, body)
        else Response(206, null, body, "bytes $from-${large.lastIndex}/${large.size}")
    }

    @Test @Config(sdk = [29, 35])
    fun repeatedDropsResumeAtTheLastWrittenByte() {
        publish(current + 1 to large)
        val u = updater()
        replies += transfer(until = cut)
        replies += transfer(cut, cut + 100, SocketTimeoutException())
        replies += transfer(cut + 100)
        u.checkIfDue()
        assertEquals(UpdateState.Failed(R.string.update_offline), u.state.value)
        assertNull(app.store.pendingUpdate)
        assertEquals(cut.toLong(), staging.length())
        u.checkIfDue()
        assertEquals(cut + 100L, staging.length())
        u.checkIfDue()
        assertEquals(listOf(0L, cut.toLong(), cut + 100L), offsets)
        val ready = u.state.value as UpdateState.Ready
        assertEquals(sha(large), sha(File(dir, ready.release.fileName).readBytes()))
        assertFalse(staging.exists())
    }

    @Test fun oneTimeoutBeforeHeadersKeepsTheRangeForTheNextCheck() {
        publish(current + 1 to large)
        val u = updater()
        replies += transfer(until = cut)
        u.checkIfDue()
        connectionFailure = SocketTimeoutException()
        u.checkIfDue()
        assertEquals(UpdateState.Failed(R.string.update_offline), u.state.value)
        assertEquals(cut.toLong(), staging.length())
        connectionFailure = null
        replies += transfer(cut)
        u.checkIfDue()
        assertEquals(listOf(0L, cut.toLong(), cut.toLong()), offsets)
        assertEquals(sha(large), (u.state.value as UpdateState.Ready).release.sha256)
    }

    @Test fun aSecondStallRestartsFromZeroEvenIfTheFirstReadTimesOut() {
        publish(current + 1 to large)
        val u = updater()
        replies += transfer(until = cut)
        replies += Response(429, null, null)
        replies += transfer(cut, cut, SocketTimeoutException())
        u.checkIfDue()
        u.checkIfDue()
        assertEquals(UpdateState.Failed(R.string.update_busy), u.state.value)
        assertEquals(cut.toLong(), staging.length())
        u.checkIfDue()
        assertEquals(UpdateState.Failed(R.string.update_offline), u.state.value)
        assertFalse(staging.exists())
        u.checkIfDue()
        assertEquals(listOf(0L, cut.toLong(), cut.toLong(), 0L), offsets)
        assertTrue(u.state.value is UpdateState.Ready)
    }

    @Test fun ignoredRangeOr416RestartsTheFileAndDigest() {
        for (reject in listOf(false, true)) {
            reset()
            offsets.clear()
            publish(current + 1 to large)
            val u = updater()
            replies += transfer(until = cut)
            if (reject) replies += Response(416, null, null)
            replies += transfer()
            u.check()
            u.check()
            assertTrue(u.state.value is UpdateState.Ready)
            assertEquals(if (reject) listOf(0L, cut.toLong(), 0L) else listOf(0L, cut.toLong()), offsets)
        }
    }

    @Test fun invalidOrUnrequestedRangesNeverUseThePrefix() {
        publish(current + 1 to large)
        val u = updater()
        for (range in listOf(null, "bytes 0-${large.lastIndex}/${large.size}", "bytes $cut-${large.lastIndex}/*")) {
            replies += transfer(until = cut)
            replies += Response(206, null, transfer(cut).body, range)
            u.check()
            u.check()
            assertEquals(UpdateState.Failed(R.string.update_corrupt), u.state.value)
            assertFalse(staging.exists())
        }
        replies += transfer(until = cut)
        replies += Response(416, null, null)
        replies += transfer(cut) // A full request after 416 must not accept a suffix.
        u.check()
        u.check()
        assertEquals(0L, offsets.last())
        assertEquals(UpdateState.Failed(R.string.update_corrupt), u.state.value)
        assertFalse(staging.exists())
    }

    @Test fun changedDigestOrStagingLengthForcesAFullRequest() {
        publish(current + 1 to large)
        val u = updater()
        replies += transfer(until = cut)
        replies += transfer(until = cut)
        u.check()
        staging.appendText("extra")
        u.check()
        val rebuilt = large.clone().apply { this[lastIndex]++ }
        publish(current + 1 to rebuilt)
        u.check()
        assertEquals(listOf(0L, 0L, 0L), offsets)
        assertEquals(sha(rebuilt), (u.state.value as UpdateState.Ready).release.sha256)
    }

    @Test fun resumedFileIsRehashedAndInspectedBeforeReplacingReady() {
        val (u, old) = readyUpdater()
        publish(current + 1 to large)
        replies += transfer(until = cut)
        replies += transfer(cut)
        u.check()
        java.io.RandomAccessFile(staging, "rw").use { it.write(0) }
        u.check()
        assertEquals(UpdateState.Ready(old), u.state.value)
        assertFalse(staging.exists())
        assertNull(app.store.rejectedUpdate)
        replies += transfer(until = cut)
        replies += transfer(cut)
        u.check()
        installed = setOf("different")
        u.check()
        assertEquals(sha(large), app.store.rejectedUpdate)
        assertEquals(UpdateState.Ready(old), u.state.value)
        assertEquals(old.sha256, sha(File(dir, old.fileName).readBytes()))
        assertFalse(staging.exists())
    }

    @Test fun restoreAndWithdrawalRemovePartialsAlongsideReady() {
        val (u, old) = readyUpdater()
        publish(current + 1 to large)
        replies += transfer(until = cut)
        u.check()
        assertTrue(staging.isFile)
        val fresh = updater()
        assertEquals(UpdateState.Ready(old), fresh.state.value)
        assertFalse(staging.exists())
        replies += transfer(until = cut)
        fresh.check()
        assertEquals(0L, offsets.last())
        assertTrue(staging.isFile)
        publish(current + 1 to apk(current + 1))
        fresh.check()
        assertFalse(staging.exists())
        assertEquals(UpdateState.Ready(old), fresh.state.value)
    }

    @Test fun installingReadyClearsThePartialEvenIfTheInstallIsCancelledOrFails() {
        val (u, old) = readyUpdater()
        publish(current + 1 to large)
        replies += transfer(until = cut)
        u.check()
        assertTrue(staging.isFile)
        u.install()
        assertEquals(UpdateState.Installing(old), u.state.value)
        assertFalse(staging.exists())
        u.onStatus(app.store.installSession, PackageInstaller.STATUS_FAILURE_ABORTED, null, null)
        assertEquals(UpdateState.Ready(old, R.string.update_cancelled), u.state.value)

        u.install()
        u.onStatus(app.store.installSession, PackageInstaller.STATUS_FAILURE_STORAGE, null, null)
        assertEquals(UpdateState.Ready(old, R.string.update_refused), u.state.value)
        assertEquals(old.sha256, sha(File(dir, old.fileName).readBytes()))
        u.check()
        assertEquals(0L, offsets.last())
        assertEquals(sha(large), (u.state.value as UpdateState.Ready).release.sha256)
    }

    @Test fun cancellationAndEarlyDropsDiscardStaging() {
        publish(current + 1 to large)
        val u = updater()
        replies += transfer(until = cut, failure = InterruptedIOException())
        replies += transfer(until = cut, failure = CancellationException())
        replies += transfer(until = 4096)
        repeat(3) {
            u.check()
            assertTrue(u.state.value is UpdateState.Failed)
            assertFalse(staging.exists())
        }
        assertEquals(listOf(0L, 0L, 0L), offsets)
    }

    @Test fun aListWithoutItsCacheIsFetchedWhole() {
        publish(current to apk(current))
        val u = updater()
        u.check()
        feedCache.delete()
        u.check()
        assertNull(requests.last().second)
        assertTrue(u.state.value is UpdateState.UpToDate)
    }

    @Test fun theAppOpensTheConfirmationWhileInFront() {
        app.store.autoUpdate = false // no real network from MainActivity.onStart
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        app.updater.offerConfirmation(confirm)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(confirm.action, shadowOf(activity).nextStartedActivity?.action)
        assertNull(app.updater.takeConfirmation()) // taken once
    }

    @Test fun anUpdateDoesNotChangeWhetherTheVpnRestarts() {
        app.store.updatingFrom = "x"
        app.store.disconnected = true
        BootReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(shadowOf(app).nextStartedService)
        assertFalse(Controls.restartsAutomatically(app.store))
    }
}
