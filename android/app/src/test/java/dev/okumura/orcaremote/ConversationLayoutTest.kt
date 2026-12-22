package dev.okumura.orcaremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationLayoutTest {
    private val row = ActivityRow("A", null, 1, "公開時間")
    private val waiting = StripGroupView(3, listOf(row), 2)
    private fun action(slot: DockSlot?) = (slot as DockSlot.Notice).action

    @Test
    fun theLineShowsOneThingTheMostUrgentFirst() {
        assertEquals(DockSlot.Notice("読めません", SlotAction.CLOSE),
            dockSlot(false, "読めません", true, ApiError.CONFLICT, ApiError.ORCA, "変更しました", waiting))
        assertEquals(SlotAction.MARK_SENT, action(dockSlot(false, null, true, null, ApiError.ORCA, "変更しました", waiting)))
        assertEquals(SlotAction.CLOSE, action(dockSlot(false, null, false, ApiError.CONFLICT, ApiError.ORCA, "変更しました", waiting)))
        assertEquals(DockSlot.Notice("更新できませんでした", SlotAction.RETRY), dockSlot(false, loadError = ApiError.ORCA, news = "変更しました", waiting = waiting))
        assertEquals(DockSlot.Notice("変更しました"), dockSlot(false, news = "変更しました", waiting = waiting))
        assertEquals(DockSlot.Waiting(row, 3), dockSlot(false, waiting = waiting))
    }

    @Test
    fun aRefusedResendSaysWhyAndThatTheFirstTryIsStillUnknown() {
        val slot = dockSlot(false, uncertain = true, sendError = ApiError.CONFLICT) as DockSlot.Notice
        assertEquals("このチャットは閉じているため送れません\n" + ApiError.UNKNOWN_RESULT.text, slot.text)
        assertEquals(SlotAction.MARK_SENT, slot.action)
    }

    @Test
    fun aWrongTokenAlwaysLeadsToTheSettings() {
        assertEquals(SlotAction.SETTINGS, action(dockSlot(false, uncertain = true, sendError = ApiError.UNAUTHORIZED)))
        assertEquals(SlotAction.SETTINGS, action(dockSlot(false, sendError = ApiError.CONFLICT, loadError = ApiError.UNAUTHORIZED)))
    }

    @Test
    fun withNothingToSayThereIsNoLine() {
        assertNull(dockSlot(false))
        assertNull(dockSlot(false, waiting = StripGroupView(0, emptyList(), 0)))
    }

    @Test
    fun theKeyboardHidesEverythingButTheAnswerToWhatWasJustDone() {
        assertNull(dockSlot(true, null, true, ApiError.CONFLICT, ApiError.ORCA, "変更しました", waiting))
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
    fun onlyANarrowScreenWithLargeTextGivesUpTheFace() {
        assertTrue(roomForFace(320, 1.15f))
        assertFalse(roomForFace(320, 1.3f))
        assertTrue(roomForFace(360, 2f))
    }
}
