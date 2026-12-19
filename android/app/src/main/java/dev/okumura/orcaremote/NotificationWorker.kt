package dev.okumura.orcaremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.LocalTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val NotificationsEnabled = "notificationsEnabled"
internal const val NotifiedItems = "notifiedItems"
internal val notificationSettingsMutex = Mutex()
internal const val NotificationScheme = "orca-notification"
private const val NotificationWork = "orca-notifications"

internal fun periodicSyncTarget(connected: Boolean, notifications: Boolean, widget: Boolean): SyncTarget? = when {
    !connected -> null
    notifications -> SyncTarget.BOTH
    widget -> SyncTarget.BOARD
    else -> null
}

private fun Context.periodicSyncTarget(): SyncTarget? {
    val prefs = connectionPreferences()
    return periodicSyncTarget(prefs.savedConnection() != null, prefs.getBoolean(NotificationsEnabled, true),
        hasSecretaryBoardWidget())
}

internal fun scheduleNotifications(context: Context) {
    val work = WorkManager.getInstance(context)
    val target = context.periodicSyncTarget()
    if (target != null) {
        val request = PeriodicWorkRequestBuilder<NotificationWorker>(15, TimeUnit.MINUTES)
            // The widget provider already fetches the board when it is placed.
            .setInitialDelay(if (target == SyncTarget.BOARD) 15 else 0, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        work.enqueueUniquePeriodicWork(NotificationWork, ExistingPeriodicWorkPolicy.KEEP, request)
    } else {
        work.cancelUniqueWork(NotificationWork)
    }
}

class NotificationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val target = withContext(Dispatchers.Main.immediate) {
            applicationContext.periodicSyncTarget().also {
                // Serialize this check and cancellation with widget and settings callbacks.
                if (it == null) WorkManager.getInstance(applicationContext).cancelUniqueWork(NotificationWork)
            }
        } ?: return Result.success()
        val retryBoard = if (target == SyncTarget.BOARD) SecretaryBoardWidgetProvider.refresh(applicationContext)
            else NotificationSync.sync(applicationContext, target)
        return if (retryBoard && runAttemptCount < 2) Result.retry() else Result.success()
    }
}

private val PendingItem.itemKey get() = "$bot:$number"

private suspend fun <T> readOrNull(read: suspend () -> T): T? = try { read() } catch (_: ApiFailure) { null }

internal object NotificationSync {
    // Serialize SSE and periodic snapshots without blocking settings changes during network I/O.
    private val syncMutex = Mutex()

    suspend fun sync(context: Context, target: SyncTarget = SyncTarget.BOTH) = withContext(Dispatchers.IO) {
        syncMutex.withLock { checkChanges(context, target) }
    }

    private suspend fun checkChanges(context: Context, target: SyncTarget) = coroutineScope {
        val prefs = context.connectionPreferences()
        val (connection, connectionId) = notificationSettingsMutex.withLock {
            val saved = prefs.enabledConnection() ?: return@coroutineScope false
            saved to prefs.getString(NotificationConnectionId, "")
        }
        val board = if (target != SyncTarget.NOTIFICATIONS) async { SecretaryBoardWidgetProvider.refresh(context) } else null
        if (target != SyncTarget.BOARD) checkNotifications(context, prefs, connection, connectionId)
        board?.await() == true
    }

