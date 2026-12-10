package dev.okumura.orcaremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationDecisionTest {
    private fun item(number: Long, bot: String = "メインBot", status: String = "needs_you", questionId: String? = null) =
        PendingItem(bot, number, "タイトル", status, questionId = questionId)

    @Test
    fun firstCheckRecordsExistingItemsWithoutNotifying() {
        val result = decideNotifications(null, listOf(item(7)))

        assertTrue(result.newItems.isEmpty())
        assertEquals(NotificationHistory(setOf("7:メインBot")), result.history)
    }

    @Test
    fun onlyNewBotAndNumberPairsAreNotifiedOnce() {
        val old = item(7)
        val differentBot = item(7, bot = "別のBot")
        val differentNumber = item(8)
        val previous = decideNotifications(null, listOf(old)).history
        val result = decideNotifications(previous, listOf(old, differentBot, differentNumber, differentBot))

        assertEquals(listOf(differentBot, differentNumber), result.newItems)
        assertEquals(0, result.remainingItems)
    }

    @Test
    fun aSecondQuestionOnTheSameItemIsNotifiedEvenIfTheFirstWasNeverSeenResolved() {
        val first = item(7, questionId = "e1")
        val second = item(7, questionId = "e2")
        val previous = decideNotifications(null, listOf(first)).history

        assertTrue(decideNotifications(previous, listOf(first)).newItems.isEmpty())
        assertEquals(listOf(second), decideNotifications(previous, listOf(second)).newItems)
    }

    @Test
    fun resolvedItemsAreRemovedAndCanNotifyAgain() {
        val pending = item(7)
        val previous = decideNotifications(null, listOf(pending, item(8))).history
        val resolved = decideNotifications(previous, listOf(item(7, status = "done")))

        assertEquals(emptySet<String>(), resolved.history.items)
        assertTrue(resolved.newItems.isEmpty())
        assertEquals(listOf(pending), decideNotifications(resolved.history, listOf(pending)).newItems)
    }

    @Test
    fun firstFiveNewItemsAreIndividualAndTheRestAreCountedOnce() {
        val items = (1L..8L).map { item(it) }
        val result = decideNotifications(NotificationHistory(emptySet()), items)

        assertEquals(items.take(5), result.newItems)
        assertEquals(3, result.remainingItems)
        assertTrue(decideNotifications(result.history, items).newItems.isEmpty())
    }

    @Test
    fun deniedPermissionPrunesResolvedItemsWithoutMarkingNewArrivalsAsNotified() {
        val previous = NotificationHistory(setOf("7:メインBot"))
        val result = decideNotifications(previous, listOf(item(8)), canNotifyItems = false)

        assertTrue(result.newItems.isEmpty())
        assertEquals(NotificationHistory(emptySet()), result.history)
        assertEquals(listOf(item(8)), decideNotifications(result.history, listOf(item(8))).newItems)
    }

    @Test
    fun aFailedReadKeepsTheHistory() {
        val previous = NotificationHistory(setOf("7:メインBot"))
        assertEquals(previous, decideNotifications(previous, null).history)
    }
}
