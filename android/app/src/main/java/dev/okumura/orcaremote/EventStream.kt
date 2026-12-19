package dev.okumura.orcaremote

import java.io.BufferedReader
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onSubscription
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

internal data class StreamEvent(val event: String, val data: String)

// BufferedReader joins packet fragments and recognizes LF, CRLF and CR.
internal suspend fun readEvents(reader: BufferedReader, receive: suspend (StreamEvent) -> Unit) {
    var event = ""
    val data = mutableListOf<String>()
    var first = true
    while (true) {
        val raw = reader.readLine() ?: return
        val line = if (first) raw.removePrefix("\uFEFF") else raw
        first = false
        if (line.isEmpty()) {
            if (data.isNotEmpty()) receive(StreamEvent(event.ifEmpty { "message" }, data.joinToString("\n")))
            event = ""
            data.clear()
        } else {
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (line.substringBefore(':')) {
                "event" -> event = value
                "data" -> data.add(value)
            }
        }
    }
}

@Serializable private data class ReadyEvent(val at: Long)
@Serializable internal data class ChangeEvent(
    val items: Boolean,
    val summary: Boolean,
    val bots: Boolean,
    val at: Long,
    val board: Boolean = false,
    val memoTasks: Boolean = false,
    /** PC tabs opened or closed; only chat lists follow it. */
    val chats: Boolean = false,
)

internal enum class SyncTarget { NOTIFICATIONS, BOARD, BOTH }

internal fun StreamEvent.changes(): ChangeEvent? = try {
    when (event) {
        "ready" -> apiJson.decodeFromString<ReadyEvent>(data).let { allChanges.copy(at = it.at) }
        "change" -> apiJson.decodeFromString<ChangeEvent>(data)
        else -> null
    }
} catch (_: SerializationException) { null }

internal fun ChangeEvent.syncTarget(): SyncTarget? = when {
    bots || (board && (items || summary)) -> SyncTarget.BOTH
    board -> SyncTarget.BOARD
    items || summary -> SyncTarget.NOTIFICATIONS
    else -> null
}

internal enum class ScreenUpdates {
    BOTS, CHATS, ITEMS, SUMMARY, TASKS, BOARD;

    fun affected(change: ChangeEvent): Boolean = when (this) {
        BOTS -> change.bots || change.items
        CHATS -> change.bots || change.items || change.chats
        ITEMS -> change.items
        SUMMARY -> change.summary
        TASKS -> change.memoTasks
        BOARD -> change.board
    }
}

private val allChanges = ChangeEvent(items = true, summary = true, bots = true, at = 0, board = true, memoTasks = true, chats = true)

/** Every change reaches open screens; only [syncTarget] changes also refresh notifications and widgets. */
internal suspend fun deliver(change: ChangeEvent, publish: suspend (ChangeEvent) -> Unit, sync: suspend (SyncTarget) -> Unit) {
    publish(change)
    change.syncTarget()?.let { sync(it) }
}

internal object ForegroundUpdates {
    private val changes = MutableSharedFlow<Pair<Connection, ChangeEvent>>()

    suspend fun publish(connection: Connection, change: ChangeEvent) {
        // Deliver before screen-specific conflation, so unrelated flags cannot replace this update.
        changes.emit(connection to change)
    }

    fun forScreen(connection: Connection, updates: ScreenUpdates) = changes
        .onSubscription { emit(connection to allChanges) }
        .filter { (source, change) -> source.matches(connection) && updates.affected(change) }
}

internal fun reconnectDelay(failures: Int) = when (failures) {
    0 -> 3_000L
    1 -> 6_000L
    2 -> 12_000L
    3 -> 30_000L
    else -> 60_000L
}

private enum class End { RETRY, NETWORK_CHANGED, STOP }

internal suspend fun listenToEvents(
    newCall: () -> Call,
    networkChanged: ReceiveChannel<Unit>,
    reconnectNow: ReceiveChannel<Unit>,
    readerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    onChange: suspend (ChangeEvent) -> Unit,
) = coroutineScope {
    var failures = 0
    while (isActive) {
        val call = newCall()
        val end = coroutineScope {
            val reader = async(readerDispatcher) {
                try {
                    call.execute().use { response ->
                        when {
                            response.code == 401 || response.code == 404 -> End.STOP
                            response.isSuccessful && response.body.contentType()?.subtype == "event-stream" -> {
                                readEvents(response.body.charStream().buffered()) { event ->
                                    event.changes()?.let { change ->
                                        failures = 0
                                        onChange(change)
                                    }
                                }
                                End.RETRY
                            }
                            else -> End.RETRY
                        }
                    }
                } catch (_: IOException) { End.RETRY }
            }
            try {
                select {
                    reader.onAwait { it }
                    networkChanged.onReceive { End.NETWORK_CHANGED }
                }
            } finally {
                call.cancel() // Unblock a stalled socket on service stop, settings change or network handover.
                reader.cancel()
            }
        }
        when (end) {
            End.STOP -> return@coroutineScope
            End.NETWORK_CHANGED -> failures = 0
            End.RETRY -> {
                val interrupted = withTimeoutOrNull(reconnectDelay(failures)) {
                    select<Unit> {
                        networkChanged.onReceive { }
                        // The rendezvous channel accepts an unlock only during backoff.
                        reconnectNow.onReceive { }
                    }
                } != null
                failures = if (interrupted) 0 else (failures + 1).coerceAtMost(4)
            }
        }
    }
}

internal class UnlockRefreshCooldown {
    private var lastRefresh: Long? = null

    fun take(now: Long): Boolean {
        if (lastRefresh?.let { now - it < 15_000 } == true) return false
        lastRefresh = now
        return true
    }
}
