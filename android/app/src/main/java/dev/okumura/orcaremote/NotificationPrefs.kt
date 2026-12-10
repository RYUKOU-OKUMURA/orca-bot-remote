package dev.okumura.orcaremote

import android.content.SharedPreferences
import kotlinx.serialization.Serializable

internal const val ItemsChannel = "pending-items"
internal const val QuietChannel = "quiet-updates"
internal const val RealtimeChannel = "realtime-status"

@Serializable
internal data class NotificationPrefs(
    val quietHours: Boolean = true,
    val startMinute: Int = 22 * 60,
    val endMinute: Int = 7 * 60,
    val realtime: Boolean = true,
) {
    init {
        require(startMinute in 0 until 24 * 60 && endMinute in 0 until 24 * 60)
    }

    fun quietAt(hour: Int, minute: Int) = quietHours && isQuietHours(hour, minute, startMinute, endMinute)
}

internal inline fun <reified T> readNotificationJson(read: () -> String?): T? =
    runCatching { read()?.let { apiJson.decodeFromString<T>(it) } }.getOrNull()

internal fun SharedPreferences.notificationPrefs() =
    readNotificationJson<NotificationPrefs> { getString("notificationDetails", null) } ?: NotificationPrefs()

internal fun isQuietHours(hour: Int, minute: Int, startMinute: Int, endMinute: Int): Boolean {
    val now = hour * 60 + minute
    return if (startMinute > endMinute) now >= startMinute || now < endMinute else now in startMinute until endMinute
}

internal fun notificationChannel(quiet: Boolean) = if (quiet) QuietChannel else ItemsChannel
