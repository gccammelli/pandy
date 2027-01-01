package io.github.gccammelli.pandy

import android.app.Application
import android.app.NotificationManager
import android.provider.Settings
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrinterStatusChannelTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(NotificationManager::class.java)

    @Test fun theSettingsOpenOnAChannelThatExists() {
        val intent = app.printerStatusSettings()
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(app.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        val channel = manager.getNotificationChannel(intent.getStringExtra(Settings.EXTRA_CHANNEL_ID))
        assertEquals("Printer status", channel.name.toString())
    }

    @Test fun theStatusIsOffWhenItsChannelOrEveryNotificationIsBlocked() {
        assertTrue(app.printerStatusShown())
        // What the user's switch does in Android's settings: Pandy can't lower an importance itself.
        app.printerStatusSettings()
        manager.getNotificationChannel("watch").importance = NotificationManager.IMPORTANCE_NONE
        assertFalse(app.printerStatusShown())
        manager.getNotificationChannel("watch").importance = NotificationManager.IMPORTANCE_LOW
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(app.printerStatusShown())
    }
}
