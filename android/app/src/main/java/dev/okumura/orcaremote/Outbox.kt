package dev.okumura.orcaremote

import android.app.NotificationManager
import android.content.Context
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
internal data class ItemRef(val bot: String, val number: Long)

/** The whole answer to one waiting item, as the owner gave it to the question they were shown. */
internal data class Answer(
    val connection: Connection,
    val item: ItemRef,
    val questionId: String?,
    /** What the server gets. */
    val text: String,
    /** What the line above the message box says of it. */
    val said: String = text,
    /** The [Work] it came from. */
    val work: String = "",
)

internal enum class OutState { HELD, SENDING, FAILED, UNKNOWN, DONE, CHANGED }

/**
 * An [Answer] on its way. HELD: can be taken back for [undoTime]. FAILED: known not to have arrived. UNKNOWN: may have arrived.
 * DONE: that question is over. CHANGED: the server refused it, as the item asks something else by now.
 */
internal data class Outgoing(
    val id: Long, val answer: Answer, val state: OutState, val heldAt: Long, val undoTime: Long = 0,
    val sentAt: Long = Long.MAX_VALUE, val doneAt: Long = Long.MAX_VALUE, val error: ApiError? = null,
    /** News for the owner that needs nothing from them. */
    val notice: String? = null,
    /** An earlier try may have arrived, so this one never counts as FAILED. */
    val unsure: Boolean = false,
) {
    /** The owner has something to do about it, or can. */
    val pressing get() = state == OutState.FAILED || state == OutState.UNKNOWN || state == OutState.HELD

    /** On its way, or there. */
    val given get() = state == OutState.HELD || state == OutState.SENDING || state == OutState.DONE
}

/** The bots with the items of each that wait; [at] is when each bot's number was read. */
internal data class CountedBots(val bots: List<Bot>, val at: Map<String, Long>)

/** The server gives the same board to everyone for three seconds, after a read that takes a while itself. */
private const val SharedBoardTime = 10_000L

/**
 * Answers that are not settled yet. Lives as long as the process, so neither a new activity nor another screen loses one, and
 * is never stored: an answer that was not sent when the app died leaves its item waiting. Main thread only.
 */
