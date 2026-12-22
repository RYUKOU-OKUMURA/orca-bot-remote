package dev.okumura.orcaremote

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AnswerSheetTest {
    private val dispatcher = UnconfinedTestDispatcher()
    @Before fun setMain() = Dispatchers.setMain(dispatcher)
    @After fun resetMain() = Dispatchers.resetMain()

    private val home = requireNotNull(Connection.parse("https://a.example", "t"))
    private val posted = mutableListOf<Answer>()
    private var refused: ApiError? = null

    /** The server: what waits, newest first, and what each item asks. */
    private val waiting = mutableListOf<PendingItem>()
    private val details = mutableMapOf<ItemRef, ItemDetail>()
    private val read = mutableListOf<ItemRef>()
    private var listGate = CompletableDeferred(Unit)
    private var itemGate = CompletableDeferred(Unit)
    private var failing: ApiError? = null
    private var listFailing: ApiError? = null

    private val a = ItemRef("GBP投稿", 12)
    private val b = ItemRef("整体院発信", 31)
    private val c = ItemRef("メール秘書", 8)

    private fun ask(prompt: String, vararg labels: String) = AskQuestion(prompt, labels.map { AskOption(it) })
    private fun put(item: ItemRef, id: String?, vararg asks: AskQuestion, at: Int = waiting.size) {
        waiting.removeAll { it.bot == item.bot && it.number == item.number }
        waiting.add(at.coerceAtMost(waiting.size), PendingItem(item.bot, item.number, "件${item.number}", "needs_you", "chat${item.number}", questionId = id))
        details[item] = ItemDetail(item.bot, item.number, "件${item.number}", "needs_you", "chat${item.number}",
            question = Question("本文", asks.flatMap { q -> q.options.map { it.label } }, id, questions = asks.toList()))
    }
    private fun close(item: ItemRef) {
        waiting.removeAll { it.bot == item.bot && it.number == item.number }
        details[item] = ItemDetail(item.bot, item.number, "件${item.number}", "in_progress")
    }

    private fun source(connection: Connection = home) = AnswerSource(
        connection,
        // As the server knew it when it was asked, however long the reply takes.
        items = { waiting.toList().also { listGate.await(); (listFailing ?: failing)?.let { throw ApiFailure(it) } } },
        item = { item ->
            read += item
            itemGate.await()
            failing?.let { throw ApiFailure(it) }
            details[item] ?: throw ApiFailure(ApiError.NOT_FOUND)
        },
        explain = { SheetExit.Conversation(MainBotName, "home", "Home Chat") },
    )

    private fun TestScope.outbox() = Outbox(CoroutineScope(dispatcher), { dispatcher.scheduler.currentTime },
        read = { details[it.item] ?: throw ApiFailure(ApiError.NOT_FOUND) }) { answer ->
        posted += answer
        refused?.let { throw ApiFailure(it) }
        close(answer.item)
    }

    private fun TestScope.sheet(state: SavedStateHandle = SavedStateHandle(), outbox: Outbox = outbox()) =
        AnswerSheetModel(state, outbox) { dispatcher.scheduler.currentTime }.apply { use(source()) }

    private suspend fun AnswerSheetModel.opened(item: ItemRef? = null) = apply {
        open(item)
        load()
    }

    /** A press on the page as it is now. */
    private fun AnswerSheetModel.answer(page: AnswerPage, text: String, undoTime: Long) = answer(page, card(page.item) ?: Card(), text, undoTime)

    /** What the pager does once the page has slid in. */
    private fun AnswerSheetModel.slide() = target?.let(::arrived)
    private fun pass(millis: Long) {
        dispatcher.scheduler.advanceTimeBy(millis)
        dispatcher.scheduler.runCurrent()
    }
    private val AnswerSheetModel.items get() = pages.map { it.item }.distinct()
    private val AnswerSheetModel.label get() = place?.let { "${number(it.item)} / $total" }

    private fun three() {
        put(a, "a1", ask("投稿していい？", "はい", "直す"))
        put(b, "b1", ask("時間は？", "朝9時のまま", "夕方18時"), ask("写真は？", "使う", "使わない"))
        put(c, "c1", ask("返信は？", "送る"))
    }

    @Test
    fun everyAnswerLeadsToTheNextItemAndTheLastOneClosesTheSheet() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(a)
        assertEquals(listOf(a, b, c), sheet.items)
        assertEquals("1 / 3", sheet.label)
        sheet.answer(AnswerPage(a), "はい", 5_000)
        assertEquals(AnswerPage(b), sheet.target)
        // The page that slides away takes no second press, and stays until it is gone.
        sheet.answer(AnswerPage(a), "直す", 5_000)
        assertEquals(listOf(a, b, c), sheet.items)
        sheet.slide()
        assertEquals(listOf(b, c), sheet.items)
        assertEquals("2 / 3", sheet.label)
        sheet.answer(AnswerPage(b, 0), "朝9時のまま", 5_000)
        assertEquals(AnswerPage(b, 1), sheet.target)
        // A part of an answer sends nothing, not even the one before.
        assertEquals(emptyList<Answer>(), posted)
        sheet.slide()
        sheet.answer(AnswerPage(b, 1), "使う", 5_000)
        assertEquals(listOf("はい"), posted.map { it.text })
        sheet.slide()
        assertEquals("3 / 3", sheet.label)
        sheet.answer(AnswerPage(c), "送る", 5_000)
        assertFalse(sheet.open)
        pass(5_000)
        assertEquals(listOf("はい", "時間は？ → 朝9時のまま\n写真は？ → 使う", "送る"), posted.map { it.text })
        assertEquals(listOf("a1", "b1", "c1"), posted.map { it.questionId })
        assertEquals("朝9時のまま、使う", posted[1].said)
    }

    @Test
    fun skippedItemsComeBackAfterTheLastOne() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(a)
        sheet.moved(AnswerPage(c))
        assertEquals("3 / 3", sheet.label)
        sheet.answer(AnswerPage(c), "送る", 5_000)
        assertEquals(AnswerPage(a), sheet.target)
        sheet.slide()
        assertEquals("1 / 3", sheet.label)
    }

    @Test
    fun choicesAndOwnWordsMixInOneAnswerAndTakingItBackLeadsToTheLastQuestion() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(b)
        sheet.write(AnswerPage(b, 0), "朝7時")
        sheet.answer(AnswerPage(b, 0), sheet.draft(AnswerPage(b, 0)), 5_000)
        sheet.slide()
        assertEquals("", sheet.draft(AnswerPage(b, 1)))
        sheet.write(AnswerPage(b, 1), "先週の写真")
        sheet.answer(AnswerPage(b, 1), "先週の写真", 5_000)
        sheet.slide()
        assertFalse(b in sheet.items)
        sheet.undo(requireNotNull(sheet.outbox.shown))
        assertEquals(AnswerPage(b, 1), sheet.target)
        sheet.slide()
        assertEquals("朝7時", sheet.chosen(AnswerPage(b, 0)))
        assertNull(sheet.chosen(AnswerPage(b, 1)))
        assertEquals("先週の写真", sheet.draft(AnswerPage(b, 1)))
        pass(60_000)
        assertEquals(emptyList<Answer>(), posted)
        // Going back to a question replaces its answer and leads on to the one still open.
        sheet.moved(AnswerPage(b, 0))
        sheet.answer(AnswerPage(b, 0), "夕方18時", 5_000)
        assertEquals(AnswerPage(b, 1), sheet.target)
        sheet.slide()
        sheet.answer(AnswerPage(b, 1), "使わない", 5_000)
        pass(5_000)
        assertEquals(listOf("時間は？ → 夕方18時\n写真は？ → 使わない"), posted.map { it.text })
    }

    @Test
    fun takingBackTheLastAnswerReopensTheSheetWhereItWasGiven() = runTest(dispatcher) {
        put(b, "b1", ask("時間は？", "朝9時のまま"), ask("写真は？", "使う"))
        val sheet = sheet().opened()
        sheet.answer(AnswerPage(b, 0), "朝9時のまま", 5_000)
        sheet.slide()
        sheet.answer(AnswerPage(b, 1), "使う", 5_000)
        assertFalse(sheet.open)
        sheet.undo(requireNotNull(sheet.outbox.shown))
        assertTrue(sheet.open)
        sheet.load()
        sheet.slide()
        assertEquals(AnswerPage(b, 1), sheet.place)
        assertEquals("朝9時のまま", sheet.chosen(AnswerPage(b, 0)))
    }

    @Test
    fun oneQuestionOrAnOlderServersTextTakesOwnWordsAsTheyAre() = runTest(dispatcher) {
        put(a, "a1", ask("投稿していい？", "はい"))
        put(c, null)
        val sheet = sheet().opened()
        sheet.answer(AnswerPage(a), "  ", 5_000)
        assertNull(sheet.target)
        sheet.answer(AnswerPage(a), "明日にして\n頼むね", 5_000)
        sheet.slide()
        assertEquals(AnswerPage(c), sheet.place)
        sheet.answer(AnswerPage(c), "いいよ", 5_000)
        pass(5_000)
        assertEquals(listOf("明日にして\n頼むね" to "a1", "いいよ" to null), posted.map { it.text to it.questionId })
    }

    @Test
    fun answerNamesTheQuestionTheListKnowsWhenTheServerCannotReadIt() = runTest(dispatcher) {
        fun unreadable(id: String) {
            put(c, id)
            details[c] = details.getValue(c).copy(question = null)
        }
        for (first in listOf("list", "item")) {
            unreadable("c1")
            listGate = CompletableDeferred()
            itemGate = CompletableDeferred()
            val sheet = sheet()
            sheet.open(c)
            backgroundScope.launch { sheet.load() }
            (if (first == "list") listGate else itemGate).complete(Unit)
            listGate.complete(Unit)
            itemGate.complete(Unit)
            sheet.answer(AnswerPage(c), "いいよ", 5_000)
            pass(5_000)
            assertEquals("c1", posted.last().questionId)
        }
        unreadable("c1")
        val sheet = sheet().opened(c)
        read.clear()
        sheet.load()
        assertEquals(emptyList<ItemRef>(), read)
        unreadable("c2")
        sheet.load()
        assertEquals(listOf(c), read)
        sheet.answer(AnswerPage(c), "いいよ", 5_000)
        pass(5_000)
        assertEquals("c2", posted.last().questionId)
    }

    @Test
    fun questionThatOnlyTheListCanNameWaitsForTheList() = runTest(dispatcher) {
        // The server cannot read the question; an older one names none at all.
        for (id in listOf("c1", null)) {
            put(c, id)
            if (id != null) details[c] = details.getValue(c).copy(question = null)
            val sheet = sheet().opened(c)
            sheet.write(AnswerPage(c), "いいよ")
            sheet.close()
            listGate = CompletableDeferred()
            sheet.open(c)
            backgroundScope.launch { sheet.load() }
            assertNull(sheet.card(c)?.detail)
            sheet.answer(AnswerPage(c), "いいよ", 5_000)
            assertNull(sheet.outbox.shown)
            listGate.complete(Unit)
            // It is the question that the owner was writing for.
            assertEquals("いいよ", sheet.draft(AnswerPage(c)))
            assertNull(sheet.notice)
            sheet.answer(AnswerPage(c), "いいよ", 5_000)
            pass(5_000)
            assertEquals(id, posted.last().questionId)
        }
        assertEquals(2, posted.size)
    }

    @Test
    fun pressOnAQuestionThatWasJustReplacedAnswersNothing() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(b)
        val drawn = requireNotNull(sheet.card(b))
        put(b, "b2", ask("公開は？", "朝9時のまま"), ask("写真は？", "使う"), at = 1)
        sheet.load()
        // Neither whole nor in part, where it would count for the first question of the new ones.
        sheet.answer(AnswerPage(b, 0), drawn, "朝9時のまま", 5_000)
        assertNull(sheet.target)
        assertNull(sheet.chosen(AnswerPage(b, 0)))
        assertNull(sheet.outbox.shown)
    }

    @Test
    fun answerTheServerWouldRefuseForItsLengthStays() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(b)
        sheet.answer(AnswerPage(b, 0), "あ".repeat(4_000), 5_000)
        sheet.slide()
        sheet.answer(AnswerPage(b, 1), "い".repeat(4_000), 5_000)
        assertNotNull(sheet.notice)
        assertEquals(AnswerPage(b, 1), sheet.place)
        assertNull(sheet.outbox.shown)
        sheet.answer(AnswerPage(b, 1), "い", 5_000)
        assertNull(sheet.notice)
        assertNotNull(sheet.outbox.shown)
    }

    @Test
    fun orderHoldsWhileOpenAndNewItemsGoLast() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(b)
        assertEquals(listOf(a, b, c), sheet.items)
        assertEquals("2 / 3", sheet.label)
        val d = ItemRef("朝会", 40)
        put(d, "d1", ask("始める？", "はい"), at = 0)
        close(c)
        // The one in front is answered on the computer meanwhile: it stays for whoever is reading it.
        close(b)
        sheet.load()
        assertEquals(listOf(a, b, d), sheet.items)
        assertEquals("2 / 4", sheet.label)
        sheet.moved(AnswerPage(d))
        assertEquals(listOf(a, d), sheet.items)
        assertEquals("4 / 4", sheet.label)
        sheet.close()
        assertEquals(listOf(d, a), sheet.opened().items)
    }

    @Test
    fun listThatWasOvertakenByANewerOneIsDropped() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(a)
        val late = CompletableDeferred<Unit>()
        listGate = late
        backgroundScope.launch { sheet.load() }
        pass(10)
        listGate = CompletableDeferred(Unit)
        close(c)
        val d = ItemRef("朝会", 40)
        put(d, "d1", ask("始める？", "はい"))
        sheet.load()
        assertEquals(listOf(a, b, d), sheet.items)
        late.complete(Unit)
        assertEquals(listOf(a, b, d), sheet.items)
    }

    @Test
    fun listAskedForBeforeAnAnswerArrivedDoesNotBringItsItemBack() = runTest(dispatcher) {
        // An older server names no question: only the times tell an old list from a new question.
        put(a, null, ask("投稿していい？", "はい"))
        put(b, null, ask("時間は？", "朝9時のまま"))
        val sheet = sheet().opened(a)
        listGate = CompletableDeferred()
        backgroundScope.launch { sheet.load() }
        sheet.answer(AnswerPage(a), "はい", 5_000)
        sheet.slide()
        // The reply takes until long after the answer has arrived.
        pass(20_000)
        listGate.complete(Unit)
        assertEquals(listOf(b), sheet.items)
        put(a, null, ask("何時にする？", "9時"), at = 0)
        sheet.load()
        assertEquals(listOf(a, b), sheet.items)
    }

    @Test
    fun onlyThePageInFrontAndTheNextItemAreRead() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(a)
        assertEquals(listOf(a, b), read)
        sheet.moved(AnswerPage(b))
        assertEquals(listOf(a, b, c), read)
        // Closing forgets them.
        sheet.close()
        read.clear()
        sheet.opened(a)
        assertEquals(listOf(a, b), read)
    }

    @Test
    fun anAnswerGivenBeforeTheListArrivesWaitsForTheRest() = runTest(dispatcher) {
        three()
        listGate = CompletableDeferred()
        val sheet = sheet()
        sheet.open(a)
        backgroundScope.launch { sheet.load() }
        sheet.answer(AnswerPage(a), "はい", 5_000)
        assertTrue(sheet.open)
        assertNull(sheet.place)
        listGate.complete(Unit)
        runCurrent()
        assertEquals(AnswerPage(b), sheet.place)
        assertEquals("2 / 3", sheet.label)
        assertEquals(listOf(b, c), sheet.items)
    }

    @Test
    fun failedAnswerPutsItsItemBackInPlace() = runTest(dispatcher) {
        three()
        refused = ApiError.CONNECTION
        val sheet = sheet().opened(a)
        sheet.write(AnswerPage(a), "明日にして")
        sheet.answer(AnswerPage(a), "明日にして", 5_000)
        sheet.slide()
        assertEquals(listOf(b, c), sheet.items)
        pass(5_000)
        assertEquals(listOf(a, b, c), sheet.items)
        val failed = requireNotNull(sheet.outbox.shown)
        assertEquals(OutState.FAILED, failed.state)
        refused = null
        sheet.retry(failed)
        assertEquals(listOf("明日にして", "明日にして"), posted.map { it.text })
        assertEquals(listOf(b, c), sheet.items)
    }

    @Test
    fun buttonOfALineThatIsGoingAwayDoesNothing() = runTest(dispatcher) {
        for (failure in listOf(null, ApiError.CONNECTION)) {
            three()
            posted.clear()
            refused = ApiError.CONNECTION
            val sheet = sheet().opened(a)
            sheet.answer(AnswerPage(a), "はい", 5_000)
            sheet.slide()
            pass(5_000)
            sheet.close()
            val failed = requireNotNull(sheet.outbox.shown)
            // Whether the second try arrives or fails as well.
            refused = failure
            sheet.retry(failed)
            sheet.retry(failed)
            assertEquals(2, posted.size)
            sheet.show(failed)
            assertFalse(sheet.open)
            sheet.undo(failed)
            assertEquals(OutState.FAILED.takeIf { failure != null }, sheet.outbox.shown?.state)
        }
    }

    @Test
    fun confirmationIsOverOnceTheItemTellsThatTheAnswerArrived() = runTest(dispatcher) {
        three()
        refused = ApiError.UNKNOWN_RESULT
        val sheet = sheet().opened(a)
        sheet.answer(AnswerPage(a), "はい", 5_000)
        sheet.slide()
        pass(5_000)
        sheet.retry(requireNotNull(sheet.outbox.shown))
        assertNotNull(sheet.confirming)
        close(a)
        sheet.outbox.verify()
        assertNull(sheet.confirming)
        sheet.confirm(send = true)
        assertEquals(1, posted.size)
    }

    @Test
    fun confirmedAnswerGoesWithTheTokenInUseByThen() = runTest(dispatcher) {
        three()
        refused = ApiError.UNKNOWN_RESULT
        val sheet = sheet().opened(a)
        sheet.answer(AnswerPage(a), "はい", 5_000)
        sheet.slide()
        pass(5_000)
        sheet.moved(AnswerPage(a))
        sheet.answer(AnswerPage(a), "直す", 5_000)
        assertNotNull(sheet.confirming)
        val renewed = requireNotNull(Connection.parse("https://a.example", "new"))
        sheet.outbox.use(renewed)
        sheet.use(source(renewed))
        sheet.confirm(send = true)
        assertEquals(listOf(home to "はい", renewed to "直す"), posted.map { it.connection to it.text })
    }

    @Test
    fun lookingAtAFailedAnswerEndsTheFailureAndKeepsTheWords() = runTest(dispatcher) {
        three()
        refused = ApiError.CONNECTION
        val sheet = sheet().opened(a)
        sheet.write(AnswerPage(a), "明日にして")
        sheet.answer(AnswerPage(a), "明日にして", 5_000)
        sheet.slide()
        pass(5_000)
        sheet.show(requireNotNull(sheet.outbox.shown))
        assertNull(sheet.outbox.shown)
        sheet.slide()
        assertEquals(AnswerPage(a), sheet.place)
        assertEquals("明日にして", sheet.draft(AnswerPage(a)))
    }

    @Test
    fun answerOfUnknownFateGoesAgainOnlyWhenConfirmed() = runTest(dispatcher) {
        three()
        refused = ApiError.UNKNOWN_RESULT
        val sheet = sheet().opened(a)
        sheet.answer(AnswerPage(a), "はい", 5_000)
        sheet.slide()
        pass(5_000)
        assertEquals(listOf(a, b, c), sheet.items)
        // From the line above the message box.
        sheet.retry(requireNotNull(sheet.outbox.shown))
        assertEquals("はい", sheet.confirming?.text)
        sheet.confirm(send = false)
        assertEquals(1, posted.size)
        assertNotNull(sheet.outbox.unknown(a))
        // From its own page, here with another answer.
        sheet.moved(AnswerPage(a))
        sheet.answer(AnswerPage(a), "直す", 5_000)
        assertEquals(1, posted.size)
        assertNull(sheet.target)
        refused = null
        sheet.confirm(send = true)
        assertEquals(listOf("はい", "直す"), posted.map { it.text })
        assertEquals(AnswerPage(b), sheet.target)
    }

    @Test
    fun answerOfUnknownFateIsStillConfirmedAfterASecondTryThatFailed() = runTest(dispatcher) {
        three()
        refused = ApiError.UNKNOWN_RESULT
        val sheet = sheet().opened(a)
        sheet.answer(AnswerPage(a), "はい", 5_000)
        sheet.slide()
        pass(5_000)
        sheet.retry(requireNotNull(sheet.outbox.shown))
        refused = ApiError.CONNECTION
        sheet.confirm(send = true)
        assertEquals(2, posted.size)
        // From the line above the message box, and from its own page.
        sheet.retry(requireNotNull(sheet.outbox.shown))
        assertEquals("はい", sheet.confirming?.text)
        sheet.confirm(send = false)
        sheet.moved(AnswerPage(a))
        sheet.answer(AnswerPage(a), "直す", 5_000)
        assertEquals("直す", sheet.confirming?.text)
        sheet.confirm(send = false)
        assertEquals(2, posted.size)
        // The first one had arrived.
        close(a)
        sheet.outbox.verify()
        assertNull(sheet.outbox.shown)
    }

    @Test
    fun changedQuestionShowsAnewWithTheOwnersWordsButNotTheirChoices() = runTest(dispatcher) {
        // As many questions as before, or fewer than the page in front would need.
        for (new in listOf(arrayOf(ask("時間は？", "朝9時のまま"), ask("写真は？", "使う"), ask("題名は？", "おまかせ")), arrayOf(ask("全部まかせる？", "はい")))) {
            three()
            val sheet = sheet().opened(b)
            sheet.answer(AnswerPage(b, 0), "夕方18時", 5_000)
            sheet.slide()
            sheet.write(AnswerPage(b, 1), "先週の写真")
            assertNull(sheet.notice)
            put(b, "b2", *new, at = 1)
            itemGate = CompletableDeferred()
            sheet.load()
            // The page stays in front of the others while its item is read again.
            assertEquals(listOf(a, b, b, c), sheet.pages.map { it.item })
            assertEquals(AnswerPage(b, 1), sheet.place)
            itemGate.complete(Unit)
            // The words stand with the first question, so the sheet goes there and says why.
            assertEquals(AnswerPage(b, 0), sheet.target)
            sheet.slide()
            assertEquals("質問が変わりました", sheet.notice)
            assertNull(sheet.chosen(AnswerPage(b, 0)))
            assertEquals("先週の写真", sheet.draft(AnswerPage(b, 0)))
            assertEquals("", sheet.draft(AnswerPage(b, 1)))
            assertEquals(new.size, sheet.pages.count { it.item == b })
            // It is still true while they go on writing, and no longer once they have answered.
            sheet.write(AnswerPage(b, 0), "先週の写真で")
            assertEquals("質問が変わりました", sheet.notice)
            sheet.answer(AnswerPage(b, 0), "先週の写真で", 5_000)
            sheet.slide()
            assertNull(sheet.notice)
            sheet.close()
        }
    }

    @Test
    fun changedQuestionOfAnotherItemIsToldWhenTheOwnerGetsThere() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(b)
        // Nothing written, and nothing chosen: nothing to tell.
        put(b, "b2", ask("時間は？", "朝9時のまま"), ask("写真は？", "使う"), at = 1)
        sheet.load()
        assertNull(sheet.notice)
        // Only chosen.
        sheet.answer(AnswerPage(b, 0), "朝9時のまま", 5_000)
        sheet.slide()
        sheet.moved(AnswerPage(a))
        put(b, "b3", ask("時間は？", "朝10時"), ask("写真は？", "使う"), at = 1)
        sheet.load()
        assertNull(sheet.notice)
        sheet.moved(AnswerPage(b))
        assertEquals("質問が変わりました", sheet.notice)
        sheet.moved(AnswerPage(c))
        assertNull(sheet.notice)
    }

    @Test
    fun refusedAnswerToAChangedQuestionKeepsItsWordsForTheNewOne() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(a)
        sheet.write(AnswerPage(a), "明日にして")
        sheet.answer(AnswerPage(a), "明日にして", 5_000)
        sheet.slide()
        put(a, "a2", ask("題名を変えた。投稿していい？", "はい"), at = 0)
        refused = ApiError.CONFLICT
        pass(5_000)
        // Until the list names the new question nothing old comes back.
        assertEquals(listOf(b, c), sheet.items)
        sheet.load()
        assertEquals(listOf(a, b, c), sheet.items)
        sheet.moved(AnswerPage(a))
        assertEquals("題名を変えた。投稿していい？", sheet.card(a)?.detail?.question?.questions?.single()?.prompt)
        assertEquals("明日にして", sheet.draft(AnswerPage(a)))
    }

    @Test
    fun arrivedWordsDoNotTurnUpInTheItemsNextQuestion() = runTest(dispatcher) {
        for (id in listOf("a1" to "a2", null to null)) {
            waiting.clear()
            put(a, id.first, ask("投稿していい？", "はい"))
            val sheet = sheet().opened(a)
            sheet.write(AnswerPage(a), "明日にして")
            sheet.answer(AnswerPage(a), "明日にして", 5_000)
            pass(5_000)
            put(a, id.second, ask("何時にする？", "9時"))
            pass(60_000)
            sheet.opened(a)
            assertEquals(AnswerPage(a), sheet.place)
            assertEquals("", sheet.draft(AnswerPage(a)))
            // What is written for the new question is the owner's again.
            sheet.write(AnswerPage(a), "10時")
            sheet.close()
            assertEquals("10時", sheet.opened(a).draft(AnswerPage(a)))
        }
    }

    @Test
    fun workOutlivesTheAppBeingStopped() = runTest(dispatcher) {
        three()
        val state = SavedStateHandle()
        val sheet = sheet(state).opened(b)
        sheet.answer(AnswerPage(b, 0), "夕方18時", 5_000)
        sheet.slide()
        sheet.write(AnswerPage(b, 1), "先週の")
        val restored = sheet(SavedStateHandle(mapOf("sheet" to state.get<String>("sheet"))))
        assertTrue(restored.open)
        restored.load()
        restored.slide()
        assertEquals(AnswerPage(b, 1), restored.place)
        assertEquals("2 / 3", restored.label)
        assertEquals("夕方18時", restored.chosen(AnswerPage(b, 0)))
        assertEquals("先週の", restored.draft(AnswerPage(b, 1)))
        // Another server starts empty, whether the app was stopped in between or not.
        val other = requireNotNull(Connection.parse("https://b.example", "t"))
        for (sheetElsewhere in listOf(restored, AnswerSheetModel(SavedStateHandle(mapOf("sheet" to state.get<String>("sheet"))), outbox()))) {
            sheetElsewhere.use(source(other))
            assertFalse(sheetElsewhere.open)
            assertEquals("", sheetElsewhere.opened(b).draft(AnswerPage(b, 1)))
            assertNull(sheetElsewhere.chosen(AnswerPage(b, 0)))
        }
    }

    @Test
    fun arrivedWordsDoNotComeBackWithTheRestartedApp() = runTest(dispatcher) {
        for (arrives in listOf(true, false)) {
            waiting.clear()
            put(a, "a1", ask("投稿していい？", "はい"))
            put(b, "b1", ask("時間は？", "朝9時のまま"))
            refused = ApiError.CONNECTION.takeUnless { arrives }
            val state = SavedStateHandle()
            val sheet = sheet(state).opened(a)
            sheet.write(AnswerPage(a), "明日にして")
            sheet.answer(AnswerPage(a), "明日にして", 5_000)
            // Left at once: what is saved knows that the answer was given, not what became of it.
            val saved = state.get<String>("sheet")
            sheet.outbox.appLeft(recreating = false)
            if (arrives) put(a, "a2", ask("何時にする？", "9時"))
            val restored = sheet(SavedStateHandle(mapOf("sheet" to saved))).opened(a)
            assertEquals(if (arrives) "" else "明日にして", restored.draft(AnswerPage(a)))
            // What is written since is the owner's again.
            restored.write(AnswerPage(a), "10時")
            put(a, "a3", ask("何曜日にする？", "月曜"))
            restored.load()
            assertEquals("10時", restored.draft(AnswerPage(a)))
        }
    }

    @Test
    fun whatIsSavedKnowsOfAnAnswerAsSoonAsItGoes() = runTest(dispatcher) {
        // Given before the list has arrived; sent again from its line while the sheet is closed.
        for (again in listOf(false, true)) {
            waiting.clear()
            put(a, "a1", ask("投稿していい？", "はい"))
            refused = ApiError.CONNECTION.takeIf { again }
            if (!again) listGate = CompletableDeferred()
            val state = SavedStateHandle()
            val sheet = sheet(state)
            sheet.open(a)
            backgroundScope.launch { sheet.load() }
            sheet.write(AnswerPage(a), "明日にして")
            sheet.answer(AnswerPage(a), "明日にして", 5_000)
            if (again) {
                pass(5_000)
                // Saved while it had failed.
                sheet.open(a)
                sheet.close()
                refused = null
                sheet.retry(requireNotNull(sheet.outbox.shown))
            }
            val saved = state.get<String>("sheet")
            // The app is stopped here, the answer arrives, and the item asks something else.
            listGate.complete(Unit)
            put(a, "a2", ask("何時にする？", "9時"))
            assertEquals("", sheet(SavedStateHandle(mapOf("sheet" to saved))).opened(a).draft(AnswerPage(a)))
        }
    }

    @Test
    fun linkToAnItemThatWaitsStaysInTheSheet() = runTest(dispatcher) {
        three()
        val sheet = sheet()
        sheet.open(b, link = true)
        assertTrue(sheet.open)
        sheet.load()
        assertEquals(b, sheet.place?.item)
        assertEquals(listOf(a, b, c), sheet.items)
        assertNull(sheet.exit)
    }

    @Test
    fun linkToAnItemThatDoesNotWaitGivesWayToItsScreenOnceTheItemTells() = runTest(dispatcher) {
        val done = ItemRef("調査", 21)
        for (first in listOf("list", "item", "missing")) {
            three()
            if (first == "missing") details.remove(done) else close(done)
            listGate = CompletableDeferred()
            itemGate = CompletableDeferred()
            val sheet = sheet()
            sheet.open(done, link = true)
            backgroundScope.launch { sheet.load() }
            if (first == "list") {
                // The list may be older than the item: that it is missing there tells nothing yet.
                listGate.complete(Unit)
                assertEquals(AnswerPage(done), sheet.place)
            }
            assertTrue(sheet.open)
            assertNull(sheet.exit)
            itemGate.complete(Unit)
            assertEquals(SheetExit.Item(done), sheet.exit)
            assertFalse(sheet.open)
            sheet.exited()
            listGate.complete(Unit)
            assertNull(sheet.exit)
        }
    }

    @Test
    fun linkedItemThatCannotBeReadStaysToBeReadAgain() = runTest(dispatcher) {
        val linked = ItemRef("調査", 21)
        three()
        close(linked)
        itemGate = CompletableDeferred()
        val sheet = sheet()
        sheet.open(linked, link = true)
        sheet.load()
        failing = ApiError.TIMEOUT
        itemGate.complete(Unit)
        assertEquals(AnswerPage(linked), sheet.place)
        assertEquals(ApiError.TIMEOUT, sheet.card(linked)?.error)
        assertNull(sheet.exit)
        failing = null
        sheet.load()
        assertEquals(SheetExit.Item(linked), sheet.exit)
    }

    @Test
    fun linkedItemTheOwnerHasLeftDoesNotTakeThemAway() = runTest(dispatcher) {
        val done = ItemRef("調査", 21)
        three()
        close(done)
        itemGate = CompletableDeferred()
        val sheet = sheet()
        sheet.open(done, link = true)
        sheet.load()
        sheet.moved(AnswerPage(a))
        itemGate.complete(Unit)
        assertNull(sheet.exit)
        assertEquals(AnswerPage(a), sheet.place)
        assertEquals(listOf(a, b, c), sheet.items)
    }

    @Test
    fun itemOfTheAppsOwnListThatNoLongerWaitsGivesWayToTheOthers() = runTest(dispatcher) {
        three()
        close(a)
        val sheet = sheet().opened(a)
        assertNull(sheet.exit)
        assertEquals(b, sheet.place?.item)
        assertEquals("1 / 2", sheet.label)
        close(b)
        close(c)
        sheet.close()
        assertNull(sheet.opened(a).place)
        assertTrue(sheet.open)
        assertFalse(sheet.loading)
    }

    /** What the top of the bot list shows of [items]. */
    private fun AnswerSheetModel.top(items: List<PendingItem>) =
        requireNotNull(outbox.homeWaiting(items, dispatcher.scheduler.currentTime, failed = false, counted = null)).items

    /** [c] has its answer, and asks something else at once. */
    private suspend fun AnswerSheetModel.askedAnew() {
        three()
        opened(c)
        answer(AnswerPage(c), "送る", 5_000)
        close()
        pass(5_000)
        put(c, "c2", ask("何日にする？", "金曜", "月曜"))
        pass(1_000)
    }

    @Test
    fun itemThatAsksAnewRightAfterItsAnswerIsTheOneThatOpens() = runTest(dispatcher) {
        // From the top of the bot list, and from its own screen.
        for (press in listOf<AnswerSheetModel.() -> Unit>({ open(top(waiting).last()) }, { open(c, "c2") })) {
            val sheet = sheet().apply { askedAnew() }
            sheet.press()
            sheet.load()
            assertEquals(AnswerPage(c), sheet.place)
            assertEquals("何日にする？", sheet.card(c)?.detail?.question?.questions?.single()?.prompt)
            assertNull(sheet.exit)
        }
    }

    @Test
    fun answerToWhatAnItemAsksAnewLeadsBackToItWhenTakenBackOrNotSent() = runTest(dispatcher) {
        for (sent in listOf(false, true)) {
            refused = null
            val sheet = sheet().apply { askedAnew() }
            sheet.open(c, "c2")
            sheet.load()
            refused = ApiError.CONNECTION
            sheet.answer(AnswerPage(c), "金曜", if (sent) 1_000 else 5_000)
            sheet.close()
            pass(1_000)
            val line = requireNotNull(sheet.outbox.shown)
            assertEquals(if (sent) OutState.FAILED else OutState.HELD, line.state)
            if (sent) sheet.show(line) else sheet.undo(line)
            sheet.load()
            assertEquals(AnswerPage(c), sheet.place)
        }
    }

    @Test
    fun rowOfAnOldBotListWhoseItemWaitsNoMoreGivesWayToTheItemsScreen() = runTest(dispatcher) {
        three()
        val old = waiting.toList()
        close(b)
        val sheet = sheet()
        sheet.open(sheet.top(old)[1])
        sheet.load()
        assertEquals(SheetExit.Item(b), sheet.exit)
        assertFalse(sheet.open)
    }

    @Test
    fun linkToAnItemJustAnsweredOpensTheOthers() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(a)
        sheet.answer(AnswerPage(a), "はい", 5_000)
        sheet.close()
        sheet.open(a, link = true)
        sheet.load()
        assertEquals(b, sheet.place?.item)
        assertNull(sheet.exit)
    }

    @Test
    fun unreadableListOrItemCanBeReadAgain() = runTest(dispatcher) {
        three()
        failing = ApiError.CONNECTION
        val sheet = sheet().opened()
        assertEquals(ApiError.CONNECTION, sheet.listError)
        assertTrue(sheet.loading)
        failing = null
        sheet.load()
        assertNull(sheet.listError)
        assertEquals(a, sheet.place?.item)
        sheet.close()
        failing = ApiError.TIMEOUT
        sheet.open(a)
        assertEquals(ApiError.TIMEOUT, sheet.card(a)?.error)
        failing = null
        sheet.load()
        assertNotNull(sheet.card(a)?.detail)
        assertEquals("1 / 3", sheet.label)
    }

    @Test
    fun questionCanBeReadAgainWhileTheListGoesOnFailing() = runTest(dispatcher) {
        three()
        failing = ApiError.TIMEOUT
        listFailing = ApiError.CONNECTION
        val sheet = sheet().opened(a)
        assertEquals(ApiError.TIMEOUT, sheet.card(a)?.error)
        failing = null
        sheet.readAgain(a)
        assertNull(sheet.card(a)?.error)
        sheet.answer(AnswerPage(a), "はい", 5_000)
        assertEquals("a1", sheet.outbox.shown?.answer?.questionId)
    }

    @Test
    fun questionThatOnlyTheListCanNameTellsThatTheListIsMissing() = runTest(dispatcher) {
        put(c, "c1")
        details[c] = details.getValue(c).copy(question = null)
        listFailing = ApiError.CONNECTION
        val sheet = sheet().opened(c)
        assertEquals(ApiError.CONNECTION, sheet.failure(c))
        listFailing = null
        sheet.readAgain(c)
        assertNull(sheet.failure(c))
        sheet.answer(AnswerPage(c), "いいよ", 5_000)
        assertEquals("c1", sheet.outbox.shown?.answer?.questionId)
    }

    @Test
    fun failedRereadLeavesTheQuestionInFrontToBeAnswered() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(a)
        failing = ApiError.CONNECTION
        sheet.load()
        assertEquals("1 / 3", sheet.label)
        sheet.answer(AnswerPage(a), "はい", 5_000)
        assertEquals(b, sheet.target?.item)
    }

    @Test
    fun explanationClosesTheSheetForItsChat() = runTest(dispatcher) {
        three()
        val sheet = sheet().opened(a)
        sheet.explain(a)
        assertFalse(sheet.open)
        assertEquals(SheetExit.Conversation(MainBotName, "home", "Home Chat"), sheet.exit)
    }
}
