package com.muunkk.connectanytime

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 35])
class WidgetRefreshTest {
    @Test fun refreshFollowsCurrentBindingsForOurReceiver() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val widget = AppWidgetProviderInfo().apply { provider = ComponentName(app, ConnectWidgetReceiver::class.java) }
        val other = AppWidgetProviderInfo().apply { provider = ComponentName("other.app", "other.app.Widget") }
        val glance = GlanceAppWidgetManager(app)

        suspend fun checkBindings(vararg expected: Int) {
            assertEquals(expected.isNotEmpty(), ConnectWidget.hasWidgets(app))
            val ids = glance.getGlanceIds(ConnectWidget::class.java)
            assertEquals(expected.toSet(), ids.map(glance::getAppWidgetId).toSet())
        }

        manager.addInstalledProvider(widget)
        checkBindings()
        manager.addBoundWidget(1, widget)
        checkBindings(1)
        manager.addBoundWidget(2, widget)
        checkBindings(1, 2)
        // Robolectric has no unbind helper. Reassign the IDs while the provider stays registered.
        manager.addBoundWidget(1, other)
        checkBindings(2)
        manager.addBoundWidget(2, other)
        checkBindings()
    }
}
