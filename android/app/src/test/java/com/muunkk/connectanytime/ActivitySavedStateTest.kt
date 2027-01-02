package com.muunkk.connectanytime

import android.os.Bundle
import android.os.Parcel
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], qualifiers = "w411dp-h891dp-xhdpi")
class ActivitySavedStateTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun repeatedRestoresKeepScrollAndDialogWithoutAccumulatingRows() {
        val app = ApplicationProvider.getApplicationContext<ConnectApp>()
        app.store.prefs.edit().clear().putBoolean("autoUpdate", false).commit()
        app.log.add((1..1500).joinToString("\n") { "Event $it" })
        app.log.flush()
        fun build() = Robolectric.buildActivity(MainActivity::class.java)
        var activity = build().setup()
        try {
            compose.onNodeWithText(app.getString(R.string.activity)).performScrollTo().performClick()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1000)
            compose.onNodeWithContentDescription(app.getString(R.string.clear_activity)).performClick()
            // Feed each decoded save into the next recreation. Reusing one seed hides the leak.
            val sizes = List(4) {
                compose.onNodeWithText(app.getString(R.string.clear_title)).assertIsDisplayed()
                val state = Bundle()
                activity.pause().stop().saveInstanceState(state).destroy()
                val parcel = Parcel.obtain()
                try {
                    parcel.writeBundle(state)
                    parcel.setDataPosition(0)
                    activity = build().setup(parcel.readBundle(javaClass.classLoader)!!)
                    parcel.dataSize()
                } finally {
                    parcel.recycle()
                }
            }
            assertEquals(listOf(sizes.first()), sizes.distinct())
            compose.onNodeWithText(app.getString(R.string.cancel)).performClick()
            compose.onNodeWithText("Event 501").assertIsDisplayed()
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
