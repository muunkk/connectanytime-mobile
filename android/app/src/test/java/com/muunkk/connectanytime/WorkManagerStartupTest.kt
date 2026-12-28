package com.muunkk.connectanytime

import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class WorkManagerStartupTest {
    @Test fun startsWithoutAWidgetAndWithoutTheStartupInitializer() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        val provider = ComponentName(app, "androidx.startup.InitializationProvider")
        val metadata = app.packageManager.getProviderInfo(provider, PackageManager.GET_META_DATA).metaData
        assertFalse(metadata.containsKey("androidx.work.WorkManagerInitializer"))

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
}
