package com.muunkk.connectanytime

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], shadows = [RefusedStartTest.NoNativeLoad::class])
class RefusedStartTest {
    @Implements(NativeBridge::class, isInAndroidSdk = false)
    class NoNativeLoad {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
        }
    }

    private val app: ConnectApp get() = ApplicationProvider.getApplicationContext()

    @After fun awaitWorkManagerStartup() {
        // Drain background SQLite startup before Robolectric switches SDKs.
        val application = ApplicationProvider.getApplicationContext<Application>()
        if (application is Configuration.Provider) {
            WorkManager.getInstance(application).getWorkInfosByTag("startup-test").get(10, TimeUnit.SECONDS)
        }
    }

    private fun refuse(next: String? = null, sticky: Boolean = false) {
        val controller = Robolectric.buildService(ConnectVpnService::class.java).create()
        val service = controller.get()
        fun executor(name: String) = ConnectVpnService::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(service) as ExecutorService
        val queue = executor("queue")
        val deadlines = executor("deadlines")
        val intent = if (sticky) null else Intent(ConnectVpnService.AUTOMATIC)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
        if (next != null) {
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(next), 0, 2))
            queue.submit {}.get(5, TimeUnit.SECONDS)
        }
        controller.destroy()
        assertTrue(queue.awaitTermination(5, TimeUnit.SECONDS))
        assertTrue(deadlines.isShutdown)
    }

    @Test fun repeatedRefusalsKeepTheErrorAndOnlyLogOnSchedule() {
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notices = app.getSystemService(NotificationManager::class.java)
        app.store.running = true
        refuse()
        assertFalse(app.store.running)
        val first = app.log.state.value
        assertTrue(first.last().endsWith(app.getString(R.string.refused_first, app.getString(R.string.refusal))))
        assertTrue(notices.activeNotifications.any { it.id == Notices.ENDED })
        Notices.clear(app)
        refuse(ConnectVpnService.ARM, sticky = true)
        assertEquals(first, app.log.state.value)
        assertEquals(StartRule.REFUSAL, ConnectApp.state.value.error)
        val since = app.store.prefs.getLong("refusedSince", 0)
        app.store.prefs.edit().putLong("refusedLogged", since - 1_800_000).commit()
        refuse()
        assertEquals(3L, app.store.prefs.getLong("refusedCount", 0))
        assertFalse(notices.activeNotifications.any { it.id == Notices.ENDED })
        assertEquals(first.size + 1, app.log.state.value.size)
        assertTrue(app.log.state.value.last().endsWith(app.getString(R.string.refused_still, 3, java.util.Date(since).toString())))
    }

    @Test fun disconnectAfterRefusalStillLogsOut() {
        app.store.disconnected = true
        app.store.prefs.edit().putString("session", "synthetic").commit()
        refuse(ConnectVpnService.DISCONNECT)
        assertTrue(app.store.disconnected)
        assertFalse(app.store.hasSession)
        assertNull(ConnectApp.state.value.error)
        assertTrue(app.log.state.value.last().endsWith(app.getString(R.string.disconnected)))
    }

    @Test fun manualConnectAfterRefusalCanStartAndFinish() {
        app.store.disconnected = true
        refuse(ConnectVpnService.CONNECT)
        assertFalse(app.store.disconnected)
        assertFalse(app.store.prefs.contains("refusedCount"))
        // Empty account stops the real start before it can reach JNI.
        assertEquals(app.getString(R.string.enter_account), ConnectApp.state.value.error)
    }
}
