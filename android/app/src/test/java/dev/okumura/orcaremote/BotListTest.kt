package dev.okumura.orcaremote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
