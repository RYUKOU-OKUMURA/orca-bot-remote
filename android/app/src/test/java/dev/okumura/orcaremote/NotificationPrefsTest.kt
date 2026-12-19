package dev.okumura.orcaremote

import org.junit.Assert.*
import org.junit.Test

class NotificationPrefsTest {
    @Test fun periodicWorkKeepsBoardSyncWithNotificationsOffAndWidgetPlaced() {
        assertEquals(SyncTarget.BOARD, periodicSyncTarget(connected = true, notifications = false, widget = true))
        assertEquals(null, periodicSyncTarget(connected = true, notifications = false, widget = false))
        assertEquals(SyncTarget.BOTH, periodicSyncTarget(connected = true, notifications = true, widget = false))
        assertEquals(null, periodicSyncTarget(connected = false, notifications = true, widget = true))
    }

    @Test fun unreadableStoredSettingsAndHistoryFallBack() {
        assertNull(readNotificationJson<NotificationPrefs> { "broken" })
        assertNull(readNotificationJson<NotificationPrefs> { """{"startMinute":1440}""" })
        assertNull(readNotificationJson<NotificationPrefs> { throw ClassCastException() })
        val valid = NotificationPrefs(realtime = false)
        assertEquals(valid, readNotificationJson<NotificationPrefs> { apiJson.encodeToString(valid) })
    }

    @Test fun overnightBoundariesAndDisabledHours() {
        val prefs = NotificationPrefs()
        assertTrue(prefs.quietAt(22, 0))
        assertTrue(prefs.quietAt(6, 59))
        assertFalse(prefs.quietAt(7, 0))
        assertFalse(prefs.quietAt(21, 59))
        assertFalse(prefs.copy(quietHours = false).quietAt(23, 0))
    }

    @Test fun sameDayAndEqualTimes() {
        val prefs = NotificationPrefs(startMinute = 780, endMinute = 840)
        assertTrue(prefs.quietAt(13, 0))
        assertTrue(prefs.quietAt(13, 59))
        assertFalse(prefs.quietAt(14, 0))
        assertFalse(prefs.copy(startMinute = 840).quietAt(14, 0))
    }

    @Test fun onlyPendingItemsAreDeliveredAndQuietHoursMakeThemSilent() {
        assertEquals(ItemsChannel, notificationChannel(false))
        assertEquals(QuietChannel, notificationChannel(true))
    }
}
