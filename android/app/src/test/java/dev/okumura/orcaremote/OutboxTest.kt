package dev.okumura.orcaremote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OutboxTest {
    private val home = requireNotNull(Connection.parse("https://a.example", "t"))
    private val posted = mutableListOf<Pair<Connection, String>>()
    /** The answers whose question is over; those whose item asks something else by now. */
    private val over = mutableListOf<OutState>()
    private val anew = mutableListOf<OutState>()
    private var refused: ApiError? = null
    /** Holds back the server's reply until it completes. */
    private var reply = CompletableDeferred(Unit)
    /** What the server says of an item when asked again. */
    private var item: ItemDetail? = null

    private fun TestScope.outbox() = Outbox(
        CoroutineScope(UnconfinedTestDispatcher(testScheduler)), { testScheduler.currentTime },
        read = { item ?: throw ApiFailure(ApiError.CONNECTION) },
        over = { entry, asksAnew ->
            over += entry.state
            if (asksAnew) anew += entry.state
        },
    ) { answer ->
        posted += answer.connection to answer.text
        reply.await()
        refused?.let { throw ApiFailure(it) }
    }

    private val first = ItemRef("整体院発信", 31)
    private val second = ItemRef("メール秘書", 8)
    private fun answer(text: String, item: ItemRef = first, question: String? = "q1") =
        Answer(home, item, question, text, work = "$text/$question")
    private fun waiting(question: String?) = ItemDetail("整体院発信", 31, "t", "needs_you", question = Question("？", emptyList(), question))
    private val closed = ItemDetail("整体院発信", 31, "t", "in_progress")
    private val sent get() = posted.map { it.second }
    private fun TestScope.pass(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    @Test
    fun answerGoesWhenItsTimeIsUp() = runTest {
        val outbox = outbox()
        outbox.hold(answer("はい"), 5_000)
        assertEquals(OutState.HELD, outbox.shown?.state)
        pass(4_999)
        assertEquals(emptyList<String>(), sent)
        pass(1)
        assertEquals(listOf("はい"), sent)
        assertNull(outbox.shown)
        pass(60_000)
        assertEquals(listOf("はい"), sent)
    }

    @Test
    fun answerTakenBackIsNeverSent() = runTest {
        val outbox = outbox()
        outbox.hold(answer("はい"), 5_000)
        assertTrue(outbox.hides(first, "q1", 0))
        pass(4_000)
        val held = requireNotNull(outbox.shown)
        assertEquals("はい", outbox.undo(held)?.text)
        assertNull(outbox.undo(held))
        assertFalse(outbox.hides(first, "q1", 0))
        pass(60_000)
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun nextAnswerSendsTheOneBeforeAndGetsAWholeTimeOfItsOwn() = runTest {
        val outbox = outbox()
        outbox.hold(answer("はい"), 5_000)
        pass(3_000)
        outbox.hold(answer("あとで", second), 5_000)
        assertEquals(listOf("はい"), sent)
        assertEquals("あとで", outbox.shown?.answer?.said)
        pass(4_999)
        assertEquals(listOf("はい"), sent)
        pass(1)
        assertEquals(listOf("はい", "あとで"), sent)
    }

    @Test
    fun takingBackAnAnswerThatIsOnItsWayLeavesTheNextOneAlone() = runTest {
        val outbox = outbox()
        outbox.hold(answer("はい"), 5_000)
        val first = requireNotNull(outbox.shown)
        outbox.hold(answer("あとで", second), 5_000)
        // Its line is still drawn while it gives way.
        assertNull(outbox.undo(first))
        assertEquals(OutState.HELD, outbox.shown?.state)
        pass(5_000)
        assertEquals(listOf("はい", "あとで"), sent)
    }

    @Test
    fun leavingTheAppSendsAtOnceButTurningThePhoneDoesNot() = runTest {
        val outbox = outbox()
        outbox.hold(answer("はい"), 5_000)
        outbox.appLeft(recreating = true)
        assertEquals(emptyList<String>(), sent)
        outbox.appLeft(recreating = false)
        assertEquals(listOf("はい"), sent)
        pass(60_000)
        assertEquals(listOf("はい"), sent)
    }

    @Test
    fun arrivedAnswerHidesItsQuestionAndNoOther() = runTest {
        val outbox = outbox()
        outbox.hold(answer("はい"), 5_000)
        pass(5_000)
        assertEquals(listOf(OutState.DONE), over)
        assertEquals(OutState.DONE, outbox.from("はい/q1")?.state)
        assertTrue(outbox.hides(first, "q1", Long.MAX_VALUE))
        assertFalse(outbox.hides(first, "q2", 0))
        assertFalse(outbox.hides(second, "q1", 0))
        // The board names no question and may be some seconds old: a later one that still lists the item means a new question.
        assertTrue(outbox.hides(first, null, 5_000))
        assertTrue(outbox.hides(first, null, 14_999))
        assertFalse(outbox.hides(first, null, 15_000))
    }

    @Test
    fun failedAnswerReturnsItsItemAndGoesAgainOnlyWhenAsked() = runTest {
        val outbox = outbox()
        refused = ApiError.CONNECTION
        outbox.hold(answer("はい"), 5_000)
        pass(5_000)
        val failed = requireNotNull(outbox.shown)
        assertEquals(OutState.FAILED, failed.state)
        assertFalse(outbox.hides(first, "q1", 0))
        pass(60_000)
        assertEquals(listOf("はい"), sent)
        // An answer that can still be taken back comes before it, as only that runs out.
        outbox.hold(answer("あとで", second), 5_000)
        assertEquals("あとで", outbox.shown?.answer?.said)
        outbox.undo(requireNotNull(outbox.shown))
        assertEquals(failed, outbox.shown)
        refused = null
        outbox.resend(failed.answer)
        assertEquals(listOf("はい", "はい"), sent)
        assertTrue(outbox.hides(first, "q1", 0))
        assertNull(outbox.shown)
        assertEquals(1, outbox.entries.count { it.answer.item == first })
    }

    @Test
    fun droppedFailureLeavesTheItemWaiting() = runTest {
        val outbox = outbox()
        refused = ApiError.WRITE_FAILED
        outbox.hold(answer("はい"), 0)
        pass(0)
        outbox.drop(requireNotNull(outbox.shown))
        assertNull(outbox.shown)
        assertFalse(outbox.hides(first, "q1", 0))
    }

    @Test
    fun refusedAnswerToAnItemThatNoLongerWaitsIsNoFailure() = runTest {
        val outbox = outbox()
        refused = ApiError.CONFLICT
        item = closed
        outbox.hold(answer("はい"), 0)
        pass(0)
        val news = requireNotNull(outbox.shown)
        assertFalse(news.pressing)
        assertEquals("もう判断待ちではありません", news.notice)
        assertTrue(outbox.hides(first, "q1", 0))
        assertEquals(listOf(OutState.DONE), over)
        assertEquals(emptyList<OutState>(), anew)
        outbox.noticeShown(news)
        assertNull(outbox.shown)
        assertTrue(outbox.hides(first, "q1", 0))
    }

    @Test
    fun refusedAnswerToAChangedQuestionBringsTheNewOne() = runTest {
        val outbox = outbox()
        refused = ApiError.CONFLICT
        item = waiting("q2")
        outbox.hold(answer("はい"), 0)
        pass(0)
        assertEquals("質問が変わりました", outbox.shown?.notice)
        assertFalse(requireNotNull(outbox.shown).pressing)
        assertFalse(outbox.hides(first, "q2", 0))
        assertFalse(outbox.hides(first, null, 0))
        assertTrue(outbox.hides(first, "q1", 0))
        // Its words were not taken, so they are still the owner's to use.
        assertEquals(OutState.CHANGED, outbox.from("はい/q1")?.state)
        assertEquals(listOf(OutState.CHANGED), over)
        assertEquals(over, anew)
    }

    @Test
    fun refusalThatCannotBeExplainedIsAFailure() = runTest {
        val outbox = outbox()
        refused = ApiError.CONFLICT
        for (unclear in listOf(null, waiting("q1"), waiting(null))) {
            item = unclear
            outbox.hold(answer("はい"), 0)
            pass(0)
            assertEquals(OutState.FAILED, outbox.shown?.state)
        }
        assertEquals(emptyList<OutState>(), over)
    }

    @Test
    fun answerOfUnknownFateReturnsItsItemUntilTheItemTells() = runTest {
        val outbox = outbox()
        refused = ApiError.UNKNOWN_RESULT
        item = waiting("q1")
        outbox.hold(answer("はい"), 0)
        pass(0)
        assertEquals(OutState.UNKNOWN, outbox.shown?.state)
        assertNotNull(outbox.unknown(first))
        assertFalse(outbox.hides(first, "q1", 0))
        // Only a failure that is known can be forgotten.
        outbox.drop(requireNotNull(outbox.shown))
        for (unclear in listOf(null, waiting("q1"), waiting(null))) {
            item = unclear
            outbox.verify()
            assertNotNull(outbox.unknown(first))
        }
        item = closed
        outbox.verify()
        assertNull(outbox.shown)
        assertTrue(outbox.hides(first, "q1", 0))
        assertEquals(listOf(OutState.DONE), over)
        assertEquals(emptyList<OutState>(), anew)
        assertEquals(listOf("はい"), sent)
    }

    @Test
    fun secondTryThatFailsLeavesTheFirstAsUnknownAsItWas() = runTest {
        val outbox = outbox()
        refused = ApiError.UNKNOWN_RESULT
        item = waiting("q1")
        outbox.hold(answer("はい"), 0)
        pass(0)
        for (failure in listOf(ApiError.CONNECTION, ApiError.CONFLICT, ApiError.UNAUTHORIZED)) {
            refused = failure
            outbox.resend(requireNotNull(outbox.shown).answer)
            assertEquals(OutState.UNKNOWN, outbox.shown?.state)
            assertEquals(failure, outbox.shown?.error)
        }
        // The first one had arrived.
        item = closed
        outbox.verify()
        assertNull(outbox.shown)
        assertEquals(4, posted.size)
        // What the item asks next has nothing to do with it.
        refused = ApiError.CONNECTION
        outbox.hold(answer("あとで", question = "q2"), 0)
        pass(0)
        assertEquals(OutState.FAILED, outbox.shown?.state)
    }

    @Test
    fun answerOfUnknownFateHasArrivedWhenTheItemAsksSomethingElse() = runTest {
        val outbox = outbox()
        refused = ApiError.UNKNOWN_RESULT
        item = waiting("q2")
        outbox.hold(answer("はい"), 0)
        pass(0)
        assertNull(outbox.shown)
        assertEquals(OutState.DONE, outbox.from("はい/q1")?.state)
        assertEquals(listOf(OutState.DONE), anew)
        assertFalse(outbox.hides(first, "q2", 0))
        // An older server names no question: its item only tells by no longer waiting.
        item = waiting("q2")
        outbox.hold(answer("はい", question = null), 0)
        pass(0)
        assertNotNull(outbox.unknown(first))
    }

    @Test
    fun anotherTokenForTheSameServerSendsWhatTheOldOneCouldNot() = runTest {
        val renewed = requireNotNull(Connection.parse("https://a.example", "new"))
        val outbox = outbox()
        refused = ApiError.UNAUTHORIZED
        outbox.hold(answer("はい"), 0)
        pass(0)
        // Still on its way when the token changes, and refused after that.
        reply = CompletableDeferred()
        outbox.hold(answer("あとで", second), 5_000)
        outbox.use(renewed)
        assertEquals(listOf(home to "はい", home to "あとで"), posted)
        reply.complete(Unit)
        pass(0)
        assertEquals(listOf(OutState.FAILED, OutState.FAILED), outbox.entries.map { it.state })
        // Nothing asks for the token any more.
        assertEquals(listOf(null, null), outbox.entries.map { it.error })
        refused = null
        outbox.entries.forEach { outbox.resend(it.answer) }
        assertEquals(listOf(renewed to "はい", renewed to "あとで"), posted.drop(2))
        assertNull(outbox.shown)
    }

    @Test
    fun anotherServerGetsNothingAndTheOldOneStillGetsTheHeldAnswer() = runTest {
        val outbox = outbox()
        refused = ApiError.CONNECTION
        outbox.hold(answer("はい"), 0)
        pass(0)
        reply = CompletableDeferred()
        outbox.hold(answer("あとで", second), 5_000)
        outbox.use(requireNotNull(Connection.parse("https://b.example", "t")))
        assertEquals(home to "あとで", posted.last())
        assertEquals(emptyList<Outgoing>(), outbox.entries)
        reply.complete(Unit)
        pass(60_000)
        assertEquals(emptyList<Outgoing>(), outbox.entries)
        assertEquals(emptyList<OutState>(), over)
        assertEquals(2, posted.size)
    }

    private fun bots(needsYou: Int) = listOf(Bot("a", "整体院発信", needsYou = needsYou), Bot("b", "メール秘書", needsYou = 1))

    @Test
    fun countsLoseAnAnswerOnceWhateverTheReadsAroundItKnewOfIt() = runTest {
        // Whether the server had the answer when it counted for a read that overlaps the send.
        for (known in listOf(true, false)) {
            val outbox = outbox()
            reply = CompletableDeferred()
            var count = 3
            var gate = CompletableDeferred(Unit)
            val read = outbox.counted { gate.await().let { bots(count) } }
            fun shown(counted: CountedBots) = outbox.less(counted).map { it.needsYou }
            val before = read()
            assertEquals(listOf(3, 1), shown(before))
            pass(10)
            outbox.hold(answer("はい"), 5_000)
            assertEquals(listOf(2, 1), shown(before))
            assertEquals(listOf(2, 1), shown(read()))
            // Begins while the answer waits, comes back while it is being sent.
            gate = CompletableDeferred()
            val duringHold = async { read() }
            pass(5_000)
            if (known) count = 2
            gate.complete(Unit)
            assertEquals(listOf(2, 1), shown(duringHold.await()))
            // Begins while it is being sent, comes back after it has arrived.
            gate = CompletableDeferred()
            val duringSend = async { read() }
            pass(10)
            reply.complete(Unit)
            pass(10)
            gate.complete(Unit)
            assertEquals(listOf(2, 1), shown(duringSend.await()))
            pass(10)
            count = 2
            assertEquals(listOf(2, 1), shown(read()))
            count = 5
            assertEquals(listOf(5, 1), shown(read()))
        }
    }

    @Test
    fun countsGetAFailedAnswerBack() = runTest {
        val outbox = outbox()
        val read = outbox.counted { bots(1) }
        val counted = read()
        pass(10)
        refused = ApiError.CONNECTION
        outbox.hold(answer("はい"), 5_000)
        assertEquals(listOf(0, 1), outbox.less(counted).map { it.needsYou })
        pass(5_000)
        assertEquals(listOf(1, 1), outbox.less(counted).map { it.needsYou })
        assertEquals(listOf(1, 1), outbox.less(read()).map { it.needsYou })
    }
}
