package dev.okumura.orcaremote

import java.io.BufferedReader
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
        BOARD -> change.board || change.bots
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
