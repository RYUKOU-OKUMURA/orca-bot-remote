package dev.okumura.orcaremote

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private fun Context.quickMemoIds() = AppWidgetManager.getInstance(this)
    .getAppWidgetIds(ComponentName(this, QuickMemoWidgetProvider::class.java))

class QuickMemoWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        synchronized(pendingCounts) { render(context, manager, ids) }
        val connection = context.connectionPreferences().savedConnection() ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                refreshQuickMemoWithinBroadcast(read = { refresh(context, connection) }, retry = {
                    WorkManager.getInstance(context).enqueueUniqueWork("refresh-quick-memo", ExistingWorkPolicy.KEEP,
                        OneTimeWorkRequestBuilder<QuickMemoWidgetWorker>()
                            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build())
                })
            } finally {
                pending.finish()
            }
        }
    }

    private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_quick_memo)
        fun link(id: Int, uri: String) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri), context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            views.setOnClickPendingIntent(id, PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        }
        link(R.id.memo, "orcaremote://quick-memo")
        link(R.id.voice, "orcaremote://quick-memo?voice=1")
        link(R.id.pending, "orcaremote://items")
        val count = context.connectionPreferences().getInt("widgetPending", -1)
        views.setTextViewText(R.id.pending, if (count >= 0) "判断待ち\n${count}件" else "判断待ち")
        manager.updateAppWidget(ids, views)
    }

    companion object {
        private val pendingCounts = WidgetPendingUpdates()

        internal fun startCountRead(context: Context, connection: Connection): (Int) -> Unit {
            val prefs = context.connectionPreferences()
            val sourceId = prefs.getString(NotificationConnectionId, "")
            val read = pendingCounts.start()
            return { count ->
                pendingCounts.publish(read, isCurrent = {
                    connection.matches(prefs.savedConnection()) && sourceId == prefs.getString(NotificationConnectionId, "")
                }) { updateCount(context, count) }
            }
        }

        internal fun resetCount(context: Context) = pendingCounts.reset { updateCount(context, -1) }

        internal suspend fun refresh(context: Context, connection: Connection) {
            val publish = startCountRead(context, connection)
            try {
                publish(OrcaApi(connection).items().items.count { it.status == "needs_you" })
            } catch (_: ApiFailure) {
                // Leave the last count visible if the Mac is unreachable.
            }
        }

        private fun updateCount(context: Context, count: Int) {
            val prefs = context.connectionPreferences()
            if (prefs.getInt("widgetPending", -1) == count) return
            prefs.edit { putInt("widgetPending", count) }
            val manager = AppWidgetManager.getInstance(context)
            val ids = context.quickMemoIds()
            if (ids.isNotEmpty()) QuickMemoWidgetProvider().render(context, manager, ids)
        }
    }
}

internal class WidgetPendingUpdates {
    private var next = 0L
    private var latest = 0L

    @Synchronized fun start(): Long = ++next

    @Synchronized fun publish(read: Long, isCurrent: () -> Boolean = { true }, write: () -> Unit) {
        if (read <= latest || !isCurrent()) return
        latest = read
        write()
    }

    @Synchronized fun reset(write: () -> Unit) {
        latest = ++next
        write()
    }
}

internal suspend fun refreshQuickMemoWithinBroadcast(read: suspend () -> Unit, retry: () -> Unit) {
    if (withTimeoutOrNull(7_000) { read() } == null) retry()
}

class QuickMemoWidgetWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        if (context.quickMemoIds().isNotEmpty()) {
            context.connectionPreferences().savedConnection()?.let { QuickMemoWidgetProvider.refresh(context, it) }
        }
        return Result.success()
    }
}
