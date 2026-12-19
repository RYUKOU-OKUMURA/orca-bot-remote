package dev.okumura.orcaremote

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

// Main-thread only. A queued foreground start must promote itself before it can be stopped.
private var stopPromotedStart: (() -> Unit)? = null

internal fun reconcileNotifications(context: Context) {
    val prefs = context.connectionPreferences()
    val enabled = prefs.enabledConnection() != null
    scheduleNotifications(context)
    val service = Intent(context, RealtimeNotificationService::class.java)
    if (enabled && prefs.notificationPrefs().realtime) {
        // Background starts can be denied even after a boot/update broadcast.
        runCatching { context.startForegroundService(service) }
    } else stopPromotedStart?.invoke()
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            reconcileNotifications(context)
        }
    }
}

class RealtimeNotificationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        CoroutineExceptionHandler { _, failure ->
            android.util.Log.w("OrcaNotifications", "Realtime sync stopped: ${failure.javaClass.simpleName}")
            stopPromotedStart?.invoke()
        })
    private val networkChanged = Channel<Unit>(Channel.CONFLATED)
    private val reconnectNow = Channel<Unit>(Channel.RENDEZVOUS)
    private val unlockRefresh = UnlockRefreshCooldown()
    private var unlockReceiverRegistered = false
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_PRESENT) return
            val reconnecting = reconnectNow.trySend(Unit).isSuccess
            val refreshAllowed = context.hasSecretaryBoardWidget() && unlockRefresh.take(SystemClock.elapsedRealtime())
            // A reconnect triggered by this unlock will refresh the board on ready.
            if (refreshAllowed && !reconnecting) {
                SecretaryBoardWidgetProvider.requestRefresh(context)
            }
        }
    }
    private var loop: Job? = null
    private var connected: Connection? = null
    private lateinit var connectivity: ConnectivityManager
    private var callbackRegistered = false
    private var lastNetwork: Network? = null
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network != lastNetwork) networkChanged.trySend(Unit)
            lastNetwork = network
        }

        override fun onLost(network: Network) {
            if (network == lastNetwork) lastNetwork = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannels(this)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val status = Notification.Builder(this, RealtimeChannel)
            .setSmallIcon(R.drawable.orca_notification)
            .setContentTitle("Mac mini の通知を待機中")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, status, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
            } else startForeground(1, status)
        }
        if (promoted.isFailure) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        stopPromotedStart = { stopSelf(startId) }
        val prefs = connectionPreferences()
        val connection = prefs.enabledConnection()
        if (connection == null || !prefs.notificationPrefs().realtime) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!unlockReceiverRegistered) {
            // System UI sends this protected broadcast under its own UID.
            ContextCompat.registerReceiver(
                this, unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_EXPORTED,
            )
            unlockReceiverRegistered = true
        }
        if (!connection.matches(connected) || loop?.isActive != true) {
            loop?.cancel()
            connected = connection
            if (!callbackRegistered) {
                connectivity = getSystemService(ConnectivityManager::class.java)
                callbackRegistered = runCatching {
                    lastNetwork = connectivity.activeNetwork
                    connectivity.registerDefaultNetworkCallback(callback)
                }.isSuccess
            }
            loop = scope.launch {
                listenToEvents(OrcaApi(connection)::eventsCall, networkChanged, reconnectNow) { change ->
                    deliver(change, { ForegroundUpdates.publish(connection, it) }) {
                        NotificationSync.sync(this@RealtimeNotificationService, it)
                    }
                }
                stopPromotedStart?.invoke()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopPromotedStart = null
        scope.cancel()
        if (callbackRegistered) connectivity.unregisterNetworkCallback(callback)
        if (unlockReceiverRegistered) unregisterReceiver(unlockReceiver)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
