package com.muunkk.connectanytime

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Looper
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAppWidgetManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Instrumenting WorkManager gives this class a sandbox of its own. A drawn widget keeps following ConnectApp's shared
 * flows after its test ends, which tests counting those followers would see.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], instrumentedPackages = ["androidx.work"])
class WorkManagerStartupTest {
    private val app = ApplicationProvider.getApplicationContext<ConnectApp>()
    private fun field(name: String) = WorkManagerImpl::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** WorkManager outlives the test that started it, still tied to that test's app. Its files are gone, so the wait can fail. */
    @Before fun forgetWorkManager() {
        runCatching { WorkManager.getInstance(app).getWorkInfosByTag("startup-test").get(10, TimeUnit.SECONDS) }
        field("sDefaultInstance").set(null, null)
        field("sDelegatedInstance").set(null, null)
    }

    @Test fun startsInTheBackgroundWithoutAWidgetOrTheStartupInitializer() {
        val provider = ComponentName(app, "androidx.startup.InitializationProvider")
        val metadata = app.packageManager.getProviderInfo(provider, PackageManager.GET_META_DATA).metaData
        assertFalse(metadata.containsKey("androidx.work.WorkManagerInitializer"))

        // While another thread holds WorkManager's lock, only a launch that starts it in the background can return.
        val held = CountDownLatch(1)
        val launched = CountDownLatch(1)
        var returned = false
        val holder = thread {
            synchronized(field("sLock").get(null)!!) {
                held.countDown()
                returned = launched.await(5, TimeUnit.SECONDS)
            }
        }
        assertTrue(held.await(5, TimeUnit.SECONDS))
        app.onCreate()
        launched.countDown()
        holder.join()
        assertTrue("Launch waited for WorkManager", returned)

        // The context overload would start WorkManager itself, masking a missing startup launch.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            @Suppress("DEPRECATION")
            val started = try {
                WorkManager.getInstance()
            } catch (e: IllegalStateException) {
                if (System.nanoTime() >= deadline) throw e
                Thread.sleep(10)
                continue
            }
            assertSame(started, WorkManager.getInstance(app))
            started.getWorkInfosByTag("startup-test").get(10, TimeUnit.SECONDS)
            return
        }
    }

    /** The whole path a launcher uses: update broadcast, Glance's WorkManager session, then the drawn widget. */
    @Config(shadows = [DrawnWidgets::class])
    @Test fun drawsAWidgetAndOneAddedAfterItWasRemoved() {
        val manager = AppWidgetManager.getInstance(app)
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, ConnectWidgetReceiver::class.java); minWidth = 280; minHeight = 110
        }
        val receiver = ConnectWidgetReceiver()
        val actions = IntentFilter(AppWidgetManager.ACTION_APPWIDGET_UPDATE).apply { addAction(AppWidgetManager.ACTION_APPWIDGET_DELETED) }
        ContextCompat.registerReceiver(app, receiver, actions, ContextCompat.RECEIVER_EXPORTED)
        DrawnWidgets.views.clear()
        try {
            for (id in 1..2) {
                shadowOf(manager).addInstalledProvider(info)
                shadowOf(manager).addBoundWidget(id, info)
                app.sendBroadcast(Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE).putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, intArrayOf(id)))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while (DrawnWidgets.views[id] == null && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                    Thread.sleep(10)
                }
                val drawn = DrawnWidgets.views[id]
                assertNotNull("Widget $id was not drawn", drawn)
                assertNotNull(drawn!!.apply(app, FrameLayout(app)))
                app.sendBroadcast(Intent(AppWidgetManager.ACTION_APPWIDGET_DELETED).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                shadowOf(Looper.getMainLooper()).idle()
                ShadowAppWidgetManager.reset()
            }
        } finally {
            app.unregisterReceiver(receiver)
        }
    }
}

/** Keeps what was sent to the launcher. Robolectric's own version would try to inflate it at once. */
@Implements(AppWidgetManager::class)
class DrawnWidgets : ShadowAppWidgetManager() {
    @Implementation override fun updateAppWidget(id: Int, views: RemoteViews) { DrawnWidgets.views[id] = views }
    @Implementation override fun updateAppWidget(ids: IntArray, views: RemoteViews) { ids.forEach { DrawnWidgets.views[it] = views } }

    companion object { val views = ConcurrentHashMap<Int, RemoteViews>() }
}
