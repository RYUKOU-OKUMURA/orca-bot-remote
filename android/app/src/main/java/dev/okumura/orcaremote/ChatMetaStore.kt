package dev.okumura.orcaremote

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.serialization.Serializable
import okio.ByteString.Companion.encodeUtf8

@Serializable
internal data class BotMeta(
    val readAt: Long = 0,
    val initialized: Boolean = false,
    val read: Map<String, Long> = emptyMap(),
    val activity: Map<String, Long> = emptyMap(),
    val pins: Set<String> = emptySet(),
    /** chatId → that chat's lastActivityAt when archived; newer activity brings it back. */
    val archived: Map<String, Long> = emptyMap(),
    /** The bot's face as last seen, so a conversation opens with it; "" is a bot without one, null one never seen. */
    val avatar: String? = null,
    /** The [replyHash] its row of the bot list showed when the owner last left that; null when they never did. */
    val seen: Int? = null,
)

/** What is kept of the last reply: enough to tell another one from it, and not a word of it. 0 is none. */
internal val Bot.replyHash: Int get() = lastSaid?.takeIf(String::isNotBlank).hashCode()

/** What an archive changed, so the snackbar can put pins and read marks back. */
internal data class ArchiveUndo(val bot: String, val ids: Set<String>, val pins: Set<String>, val read: Map<String, Long>)

internal data class ChatGroups(val open: List<Chat>, val history: List<Chat>, val archived: List<Chat>)

internal const val DayMillis = 24 * 60 * 60 * 1000L

internal fun Chat.archivable() = !home && !working

