package dev.okumura.orcaremote

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BotListTest {
    private var refused: ApiError? = null
    /** Holds back the server's reply until it completes. */
    private var reply = CompletableDeferred(Unit)
    private fun TestScope.outbox() = Outbox(
        CoroutineScope(UnconfinedTestDispatcher(testScheduler)), { testScheduler.currentTime },
        read = { throw ApiFailure(ApiError.CONNECTION) },
    ) {
        reply.await()
        refused?.let { throw ApiFailure(it) }
    }
    private fun TestScope.pass(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    private val post = PendingItem("GBP投稿", 12, "公開時間", "needs_you", questionId = "q1")
    private val mail = PendingItem("メール秘書", 8, "候補日への返事", "needs_you", questionId = "q2")
    private fun Outbox.answer(item: PendingItem) = hold(Answer(
        requireNotNull(Connection.parse("https://a.example", "t")), ItemRef(item.bot, item.number), item.questionId, "はい"), 5_000)
    private fun Outbox.top(items: List<PendingItem>, askedAt: Long = 0) =
        requireNotNull(homeWaiting(items, askedAt, failed = false, counted = null)).let { it.items.map(PendingItem::title) to it.bots }

    @Test
    fun answeredItemLeavesTheTopAndItsRowTogether() = runTest {
        val outbox = outbox()
        val items = listOf(post, mail)
        assertEquals(listOf("公開時間", "候補日への返事") to setOf("GBP投稿", "メール秘書"), outbox.top(items))
        val rest = listOf("候補日への返事") to setOf("メール秘書")
        outbox.answer(post)
        assertEquals("can still be taken back", rest, outbox.top(items))
        requireNotNull(outbox.undo(requireNotNull(outbox.shown)))
        assertEquals("taken back", 2, outbox.top(items).first.size)
        outbox.answer(post)
        reply = CompletableDeferred()
        pass(5_000)
        assertEquals("on its way", rest, outbox.top(items))
        reply.complete(Unit)
        runCurrent()
        // Also in a list that was read long after, as the server may still show the old one.
        assertEquals("there", rest, outbox.top(items, askedAt = 60_000))
        assertEquals("asks something else", 2, outbox.top(listOf(post.copy(questionId = "q9"), mail)).first.size)
    }

    @Test
    fun answerThatDidNotArriveBringsItsItemBack() = runTest {
        val outbox = outbox()
        for (error in listOf(ApiError.CONNECTION, ApiError.UNKNOWN_RESULT)) {
            refused = error
            outbox.answer(post)
            pass(5_000)
            assertEquals(listOf("公開時間") to setOf("GBP投稿"), outbox.top(listOf(post)))
        }
    }

    @Test
    fun botKeepsItsDotForItsOtherItemAndTheServersOrderStays() = runTest {
        val outbox = outbox()
        val second = post.copy(number = 13, title = "写真", questionId = "q3")
        val items = listOf(second, mail, post, post.copy(number = 14, title = "進行中", status = "in_progress"))
        assertEquals(listOf("写真", "候補日への返事", "公開時間"), outbox.top(items).first)
        outbox.answer(second)
        assertEquals(listOf("候補日への返事", "公開時間") to setOf("メール秘書", "GBP投稿"), outbox.top(items))
    }

    @Test
    fun olderServersItemComesBackWithAListThatIsNewEnough() = runTest {
        val outbox = outbox()
        val item = post.copy(questionId = null)
        outbox.answer(item)
        pass(5_000)
        assertEquals(emptyList<String>(), outbox.top(listOf(item), askedAt = 5_000).first)
        assertEquals(listOf("公開時間"), outbox.top(listOf(item), askedAt = 60_000).first)
    }

    @Test
    fun botsOwnNumbersStandInOnlyForAListThatCouldNeverBeRead() = runTest {
        val outbox = outbox()
        val counted = outbox.counted { listOf(Bot("1", "GBP投稿", needsYou = 1), Bot("2", "メール秘書", needsYou = 2), Bot("3", "予定係")) }()
        assertNull("nothing shows while it is read for the first time", outbox.homeWaiting(null, 0, failed = false, counted = counted))
        assertEquals(HomeWaiting(emptyList(), setOf("GBP投稿", "メール秘書")), outbox.homeWaiting(null, 0, failed = true, counted = counted))
        outbox.answer(post)
        outbox.answer(mail)
        assertEquals("less what was answered", setOf("メール秘書"), outbox.homeWaiting(null, 0, failed = true, counted = counted)?.bots)
        // What was read before goes on counting when a later read fails.
        assertEquals(HomeWaiting(emptyList(), emptySet()), outbox.homeWaiting(emptyList(), 0, failed = true, counted = counted))
        assertEquals(HomeWaiting(emptyList(), emptySet()), outbox.homeWaiting(null, 0, failed = true, counted = null))
    }

    private val saved = mutableMapOf<String, BotMeta>()
    private fun store() = ChatMetaStore(saved.toMap(), homeInitialized = true) { bot, value -> saved[bot] = value }
    private fun bot(said: String?, at: Long = 1, name: String = "予定係") = Bot(name, name, lastActivityAt = at, lastSaid = said)

    @Test
    fun replyIsNewOnlyOnceTheRowShowedAnotherOne() {
        val meta = store()
        val rows = ShownReplies(meta)
        val old = bot("はじめの返事")
        assertFalse("the first time, or right after the update", meta.newReply(old))
        rows.show(listOf(old))
        rows.left(recreating = false)
        assertFalse(meta.newReply(old.copy(lastActivityAt = 2)))
        val news = bot("つぎの返事", at = 2)
        assertTrue(meta.newReply(news))
        rows.show(listOf(news))
        assertTrue("stays while the owner looks at it", meta.newReply(news))
        rows.left(recreating = true)
        assertTrue("turning the phone is not leaving", meta.newReply(news))
        rows.left(recreating = false)
        assertFalse(meta.newReply(news))
        assertFalse("nor after a restart", store().newReply(news))
        assertFalse(saved.toString(), "返事" in saved.values.joinToString { apiJson.encodeToString(it) })
    }

    @Test
    fun onlyRowsThatWereOnTheScreenAreKnown() {
        val meta = store()
        val rows = ShownReplies(meta)
        val names = listOf("予定係", "調べもの")
        rows.show(names.map { bot("はじめ", name = it) })
        rows.left(recreating = false)
        val (seen, below) = names.map { bot("つぎ", at = 2, name = it) }
        rows.show(listOf(seen))
        rows.left(recreating = false)
        assertFalse(meta.newReply(seen))
        assertTrue(meta.newReply(below))
        // Leaving again brings nothing back.
        rows.left(recreating = false)
        assertTrue(meta.newReply(below))
    }

    @Test
    fun noDotWhileTheBotWorksOrSaysNothingOrWasOpenedSince() {
        val meta = store()
        ShownReplies(meta).run {
            show(listOf(bot("はじめ")))
            left(recreating = false)
        }
        val news = bot("つぎ", at = 2)
        assertTrue(meta.newReply(news))
        assertFalse(meta.newReply(news.copy(working = true)))
        for (nothing in listOf(null, "", " \n")) assertFalse(meta.newReply(news.copy(lastSaid = nothing)))
        meta.observeChats("予定係", listOf(Chat("c", home = true, lastActivityAt = 2)))
        meta.markRead("予定係", "c", 3)
        assertFalse(meta.newReply(news))
    }

    @Test
    fun rowWithoutAReplyForgetsNothingAndTheFirstReplyIsNew() {
        val meta = store()
        val news = bot("つぎ", at = 2)
        fun leaveAfter(vararg shown: Bot) {
            val rows = ShownReplies(meta)
            shown.forEach { rows.show(listOf(it)) }
            rows.left(recreating = false)
        }
        leaveAfter(bot(null))
        assertTrue(meta.newReply(bot("はじめ", at = 2)))
        leaveAfter(bot("はじめ"))
        // One bot's chats could not be read for once.
        leaveAfter(bot(null))
        assertFalse(meta.newReply(bot("はじめ", at = 2)))
        leaveAfter(news, bot(null))
        assertFalse(meta.newReply(news))
    }

    @Test
    fun replyOfAPausedBotIsNotKnownAsItsRowDoesNotShowIt() {
        val meta = store()
        fun leaveAfter(shown: Bot) = ShownReplies(meta).run {
            show(listOf(shown))
            left(recreating = false)
        }
        val news = bot("つぎ", at = 2)
        // Never seen before: neither the reply nor that there was none.
        leaveAfter(news.copy(paused = true))
        assertNull(meta.seen("予定係"))
        leaveAfter(bot("はじめ"))
        leaveAfter(news.copy(paused = true))
        assertTrue("once it runs again", meta.newReply(news))
        leaveAfter(news)
        assertFalse(meta.newReply(news))
    }

    @Test
    fun rowShowsTheMarkThatAsksMostOfTheOwner() {
        val idle = bot("返事")
        val busy = idle.copy(working = true)
        assertEquals(BotMark.WAITING, botMark(busy, waiting = true, news = true))
        assertEquals(BotMark.WAITING, botMark(idle.copy(paused = true), waiting = true, news = false))
        assertEquals(BotMark.WORKING, botMark(busy, waiting = false, news = true))
        assertEquals(BotMark.NEW, botMark(idle, waiting = false, news = true))
        assertNull(botMark(idle, waiting = false, news = false))
    }

    private class Row(override val key: Any, override val offset: Int, override val size: Int, override val index: Int = 0) : LazyListItemInfo

    @Test
    fun rowCountsAsShownFromTopToBottom() {
        val bots = listOf("a", "b", "c", "d").map { Bot(it, it) }
        fun shown(scrolled: Int) = object : LazyListLayoutInfo {
            override val viewportStartOffset = 0
            override val viewportEndOffset = 300
            override val totalItemsCount = 4
            override val visibleItemsInfo = bots.mapIndexed { at, bot -> Row(botKey(bot), at * 100 - scrolled, 100) }
        }.wholeRows(bots).map { it.id }
        assertEquals(listOf("a", "b", "c"), shown(scrolled = 0))
        assertEquals(listOf("b", "c"), shown(scrolled = 1))
        assertEquals(listOf("b", "c", "d"), shown(scrolled = 100))
    }
}
