package dev.okumura.orcaremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationLayoutTest {
    private val row = ActivityRow("A", null, 1, "公開時間")
    private val waiting = StripGroupView(3, listOf(row), 2)
    private val unknown = SlotLine(ApiError.UNKNOWN_RESULT.text, SlotAction.MARK_SENT)
    private fun old(action: SlotAction) = SlotLine("会話を更新できていません", action)
    private fun lines(slot: DockSlot?) = (slot as DockSlot.Notice).lines
    private fun answer(state: OutState, notice: String? = null) =
        Outgoing(1, Answer(requireNotNull(Connection.parse("https://a.example", "t")), ItemRef("A", 1), "q", "はい"), state, 0, notice = notice)

    @Test
    fun theLineShowsOneThingTheMostUrgentFirst() {
        assertEquals(DockSlot.Notice("読めません", SlotAction.CLOSE),
            dockSlot(false, "読めません", sendError = ApiError.CONFLICT, loadError = ApiError.ORCA, news = "変更しました", waiting = waiting))
        assertEquals(DockSlot.Notice(conversationSendError(ApiError.CONFLICT), SlotAction.CLOSE),
            dockSlot(false, sendError = ApiError.CONFLICT, loadError = ApiError.ORCA, news = "変更しました", waiting = waiting))
        assertEquals(DockSlot.Notice("更新できませんでした", SlotAction.RETRY), dockSlot(false, loadError = ApiError.ORCA, news = "変更しました", waiting = waiting))
        assertEquals(DockSlot.Notice("変更しました"), dockSlot(false, news = "変更しました", waiting = waiting))
        assertEquals(DockSlot.Waiting(row, 3), dockSlot(false, waiting = waiting))
    }

    @Test
    fun nothingHidesAnUnknownResultOrTheWayOutOfIt() {
        for (keyboard in listOf(false, true)) for (notice in listOf(null, "使えません")) {
            for (sendError in listOf(null, ApiError.CONFLICT, ApiError.UNAUTHORIZED)) for (loadError in listOf(null, ApiError.ORCA, ApiError.UNAUTHORIZED)) {
                val lines = lines(dockSlot(keyboard, notice, uncertain = true, sendError = sendError, loadError = loadError, news = "変更しました", waiting = waiting))
                assertEquals(notice, lines.first().text.takeIf { lines.first().action == SlotAction.CLOSE })
                // Next to the top, where even a small screen has room for it.
                val state = lines[if (notice == null) 0 else 1]
                assertTrue(state.text.endsWith(unknown.text))
                assertEquals(SlotAction.MARK_SENT, state.action)
                assertEquals(loadError != null, lines.any { it.text == old(SlotAction.RETRY).text })
                assertEquals(ApiError.UNAUTHORIZED in listOf(sendError, loadError), lines.any { it.action == SlotAction.SETTINGS })
            }
        }
        // Over the keyboard a message's own bubble says it; a command has none.
        assertEquals(listOf(unknown), lines(dockSlot(true, uncertain = true)))
        assertEquals(listOf(unknown), lines(dockSlot(false, uncertain = true, bubble = true)))
        assertNull(dockSlot(true, uncertain = true, bubble = true))
    }

    @Test
    fun anOldConversationIsNamedWhereTheOwnerDecidesByIt() {
        assertEquals(listOf(unknown, old(SlotAction.RETRY)), lines(dockSlot(false, uncertain = true, loadError = ApiError.ORCA)))
        assertEquals(listOf(unknown, old(SlotAction.SETTINGS)), lines(dockSlot(false, uncertain = true, loadError = ApiError.UNAUTHORIZED)))
        // The bubble that stands in for the first line over the keyboard says nothing about this one.
        assertEquals(listOf(old(SlotAction.RETRY)), lines(dockSlot(true, uncertain = true, bubble = true, loadError = ApiError.ORCA)))
        assertEquals(listOf(old(SlotAction.SETTINGS)), lines(dockSlot(true, uncertain = true, bubble = true, loadError = ApiError.UNAUTHORIZED)))
        // Beside a group's panel, which itself says what stops the sending.
        for (keyboard in listOf(false, true)) {
            assertEquals(listOf(old(SlotAction.RETRY)), lines(dockSlot(keyboard, stopped = true, loadError = ApiError.NOT_FOUND)))
            assertEquals(listOf(old(SlotAction.SETTINGS)), lines(dockSlot(keyboard, stopped = true, loadError = ApiError.UNAUTHORIZED)))
            assertEquals(listOf(SlotLine("読めません", SlotAction.CLOSE)), lines(dockSlot(keyboard, "読めません", stopped = true)))
            assertNull(dockSlot(keyboard, stopped = true))
        }
    }

    @Test
    fun aRefusedResendSaysWhyAndThatTheFirstTryIsStillUnknown() {
        assertEquals(listOf(SlotLine("このチャットは閉じているため送れません\n" + unknown.text, SlotAction.MARK_SENT)),
            lines(dockSlot(false, uncertain = true, sendError = ApiError.CONFLICT)))
        assertEquals(listOf(unknown, SlotLine(ApiError.UNAUTHORIZED.text, SlotAction.SETTINGS)),
            lines(dockSlot(false, uncertain = true, sendError = ApiError.UNAUTHORIZED)))
    }

    @Test
    fun whatTheOwnerHasToDoComesBeforeTheCommandsOfferedWhileTyping() {
        fun pressing(slot: DockSlot?) = (slot as DockSlot.Notice).pressing
        for (keyboard in listOf(false, true)) {
            assertTrue(pressing(dockSlot(keyboard, uncertain = true)))
            assertTrue(pressing(dockSlot(keyboard, "前の送信を確認するまで、コマンドは使えません")))
        }
        assertTrue(pressing(dockSlot(false, sendError = ApiError.CONFLICT)))
        assertFalse(pressing(dockSlot(false, news = "会話をリセットしました")))
    }

    @Test
    fun anAnswerToActOnShowsOverTheKeyboardButNeverOverWhatStopsTheSending() {
        for (state in listOf(OutState.HELD, OutState.FAILED, OutState.UNKNOWN)) for (keyboard in listOf(false, true)) {
            val shown = DockSlot.Answered(answer(state))
            assertTrue(shown.pressing)
            assertEquals(shown, dockSlot(keyboard, sendError = ApiError.UNAUTHORIZED, loadError = ApiError.ORCA, news = "変更しました", answered = shown.entry, waiting = waiting))
            assertEquals(listOf(unknown), lines(dockSlot(keyboard, uncertain = true, answered = shown.entry)))
            assertEquals(listOf(SlotLine("読めません", SlotAction.CLOSE)), lines(dockSlot(keyboard, "読めません", answered = shown.entry)))
            assertNull(dockSlot(keyboard, stopped = true, answered = shown.entry))
        }
    }

    @Test
    fun whatBecameOfAnAnswerIsNewsThatCanWait() {
        val over = answer(OutState.DONE, "もう判断待ちではありません")
        assertEquals(DockSlot.Answered(over), dockSlot(false, answered = over, waiting = waiting))
        assertEquals(DockSlot.Notice("変更しました"), dockSlot(false, news = "変更しました", answered = over))
        assertEquals(DockSlot.Notice("更新できませんでした", SlotAction.RETRY), dockSlot(false, loadError = ApiError.ORCA, answered = over))
        assertNull(dockSlot(true, answered = over))
        assertFalse(DockSlot.Answered(over).pressing)
    }

    @Test
    fun aWrongTokenAlwaysLeadsToTheSettings() {
        assertEquals(DockSlot.Notice(ApiError.UNAUTHORIZED.text, SlotAction.SETTINGS),
            dockSlot(false, sendError = ApiError.CONFLICT, loadError = ApiError.UNAUTHORIZED))
    }

    @Test
    fun withNothingToSayThereIsNoLine() {
        assertNull(dockSlot(false))
        assertNull(dockSlot(false, waiting = StripGroupView(0, emptyList(), 0)))
    }

    @Test
    fun theKeyboardHidesWhatCanWait() {
        assertNull(dockSlot(true, sendError = ApiError.CONFLICT, loadError = ApiError.ORCA, news = "変更しました", waiting = waiting))
        assertEquals(DockSlot.Notice("読めません", SlotAction.CLOSE), dockSlot(true, "読めません", waiting = waiting))
    }

    @Test
    fun theWayBackShowsOnlyOnceTheNewestMessageIsWellAway() {
        assertFalse(scrolledUp(index = 0, offset = 500, threshold = 48))
        assertFalse(scrolledUp(index = 1, offset = 48, threshold = 48))
        assertTrue(scrolledUp(index = 1, offset = 49, threshold = 48))
        assertTrue(scrolledUp(index = 2, offset = 0, threshold = 48))
    }

    @Test
    fun aReplyIsNotNewJustBecauseTheServerCouldNotNameIt() {
        val named = ReplyMark("1", "できました")
        val nameless = ReplyMark(null, "できました")
        assertFalse(isNews(nameless, named))
        assertFalse(isNews(named, nameless))
        assertTrue(isNews(ReplyMark(null, "次もできました"), named))
        // The same words again are a new reply, and a reply still being written is not.
        assertTrue(isNews(ReplyMark("2", "できました"), named))
        assertFalse(isNews(ReplyMark("1", "できました。次は"), named))
        assertTrue(isNews(named, null))
        assertFalse(isNews(null, named))
    }

    @Test
    fun onlyANarrowScreenWithLargeTextGivesUpTheFace() {
        assertTrue(roomForFace(320, 1.15f))
        assertFalse(roomForFace(320, 1.3f))
        assertTrue(roomForFace(360, 2f))
    }
}
