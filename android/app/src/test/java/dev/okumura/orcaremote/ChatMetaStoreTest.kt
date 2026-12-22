package dev.okumura.orcaremote

import org.junit.Assert.*
import org.junit.Test

class ChatMetaStoreTest {
    private val bot = Bot("1", "B", paused = false, needsYou = 0, lastActivityAt = 10)
    private val a = Chat("a", home = true, lastActivityAt = 10)
    private val b = Chat("b", home = false, lastActivityAt = 20)

    @Test fun firstChatListPreservesNewActivitySinceHomeBaseline() {
        val meta = ChatMetaStore(emptyMap()) { _, _ -> }
        meta.observeBots(listOf(bot))
        meta.observeChats("B", listOf(a, b))
        assertFalse(meta.unread("B", a))
        assertTrue(meta.unread("B", b))
        assertTrue(meta.unread(bot.copy(lastActivityAt = 20)))
    }

    @Test fun quickMemoDoesNotAcknowledgeActivityInAnUnseenChat() {
        val meta = ChatMetaStore(emptyMap()) { _, _ -> }
        meta.observeBots(listOf(bot))
        val updated = bot.copy(lastActivityAt = 20)
        assertTrue(meta.unread(updated))
        meta.markRead("B", a.id, 30)
        assertTrue(meta.unread(updated))
        meta.observeChats("B", listOf(a.copy(lastActivityAt = 30), b))
        assertTrue(meta.unread("B", b))
        assertTrue(meta.unread(updated.copy(lastActivityAt = 30)))
        meta.markRead("B", b.id, 31)
        assertFalse(meta.unread(updated.copy(lastActivityAt = 30)))
    }

    @Test fun directConversationBeforeFirstHomeStillBaselinesOtherBots() {
        val meta = ChatMetaStore(emptyMap()) { _, _ -> }
        meta.markRead("opened", "chat", 5)
        val bot = Bot("1", "other", paused = false, needsYou = 0, lastActivityAt = 20)
        meta.observeBots(listOf(bot))
        assertFalse(meta.unread(bot))
        meta.observeBots(listOf(bot.copy(lastActivityAt = 30)))
        assertTrue(meta.unread(bot.copy(lastActivityAt = 30)))
    }