internal class Outbox(
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val read: suspend (Answer) -> ItemDetail,
    /** Its question is over: whatever shows the item has to read again. [asksAnew]: the item waits with another one. */
    private val over: suspend (Outgoing, asksAnew: Boolean) -> Unit = { _, _ -> },
    private val post: suspend (Answer) -> Unit,
) {
    /** At most one per item besides the DONE ones, which stay to hide their item from lists read too early. */
    var entries by mutableStateOf(emptyList<Outgoing>())
        private set
    private var lastId = 0L
    private var undoing: Job? = null

    /** The one to show: what can be taken back, as only that runs out, then what went wrong, then news. */
    val shown: Outgoing?
        get() = entries.firstOrNull { it.state == OutState.HELD }
            ?: entries.firstOrNull { it.state == OutState.FAILED || it.state == OutState.UNKNOWN } ?: entries.firstOrNull { it.notice != null }

    /** Sends [answer] after [undoTime], or with the next one, or when the app is left. */
    fun hold(answer: Answer, undoTime: Long) {
        flush()
        val entry = add(answer, undoTime)
        undoing = scope.launch {
            delay(undoTime)
            send(entry.id)
        }
    }

    /** [entry] as long as it is what the owner was shown: the line that shows it can still be pressed while it slides away. */
    fun current(entry: Outgoing) = entries.firstOrNull { it.id == entry.id && it.state == entry.state }

    /** Takes back [entry], unless it is no longer held. */
    fun undo(entry: Outgoing): Answer? {
        val held = current(entry) ?: return null
        undoing?.cancel()
        entries = entries - held
        return held.answer
    }

    /** The app went out of sight. [recreating]: only its activity did, as when the phone is turned. */
    fun appLeft(recreating: Boolean) {
        if (!recreating) flush()
    }

    private fun flush() {
        undoing?.cancel()
        entries.filter { it.state == OutState.HELD }.forEach { send(it.id) }
    }

    /** Sends at once: the owner asked for it knowing that an earlier try failed, or may have arrived. */
    fun resend(answer: Answer) = send(add(answer, 0).id)

    /** Forgets a failed answer; its item is simply waiting again. */
    fun drop(entry: Outgoing) {
        entries = entries.filterNot { it.id == entry.id && it.state == OutState.FAILED }
    }

    fun noticeShown(entry: Outgoing) = change(entry.id) { it.copy(notice = null) }

    /**
     * The app talks to [connection] from now on, which was found to work. What is held still goes the way it was meant to. Nothing
     * of another server's shows any more; what a wrong token kept from the same one can go again.
     */
    fun use(connection: Connection) {
        flush()
        entries = entries.filter { it.answer.connection.url == connection.url }
            .map { it.copy(answer = it.answer.copy(connection = connection), error = null) }
    }

    /** An answer of unknown fate has arrived when its question no longer waits. */
    suspend fun verify() = entries.filter { it.state == OutState.UNKNOWN }.forEach { entry ->
        val waits = waiting(entry.answer) ?: return@forEach
        val asked = entry.answer.questionId
        if (waits.isEmpty() || asked != null && waits != asked) {
            settle(entry.id, OutState.UNKNOWN, asksAnew = waits.isNotEmpty()) { it.copy(state = OutState.DONE) }
        }
    }

    /** The answer to [item] that may have arrived. */
    fun unknown(item: ItemRef) = entries.firstOrNull { it.state == OutState.UNKNOWN && it.answer.item == item }

    /** The answer that [work] gave; null when this process was not given one, or gave it back. */
    fun from(work: String): Outgoing? = entries.lastOrNull { it.answer.work == work }

    /** Whether a list read at [asked] shows [item] only because it is older than the owner's answer. */
    fun hides(item: ItemRef, questionId: String?, asked: Long) = entries.any {
        it.answer.item == item && when (it.state) {
            OutState.HELD, OutState.SENDING -> true
            OutState.DONE, OutState.CHANGED -> if (questionId != null && it.answer.questionId != null) questionId == it.answer.questionId
                else it.state == OutState.DONE && asked < it.doneAt + SharedBoardTime
            else -> false
        }
    }

    /**
     * Reads the bots so that [less] subtracts every answer exactly once. One that was on its way during the read may or may not
     * be in the number that comes back, so its bot keeps the number it had: the read after it has arrived tells.
     */
    fun counted(read: suspend () -> List<Bot>): suspend () -> CountedBots {
        var last = emptyMap<String, Pair<Int, Long>>()
        return {
            val began = now()
            val bots = read()
            val unsure = entries.filter { it.state == OutState.SENDING || it.state == OutState.DONE && it.doneAt >= began }
                .map { it.answer.item.bot }.toSet()
            last = bots.associate { bot -> bot.name to (last[bot.name].takeIf { bot.name in unsure } ?: (bot.needsYou to now())) }
            CountedBots(bots.map { it.copy(needsYou = last.getValue(it.name).first) }, last.mapValues { it.value.second })
        }
    }

    /** [counted] without the items the server did not know the answer of when it counted them. */
    fun less(counted: CountedBots): List<Bot> = counted.bots.map { bot ->
        val gone = entries.count { it.given && it.answer.item.bot == bot.name && it.sentAt >= counted.at.getValue(bot.name) }
        if (gone == 0) bot else bot.copy(needsYou = (bot.needsYou - gone).coerceAtLeast(0))
    }

    private fun add(answer: Answer, undoTime: Long): Outgoing {
        val entry = Outgoing(++lastId, answer, OutState.HELD, now(), undoTime, unsure = unknown(answer.item) != null)
        entries = entries.filterNot { it.answer.item == answer.item && it.state != OutState.DONE } + entry
        return entry
    }

    private fun change(id: Long, change: (Outgoing) -> Outgoing) {
        entries = entries.map { if (it.id == id) change(it) else it }
    }

    private fun send(id: Long) {
        val answer = entries.firstOrNull { it.id == id }?.answer ?: return
        fun failed(error: ApiError) = change(id) { entry ->
            // The reason is gone when another token has come into use meanwhile.
            val reason = error.takeIf { entry.answer.connection.matches(answer.connection) }
            entry.copy(state = if (entry.unsure) OutState.UNKNOWN else OutState.FAILED, error = reason)
        }
        change(id) { it.copy(state = OutState.SENDING, sentAt = now(), error = null) }
        scope.launch {
            val error = try {
                post(answer)
                null
            } catch (failure: ApiFailure) {
                failure.error
            }
            when (error) {
                null -> settle(id, OutState.SENDING) { it.copy(state = OutState.DONE) }
                ApiError.UNKNOWN_RESULT -> {
                    change(id) { it.copy(state = OutState.UNKNOWN, error = error) }
                    verify()
                }
                // The server turns down an answer to a question that is over, whoever answered it, and to one it does not know.
                ApiError.CONFLICT, ApiError.NOT_FOUND -> when (waiting(answer)) {
                    "" -> settle(id, OutState.SENDING) { it.copy(state = OutState.DONE, notice = "もう判断待ちではありません") }
                    null, answer.questionId -> failed(error)
                    else -> settle(id, OutState.SENDING, asksAnew = true) { it.copy(state = OutState.CHANGED, notice = "質問が変わりました") }
                }
                else -> failed(error)
            }
        }
    }

    /** The question the item waits with, "" when it does not wait any more, or null when that cannot be told. */
    private suspend fun waiting(answer: Answer): String? = try {
        val detail = read(answer)
        if (detail.status == "needs_you") detail.question?.eventId else ""
    } catch (failure: ApiFailure) {
        if (failure.error == ApiError.NOT_FOUND) "" else null
    }

    /** Unless the entry went elsewhere while its item was being read. */
    private suspend fun settle(id: Long, from: OutState, asksAnew: Boolean = false, change: (Outgoing) -> Outgoing) {
        if (entries.none { it.id == id && it.state == from }) return
        change(id) { change(it).copy(doneAt = now(), error = null) }
        entries.firstOrNull { it.id == id }?.let { over(it, asksAnew) }
    }
}

private var processOutbox: Outbox? = null

@MainThread
internal fun Context.outbox(): Outbox = processOutbox ?: applicationContext.let { context ->
    Outbox(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        read = { OrcaApi(it.connection).item(it.item.bot, it.item.number) },
        over = { entry, asksAnew -> context.questionOver(entry, asksAnew) },
    ) { OrcaApi(it.connection).answer(it.item.bot, it.item.number, it.text, it.questionId) }
}.also { processOutbox = it }

/** What the app does when an answer from a notification goes through, for one given in the app. */
private suspend fun Context.questionOver(entry: Outgoing, asksAnew: Boolean) {
    val (connection, item) = entry.answer
    val manager = getSystemService(NotificationManager::class.java)
    val tag = notificationTarget("item", item.bot, item.number.toString()).toString()
    // The one for another question stays. It may be older than the answer, which can have been sent again since.
    if (!asksAnew && manager.activeNotifications.any { it.tag == tag && it.postTime <= entry.heldAt }) manager.cancel(tag, 0)
    SecretaryBoardWidgetProvider.requestRefresh(this)
    ForegroundUpdates.publish(connection, ChangeEvent(items = true, summary = false, bots = false, at = 0, board = true))
    QuickMemoWidgetProvider.refresh(this, connection)
}