    private suspend fun checkNotifications(context: Context, prefs: SharedPreferences, connection: Connection,
                                           connectionId: String?) = coroutineScope {
        createNotificationChannels(context)
        val api = OrcaApi(connection)
        val itemsRequest = async {
            val publish = QuickMemoWidgetProvider.startCountRead(context, connection)
            readOrNull { api.items().items.also { items -> publish(items.count { it.status == "needs_you" }) } }
        }
        val items = itemsRequest.await()
        val previous = prefs.notificationHistory()
        val manager = context.getSystemService(NotificationManager::class.java)
        fun delivery(): String? {
            val details = prefs.notificationPrefs()
            val now = LocalTime.now()
            return notificationChannel(details.quietAt(now.hour, now.minute)).takeIf {
                manager.areNotificationsEnabled() && (manager.getNotificationChannel(it)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE
            }
        }
        val fresh = decideNotifications(previous, items, canNotifyItems = delivery() != null).newItems.map { it.notificationKey }.toSet()
        val details = items.orEmpty().filter { it.status == "needs_you" && it.notificationKey in fresh }.map { item ->
            async { item.itemKey to readOrNull { api.item(item.bot, item.number) } }
        }.awaitAll().toMap()
        // A new item whose detail could not be read, or no longer waits, is left out of the history too:
        // it is checked again next time instead of being recorded as notified.
        val confirmed = items?.mapNotNull { item ->
            if (item.status != "needs_you" || item.notificationKey !in fresh) item else confirmedItem(item, details[item.itemKey])
        }
        notificationSettingsMutex.withLock {
            ensureActive()
            if (!connection.matches(prefs.enabledConnection()) || connectionId != prefs.getString(NotificationConnectionId, "")) return@withLock
            val itemChannel = delivery()
            val decision = decideNotifications(previous, confirmed, canNotifyItems = itemChannel != null)
            if (decision.history != previous && !prefs.editHistory(decision.history).commit()) {
                prefs.editHistory(previous).apply()
                return@withLock
            }
            decision.newItems.forEach { item ->
                val detail = details[item.itemKey]
                val target = notificationTarget("item", item.bot, item.number.toString())
                val question = detail?.question
                val asks = question?.questions.orEmpty()
                val answerId = notificationAnswerId(detail)
                manager.post(context, itemChannel!!, target, "判断待ち：${item.bot}",
                    asks.map { it.prompt }.filter(String::isNotBlank).joinToString("\n").ifBlank { question?.text?.ifBlank { null } ?: item.title }) {
                    // Without the question's ID (an older server) the notification only opens the card.
                    // Label-only buttons are ambiguous when an item asks several questions.
                    if (answerId != null) addResponseActions(context, target, asks.singleOrNull()?.options?.map { it.label }.orEmpty(), answerId)
                }
            }
            if (decision.remainingItems > 0) {
                manager.post(context, itemChannel!!, notificationTarget("items"), "判断待ち", "ほか ${decision.remainingItems} 件")
            }
        }
    }
}

internal fun Connection.matches(other: Connection?) = url == other?.url && token == other.token

internal fun SharedPreferences.enabledConnection() =
    if (getBoolean(NotificationsEnabled, true)) savedConnection() else null

private fun SharedPreferences.notificationHistory() = NotificationHistory(getStringSet(NotifiedItems, null))

private fun SharedPreferences.editHistory(history: NotificationHistory): SharedPreferences.Editor =
    edit().putStringSet(NotifiedItems, history.items)

internal fun createNotificationChannels(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    // Channels of the reply and summary notifications this app no longer posts.
    listOf("chat-replies", "summaries").forEach(manager::deleteNotificationChannel)
    manager.createNotificationChannels(
        listOf(
            NotificationChannel(ItemsChannel, "判断待ち", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(QuietChannel, "おやすみ中の通知", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
            },
            NotificationChannel(RealtimeChannel, "リアルタイム接続", NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
    )
}

internal fun notificationTarget(screen: String, vararg path: String): Uri =
    Uri.Builder().scheme(NotificationScheme).authority(screen).apply { path.forEach(::appendPath) }.build()

internal fun NotificationManager.post(context: Context, channel: String, target: Uri, title: String, text: String,
                                      configure: Notification.Builder.() -> Unit = {}) {
    val intent = Intent(context, MainActivity::class.java)
        .setData(target)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    notify(target.toString(), 0, Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.orca_notification)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setContentIntent(pending)
        .setAutoCancel(true)
        .apply(configure)
        .build())
}