internal class ChatMetaStore(
    initial: Map<String, BotMeta>,
    homeInitialized: Boolean = false,
    private val finishHomeBaseline: () -> Unit = {},
    private val persist: (String, BotMeta) -> Unit,
) {
    private var homeInitialized = homeInitialized
    private val bots = mutableStateMapOf<String, BotMeta>().apply { putAll(initial) }
    private fun meta(bot: String) = bots[bot] ?: BotMeta()
    private fun save(bot: String, value: BotMeta) {
        if (bots[bot] != value) {
            bots[bot] = value
            persist(bot, value)
        }
    }

    fun observeBots(list: List<Bot>) {
        observeFaces(list)
        if (homeInitialized) return
        list.forEach { bot ->
            val old = meta(bot.name)
            if (!old.initialized) save(bot.name, old.copy(readAt = maxOf(old.readAt, bot.lastActivityAt ?: 0)))
        }
        homeInitialized = true
        finishHomeBaseline()
    }

    fun observeFaces(list: List<Bot>) = list.forEach { save(it.name, meta(it.name).copy(avatar = it.avatar.orEmpty())) }

    fun avatar(bot: String): String? = bots[bot]?.avatar

    fun observeChats(bot: String, chats: List<Chat>) {
        val old = meta(bot)
        val activity = chats.associate { it.id to (it.lastActivityAt ?: 0) }
        val firstListBeforeHome = !old.initialized && !homeInitialized && old.readAt == 0L
        val baseline = if (firstListBeforeHome) activity.values.maxOrNull() ?: 0 else old.readAt
        val read = if (old.initialized) old.read.filterKeys(activity::containsKey) else activity.mapValues { (id, at) ->
            maxOf(old.read[id] ?: 0, minOf(at, baseline))
        }
        val archived = old.archived.filter { (id, at) -> activity[id]?.let { it <= at } == true }
        save(bot, old.copy(initialized = true, readAt = baseline, read = read, activity = activity, archived = archived))
    }

    /** Up to [at], and whatever a list knows of the chat by now. */
    fun markRead(bot: String, id: String, at: Long = System.currentTimeMillis()) =
        markReadUntil(bot, id, maxOf(at, meta(bot).activity[id] ?: 0))

    /** Up to [at] and no further: what only a list knows of stays unread. */
    fun markReadUntil(bot: String, id: String, at: Long) {
        val old = meta(bot)
        save(bot, old.copy(read = old.read + (id to maxOf(at, old.read[id] ?: 0))))
    }

    fun markNotificationRead(bot: String, id: String, activityAt: Long) {
        val old = meta(bot)
        save(bot, old.copy(
            read = old.read + (id to maxOf(old.read[id] ?: 0, activityAt)),
            activity = old.activity + (id to maxOf(old.activity[id] ?: 0, activityAt)),
        ))
    }

    fun unread(bot: String, chat: Chat) = (chat.lastActivityAt ?: 0) > (meta(bot).read[chat.id] ?: 0)
    fun unread(bot: Bot): Boolean {
        val m = meta(bot.name)
        val knownActivity = maxOf(m.readAt, m.activity.values.maxOrNull() ?: 0)
        return (bot.lastActivityAt ?: 0) > knownActivity || m.activity.any { (id, at) -> at > (m.read[id] ?: 0) }
    }

    fun seen(bot: String): Int? = meta(bot).seen
    fun saw(replies: Map<String, Int>) = replies.forEach { (bot, reply) -> save(bot, meta(bot).copy(seen = reply)) }

    /** Whether the last reply is another one than the owner saw in the list, and came after they last opened the bot. */
    fun newReply(bot: Bot): Boolean {
        val seen = seen(bot.name) ?: return false
        return bot.replyHash != 0 && bot.replyHash != seen && !bot.working && unread(bot)
    }

    fun pinned(bot: String, id: String) = id in meta(bot).pins
    fun togglePin(bot: String, id: String) {
        val old = meta(bot)
        save(bot, old.copy(pins = if (id in old.pins) old.pins - id else old.pins + id))
    }

    fun archived(bot: String, chat: Chat) = meta(bot).archived[chat.id]?.let { (chat.lastActivityAt ?: 0) <= it } == true

    /** A row older than activity the store already saw is stale, so it never archives (or counts toward cleanup). */
    private fun canArchive(bot: String, chat: Chat) = chat.archivable() && !archived(bot, chat) &&
        (meta(bot).activity[chat.id] ?: 0) <= (chat.lastActivityAt ?: 0)

    /** Archives the archivable chats: unpins them and marks them read. */
    fun archive(bot: String, chats: List<Chat>): ArchiveUndo? {
        val old = meta(bot)
        val targets = chats.filter { canArchive(bot, it) }
        if (targets.isEmpty()) return null
        val ids = targets.map { it.id }.toSet()
        save(bot, old.copy(
            archived = old.archived + targets.associate { it.id to (it.lastActivityAt ?: 0) },
            pins = old.pins - ids,
            read = old.read + targets.associate { it.id to maxOf(old.read[it.id] ?: 0, it.lastActivityAt ?: 0) },
        ))
        return ArchiveUndo(bot, ids, old.pins intersect ids, old.read.filterKeys(ids::contains))
    }

    /** Puts back only the chats that are still archived; ones that came back or vanished keep their current state. */
    fun undo(change: ArchiveUndo) {
        val old = meta(change.bot)
        val ids = change.ids intersect old.archived.keys
        save(change.bot, old.copy(
            archived = old.archived - ids,
            pins = old.pins + (change.pins intersect ids),
            read = old.read - ids + change.read.filterKeys(ids::contains),
        ))
    }

    fun restore(bot: String, id: String) {
        val old = meta(bot)
        save(bot, old.copy(archived = old.archived - id))
    }

    /** Bulk cleanup never touches unread or pinned chats; [before] limits it to activity at or before that time. */
    fun cleanupTargets(bot: String, chats: List<Chat>, before: Long? = null) = chats.filter {
        canArchive(bot, it) && !unread(bot, it) && !pinned(bot, it.id) &&
            (before == null || it.lastActivityAt?.let { at -> at <= before } == true)
    }

    /** PC tabs and phone pins, the rest (履歴) in display order, then phone-archived chats newest first. */
    fun split(bot: String, chats: List<Chat>): ChatGroups {
        val (active, archived) = chats.partition { !archived(bot, it) }
        val (open, history) = sorted(bot, active).partition { it.open || pinned(bot, it.id) }
        return ChatGroups(open, history, archived.sortedByDescending { it.lastActivityAt })
    }

    fun sorted(bot: String, chats: List<Chat>) = chats.sortedWith(
        compareByDescending<Chat> { pinned(bot, it.id) }
            .thenByDescending { it.home && !pinned(bot, it.id) }
            .thenByDescending { it.lastActivityAt }
    )
}

internal fun restoreBotMeta(value: Any?): BotMeta =
    (value as? String)?.let { runCatching { apiJson.decodeFromString<BotMeta>(it) }.getOrNull() } ?: BotMeta()

// UI and notification replies mutate the same instance on the main thread.
private var currentStore: Pair<String, ChatMetaStore>? = null

@androidx.annotation.MainThread
internal fun Context.chatMetaStore(server: String): ChatMetaStore {
    currentStore?.let { if (it.first == server) return it.second }
    val prefs = getSharedPreferences("chat-meta-" + server.encodeUtf8().sha256().hex(), Context.MODE_PRIVATE)
    val values = prefs.all
    val initial = values.filterKeys { it.startsWith("bot/") }.mapKeys { it.key.removePrefix("bot/") }
        .mapValues { restoreBotMeta(it.value) }
    return ChatMetaStore(initial, values["initialized"] == true, {
        prefs.edit().putBoolean("initialized", true).apply()
    }) { bot, value ->
        prefs.edit().putString("bot/$bot", apiJson.encodeToString(value)).apply()
    }.also { currentStore = server to it }
}