    @Test fun facesAreKeptAcrossStartsAndABotWithoutOneIsNotUnknown() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(emptyMap()) { name, value -> saved[name] = value }
        assertNull(meta.avatar("B"))
        meta.observeFaces(listOf(bot.copy(avatar = "mascot:A1"), bot.copy(name = "C")))
        val reopened = ChatMetaStore(saved) { _, _ -> fail("Nothing changed") }
        assertEquals("mascot:A1", reopened.avatar("B"))
        assertEquals("", reopened.avatar("C"))
        reopened.observeFaces(listOf(bot.copy(avatar = "mascot:A1")))
    }

    @Test fun newBotAfterAnEmptyBaselineIsUnread() {
        val meta = ChatMetaStore(emptyMap()) { _, _ -> }
        meta.observeBots(emptyList())
        val bot = Bot("1", "B", paused = false, needsYou = 0, lastActivityAt = 10)
        meta.observeBots(listOf(bot))
        assertTrue(meta.unread(bot))
    }

    @Test fun chatListBeforeHomeSetsBaselineAndOnlyKeepsExistingReadEntries() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(saved) { key, value -> saved[key] = value }
        meta.observeChats("B", listOf(a, b))
        assertFalse(meta.unread("B", b))
        val updated = bot.copy(lastActivityAt = 40)
        meta.observeBots(listOf(updated))
        assertTrue(meta.unread(updated))
        meta.observeChats("B", listOf(b))
        assertEquals(setOf("b"), saved.getValue("B").read.keys)
    }

    @Test fun notificationReplyAcknowledgesOnlyTheDisplayedActivity() {
        val meta = ChatMetaStore(emptyMap()) { _, _ -> }
        meta.observeBots(listOf(bot))
        meta.markNotificationRead("B", b.id, 20)
        assertFalse(meta.unread(bot.copy(lastActivityAt = 20)))
        meta.observeChats("B", listOf(a, b.copy(lastActivityAt = 25)))
        meta.markNotificationRead("B", b.id, 20)
        assertTrue(meta.unread(bot.copy(lastActivityAt = 25)))
        assertTrue(meta.unread("B", b.copy(lastActivityAt = 25)))
    }

    @Test fun corruptMetadataFallsBackPerBot() {
        val good = BotMeta(readAt = 10, pins = setOf("a"))
        assertEquals(good, restoreBotMeta(apiJson.encodeToString(good)))
        assertEquals(BotMeta(), restoreBotMeta("{broken"))
        assertEquals(BotMeta(), restoreBotMeta(false))
    }

    @Test fun pinsByActivityThenUnpinnedHomeThenOtherChatsByActivity() {
        val meta = ChatMetaStore(emptyMap()) { _, _ -> }
        val chats = (1..5).map { Chat(it.toString(), home = it == 2, lastActivityAt = it.toLong()) }
        meta.togglePin("B", "1")
        meta.togglePin("B", "3")
        assertEquals(listOf("3", "1", "2", "5", "4"), meta.sorted("B", chats).map { it.id })
    }

    @Test fun splitPutsPcTabsFirstAndTheRestInHistoryWhileArchiveStaysSeparate() {
        val meta = ChatMetaStore(emptyMap()) { _, _ -> }
        val chats = apiJson.decodeFromString<Chats>(
            """{"chats":[{"id":"home","home":true,"lastActivityAt":1,"open":false},
            {"id":"tab","home":false,"lastActivityAt":2,"open":true},{"id":"old","home":false,"lastActivityAt":3,"open":false},
            {"id":"pin","home":false,"lastActivityAt":4,"open":false},{"id":"gone","home":false,"lastActivityAt":5,"open":false},
            {"id":"legacy","home":false,"lastActivityAt":6}]}"""
        ).chats
        meta.togglePin("B", "pin")
        meta.archive("B", chats.filter { it.id == "gone" })
        val groups = meta.split("B", chats)
        // A chat pinned on the phone stays in the main list even when it is not a PC tab.
        assertEquals(listOf("pin", "legacy", "tab"), groups.open.map { it.id })
        assertEquals(listOf("home", "old"), groups.history.map { it.id })
        assertEquals(listOf("gone"), groups.archived.map { it.id })
    }

    @Test fun baselineUpdatesPinsAndRestoration() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(saved) { k, v -> saved[k] = v }
        val bot = Bot("b", "B", paused = false, needsYou = 0, lastActivityAt = 10)
        val a = Chat("a", home = true, lastActivityAt = 10)
        val b = a.copy(id = "b", home = false, lastActivityAt = 6)
        meta.observeBots(listOf(bot))
        assertFalse(meta.unread(bot))
        meta.observeChats("B", listOf(a,b))
        assertFalse(meta.unread("B", a))
        val newer = b.copy(lastActivityAt = 20)
        meta.observeChats("B", listOf(a,newer))
        assertTrue(meta.unread(bot))
        assertTrue(meta.unread("B", newer))
        assertEquals(listOf(a,newer), meta.sorted("B", listOf(newer,a)))
        meta.togglePin("B","b")
        assertEquals(listOf(newer,a), meta.sorted("B", listOf(a,newer)))
        meta.markRead("B","b",20)
        meta.markRead("B","b",5)
        assertFalse(meta.unread(bot.copy(lastActivityAt = 20)))
        val restored = ChatMetaStore(saved) { _,_ -> }
        assertTrue(restored.pinned("B","b"))
        assertFalse(restored.unread("B",newer))
        restored.togglePin("B","b")
        assertFalse(restored.pinned("B","b"))
        assertTrue(restored.unread(bot.copy(lastActivityAt = 21)))
    }

    private val now = 100 * DayMillis
    private fun listed(vararg chats: Chat) = ChatMetaStore(emptyMap()) { _, _ -> }.also {
        it.observeBots(listOf(bot))
        it.observeChats("B", chats.toList())
    }

    @Test fun archiveHidesUnpinsAndMarksReadThenRestore() {
        val c = Chat("c", home = false, lastActivityAt = 30)
        val meta = listed(a, b, c)
        meta.togglePin("B", "c")
        assertTrue(meta.unread("B", c))
        assertNotNull(meta.archive("B", listOf(c)))
        assertTrue(meta.archived("B", c))
        assertFalse(meta.pinned("B", "c"))
        assertFalse(meta.unread("B", c))
        assertEquals(ChatGroups(listOf(a, b), emptyList(), listOf(c)), meta.split("B", listOf(a, b, c)))
        meta.restore("B", "c")
        assertFalse(meta.archived("B", c))
        assertFalse(meta.pinned("B", "c"))
    }

    @Test fun homeAndWorkingChatsCannotBeArchived() {
        val working = Chat("w", home = false, lastActivityAt = 1, working = true)
        val meta = listed(a, working)
        assertNull(meta.archive("B", listOf(a)))
        assertNull(meta.archive("B", listOf(working)))
        assertFalse(meta.archived("B", a))
        assertFalse(meta.archived("B", working))
    }

    @Test fun newerActivityRestoresButSameTimeStaysArchived() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(saved) { k, v -> saved[k] = v }
        meta.observeChats("B", listOf(a, b))
        meta.archive("B", listOf(b))
        meta.observeChats("B", listOf(a, b))
        assertTrue(meta.archived("B", b))
        val newer = b.copy(lastActivityAt = 21)
        assertFalse(meta.archived("B", newer))
        meta.observeChats("B", listOf(a, newer))
        assertEquals(emptyMap<String, Long>(), saved.getValue("B").archived)
        assertFalse(meta.archived("B", b))
    }

    @Test fun vanishedChatsAreDroppedFromArchive() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(saved) { k, v -> saved[k] = v }
        meta.observeChats("B", listOf(a, b))
        meta.archive("B", listOf(b))
        meta.observeChats("B", listOf(a))
        assertEquals(emptyMap<String, Long>(), saved.getValue("B").archived)
    }

    @Test fun cleanupSkipsHomeWorkingUnreadPinnedAndUsesInclusiveDayBoundaries() {
        val three = Chat("3", home = false, lastActivityAt = now - 3 * DayMillis)
        val almostThree = Chat("3-", home = false, lastActivityAt = now - 3 * DayMillis + 1)
        val seven = Chat("7", home = false, lastActivityAt = now - 7 * DayMillis)
        val almostSeven = Chat("7-", home = false, lastActivityAt = now - 7 * DayMillis + 1)
        val unknown = Chat("?", home = false)
        val oldHome = Chat("h", home = true, lastActivityAt = 1)
        val working = Chat("w", home = false, lastActivityAt = 1, working = true)
        val pinned = Chat("p", home = false, lastActivityAt = 1)
        val unread = Chat("u", home = false, lastActivityAt = 2)
        val all = listOf(three, almostThree, seven, almostSeven, unknown, oldHome, working, pinned, unread)
        val meta = listed(*all.toTypedArray())
        all.forEach { meta.markRead("B", it.id, it.lastActivityAt ?: 0) }
        val current = all.map { if (it == unread) it.copy(lastActivityAt = 3) else it }
        meta.observeChats("B", current)
        meta.togglePin("B", "p")
        fun ids(before: Long?) = meta.cleanupTargets("B", current, before).map { it.id }.toSet()
        assertEquals(setOf("3", "7", "7-"), ids(now - 3 * DayMillis))
        assertEquals(setOf("7"), ids(now - 7 * DayMillis))
        assertEquals(setOf("3", "3-", "7", "7-", "?"), ids(null))
        assertNull(meta.archive("B", emptyList()))
    }

    @Test fun bulkUndoRestoresPinsAndReadMarks() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(saved) { k, v -> saved[k] = v }
        val c = Chat("c", home = false, lastActivityAt = 30)
        meta.observeBots(listOf(bot))
        meta.observeChats("B", listOf(a, b, c))
        meta.togglePin("B", "b")
        val before = saved.getValue("B")
        val undo = meta.archive("B", listOf(a, b, c))!!
        assertEquals(setOf("b", "c"), undo.ids)
        meta.undo(undo)
        assertEquals(before, saved.getValue("B"))
        assertTrue(meta.unread("B", c))
        assertTrue(meta.pinned("B", "b"))
    }

    @Test fun archivedChatsDoNotMakeTheBotUnread() {
        val c = Chat("c", home = false, lastActivityAt = 30)
        val meta = listed(a, b, c)
        val latest = bot.copy(lastActivityAt = 30)
        meta.markRead("B", "b", 20)
        assertTrue(meta.unread(latest))
        meta.archive("B", listOf(c))
        assertFalse(meta.unread(latest))
        meta.observeChats("B", listOf(a, b, c))
        assertFalse(meta.unread(latest))
    }

    @Test fun savedMetadataWithoutArchiveStillLoads() {
        val old = """{"readAt":10,"initialized":true,"read":{"a":10},"activity":{"a":10},"pins":["a"]}"""
        assertEquals(BotMeta(readAt = 10, initialized = true, read = mapOf("a" to 10L), activity = mapOf("a" to 10L), pins = setOf("a")),
            restoreBotMeta(old))
        val archived = BotMeta(archived = mapOf("b" to 20L))
        assertEquals(archived, restoreBotMeta(apiJson.encodeToString(archived)))
    }

    @Test fun staleRowDoesNotArchiveUnseenNewerActivity() {
        val meta = listed(a, b)
        meta.markRead("B", "b", 20)
        meta.observeChats("B", listOf(a, b.copy(lastActivityAt = 30)))
        assertNull(meta.archive("B", listOf(b)))
        assertFalse(meta.archived("B", b))
        assertTrue(meta.unread("B", b.copy(lastActivityAt = 30)))
    }

    @Test fun staleRowDoesNotArchiveEvenWhenNewerActivityWasReadFromNotification() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(saved) { k, v -> saved[k] = v }
        meta.observeBots(listOf(bot))
        meta.observeChats("B", listOf(a, b))
        meta.togglePin("B", "b")
        meta.markNotificationRead("B", "b", 30)
        val before = saved.getValue("B")
        assertNull(meta.archive("B", listOf(b)))
        assertEquals(before, saved.getValue("B"))
    }

    @Test fun notificationReplyKeepsEightDayOldRowOutOfCleanup() {
        val old = Chat("o", home = false, lastActivityAt = now - 8 * DayMillis)
        val meta = listed(a, old)
        meta.markRead("B", "o", old.lastActivityAt!!)
        assertEquals(listOf(old), meta.cleanupTargets("B", listOf(a, old), now - 7 * DayMillis))
        meta.markNotificationRead("B", "o", now)
        assertEquals(emptyList<Chat>(), meta.cleanupTargets("B", listOf(a, old), now - 7 * DayMillis))
        assertNull(meta.archive("B", listOf(old)))
    }

    @Test fun cleanupTargetsAllArchive() {
        val c = Chat("c", home = false, lastActivityAt = 30)
        val d = Chat("d", home = false, lastActivityAt = 40)
        val meta = listed(a, b, c, d)
        listOf(b, c, d).forEach { meta.markRead("B", it.id, it.lastActivityAt!!) }
        meta.markNotificationRead("B", "d", 50)
        val targets = meta.cleanupTargets("B", listOf(a, b, c, d))
        assertEquals(listOf(b, c), targets)
        assertEquals(targets.map { it.id }.toSet(), meta.archive("B", targets)!!.ids)
    }

    @Test fun undoKeepsReadOfChatThatCameBackAndWasReadAgain() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(saved) { k, v -> saved[k] = v }
        meta.observeBots(listOf(bot))
        meta.observeChats("B", listOf(a, b))
        val undo = meta.archive("B", listOf(b))!!
        val newer = b.copy(lastActivityAt = 30)
        meta.observeChats("B", listOf(a, newer))
        meta.markNotificationRead("B", "b", 30)
        meta.undo(undo)
        assertEquals(30L, saved.getValue("B").read["b"])
        assertFalse(meta.unread("B", newer))
    }

    @Test fun undoDoesNotRevivePinOfVanishedChat() {
        val meta = listed(a, b)
        meta.togglePin("B", "b")
        val undo = meta.archive("B", listOf(b))!!
        meta.observeChats("B", emptyList())
        meta.undo(undo)
        assertFalse(meta.pinned("B", "b"))
    }

    @Test fun undoMakesChatWithoutReadMarkUnreadAgain() {
        val saved = mutableMapOf<String, BotMeta>()
        val meta = ChatMetaStore(saved) { k, v -> saved[k] = v }
        val c = Chat("c", home = false, lastActivityAt = 30)
        assertTrue(meta.unread("B", c))
        val undo = meta.archive("B", listOf(c))!!
        assertFalse(meta.unread("B", c))
        meta.undo(undo)
        assertTrue(meta.unread("B", c))
        assertFalse("c" in saved.getValue("B").read)
    }

    @Test fun cleanupDoesNotCountArchivedChats() {
        val meta = listed(a, b)
        meta.markRead("B", "b", 20)
        assertEquals(listOf(b), meta.cleanupTargets("B", listOf(a, b)))
        meta.archive("B", listOf(b))
        assertEquals(emptyList<Chat>(), meta.cleanupTargets("B", listOf(a, b)))
    }
}
