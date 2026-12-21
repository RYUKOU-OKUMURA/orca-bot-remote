package dev.okumura.orcaremote

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GroupChatTest {
    private val main = StandardTestDispatcher()
    private val pages = Channel<Any>(Channel.UNLIMITED)
    private val posts = mutableListOf<GroupOperation>()
    private var outcome: ApiError? = null
    private var stored: String? = null
    /** Mimics SharedPreferences: memory takes the value even when the disk write then fails. */
    private var saveFails: Boolean? = null // null: saves; false: commit returns false; true: throws
    private var ids = 0

    @Before fun setMain() = Dispatchers.setMain(main)
    @After fun resetMain() = Dispatchers.resetMain()

    private val members = listOf(GroupMember("a", "開発A"))
    private fun page(revision: Long, vararg ids: String, target: GroupTarget? = GroupTarget("朝会", members, "全員")) =
        GroupMessages(revision, ids.map { GroupMessage(it, "owner", "あなた", "t", 1) }, target = target)

    private fun chat(connection: String = "https://a.example/", group: String = "g") = GroupChat(
        connection, group, SavedStateHandle(),
        loadOperation = { stored }, saveOperation = {
            stored = it
            if (saveFails == true) throw IllegalStateException()
            saveFails == null
        },
        fetch = { pages.receive().let { it as? GroupMessages ?: throw ApiFailure(it as ApiError) } },
        post = { op -> posts += op; outcome?.let { throw ApiFailure(it) } },
        newId = { "id-${++ids}" },
    )

    private fun GroupChat.loaded(page: GroupMessages) = apply {
        pages.trySend(page)
        refresh()
        main.scheduler.runCurrent()
    }

    @Test
    fun nothingIsSentBeforeTheHistoryGivesATarget() {
        val chat = chat()
        chat.edit("全員へ")
        chat.send()
        main.scheduler.runCurrent()
        assertFalse(chat.canSend)
        assertTrue(posts.isEmpty())
        chat.loaded(page(3))
        assertTrue(chat.canSend)
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(listOf(GroupOperation("https://a.example/", "g", "id-1", "全員へ", 3)), posts)
        assertEquals("", chat.draft)
        assertNull(stored)
    }

    @Test
    fun aChangedRevisionKeepsTheDraftAndWaitsForConfirmation() {
        val chat = chat().loaded(page(3))
        chat.edit("全員へ")
        chat.loaded(page(4))
        assertEquals(3L, chat.target)
        assertTrue(chat.needsConfirm)
        assertFalse(chat.canSend)
        chat.send()
        main.scheduler.runCurrent()
        assertTrue(posts.isEmpty())
        assertEquals("全員へ", chat.draft)
        chat.confirm(chat.data!!.revision)
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(4L, posts.single().revision)
    }

    @Test
    fun aConflictNeedsAFreshReadThenConfirmationAndANewOperation() {
        val chat = chat().loaded(page(3))
        chat.refresh() // A read already under way when the conflict arrives does not count.
        main.scheduler.runCurrent()
        chat.edit("全員へ")
        outcome = ApiError.CONFLICT
        chat.send()
        main.scheduler.runCurrent()
        assertNull(chat.operation)
        assertNull(stored)
        assertEquals("全員へ", chat.draft)
        assertTrue(chat.needsConfirm)
        assertFalse(chat.canConfirm)
        pages.trySend(page(3))
        main.scheduler.runCurrent()
        assertFalse(chat.canConfirm)
        pages.trySend(ApiError.CONNECTION) // The read that follows the conflict fails.
        main.scheduler.runCurrent()
        assertFalse(chat.canConfirm)
        chat.loaded(page(3))
        assertTrue(chat.canConfirm)
        assertFalse(chat.canSend)
        chat.confirm(chat.data!!.revision)
        outcome = null
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(listOf("id-1", "id-2"), posts.map { it.messageId })
    }

    @Test
    fun aRefusedSendKeepsTheDraftAndStartsANewOperationNextTime() {
        val chat = chat().loaded(page(3))
        chat.edit("全員へ")
        for (refusal in listOf(ApiError.WRITE_FAILED, ApiError.BAD_REQUEST, ApiError.CONNECTION)) {
            outcome = refusal
            chat.send()
            main.scheduler.runCurrent()
            assertEquals(refusal, chat.sendError)
            assertEquals("全員へ", chat.draft)
            assertNull(chat.operation)
            assertNull(stored)
            assertTrue(chat.canSend)
        }
        assertEquals(listOf("id-1", "id-2", "id-3"), posts.map { it.messageId })
    }

    @Test
    fun anUnknownResultSurvivesReopeningAndIsRetriedOnlyAsTheSameOperation() {
        val first = chat().loaded(page(3))
        first.edit("全員へ")
        outcome = ApiError.UNKNOWN_RESULT
        first.send()
        main.scheduler.runCurrent()
        val op = posts.single()
        assertEquals(op, first.operation)

        val reopened = chat().loaded(page(5))
        assertEquals(op, reopened.operation)
        reopened.edit("別の文")
        reopened.confirm(reopened.data!!.revision)
        assertFalse(reopened.canSend)
        reopened.send()
        main.scheduler.runCurrent()
        assertEquals(1, posts.size)

        // Another group or connection never picks it up.
        assertNull(chat(group = "other").operation)
        assertNull(chat(connection = "https://b.example/").operation)

        outcome = ApiError.CONFLICT
        reopened.retry()
        main.scheduler.runCurrent()
        assertEquals(listOf(op, op), posts)
        assertEquals(op, reopened.operation)
        outcome = null
        reopened.retry()
        main.scheduler.runCurrent()
        assertEquals(listOf(op, op, op), posts)
        assertNull(stored)
        assertEquals("別の文", reopened.draft)
    }

    @Test
    fun theHistoryOrTheOwnerSettlesAnUncertainSend() {
        outcome = ApiError.UNKNOWN_RESULT
        val chat = chat().loaded(page(3))
        chat.edit("全員へ")
        chat.send()
        main.scheduler.runCurrent()
        chat.loaded(page(3, "id-1"))
        assertNull(chat.operation)
        assertNull(stored)
        assertEquals("", chat.draft)

        chat.edit("次")
        chat.send()
        main.scheduler.runCurrent()
        assertNotEquals(null, stored)
        chat.markAsSent()
        assertNull(stored)
        assertEquals(2, posts.size)
    }

    @Test
    fun anUnreadablePageAfterAGoodOneBlocksSending() {
        var broken = false
        val chat = GroupChat("https://a.example/", "g", SavedStateHandle(), { null }, { true },
            fetch = { if (broken) throw ApiFailure(ApiError.RESPONSE) else page(3) }, post = { posts += it })
        chat.edit("全員へ")
        chat.refresh()
        main.scheduler.runCurrent()
        assertTrue(chat.canSend)
        broken = true
        chat.refresh()
        main.scheduler.runCurrent()
        assertNull(chat.data)
        assertFalse(chat.canSend)
        chat.send()
        main.scheduler.runCurrent()
        assertTrue(posts.isEmpty())
    }

    @Test
    fun withoutTargetDetailsNothingCanBeSentOrApproved() {
        val chat = chat().loaded(page(3, "m", target = null))
        chat.edit("全員へ")
        assertEquals(listOf("m"), chat.data!!.messages.map { it.id })
        assertFalse(chat.canSend)
        chat.send()
        chat.loaded(page(4, target = null))
        assertTrue(chat.needsConfirm)
        assertFalse(chat.canConfirm)
        chat.confirm(4)
        assertEquals(3L, chat.target)
        chat.loaded(page(4))
        chat.confirm(4)
        assertEquals(4L, chat.target)
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(listOf(4L), posts.map { it.revision })
    }

    @Test
    fun onlyTheRevisionOnScreenCanBeApproved() {
        val chat = chat().loaded(page(3))
        chat.loaded(page(4, target = GroupTarget("朝会（新）", members, "開発A")))
        chat.loaded(page(5, target = GroupTarget("夜会", members, "全員")))
        chat.confirm(4) // Drawn before the newer read landed.
        assertEquals(3L, chat.target)
        assertTrue(chat.needsConfirm)
        chat.confirm(5)
        assertEquals(5L, chat.target)
        assertFalse(chat.needsConfirm)
    }

    @Test
    fun anUnsavedOperationIsNeverPostedAndTheNextTryStartsAfresh() {
        val chat = chat().loaded(page(3))
        chat.edit("全員へ")
        for (failure in listOf(false, true)) {
            saveFails = failure
            chat.send()
            main.scheduler.runCurrent()
            assertTrue(posts.isEmpty())
            assertEquals(ApiError.NOT_SAVED, chat.sendError)
            assertEquals("全員へ", chat.draft)
            assertNull(chat.operation)
            assertNull(stored) // The half-written record is taken back, so reopening shows nothing stale.
            assertNull(chat().operation)
            assertTrue(chat.canSend)
        }
        saveFails = null
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(listOf("id-3"), posts.map { it.messageId })
        assertEquals("", chat.draft)
    }

    @Test
    fun aRefusedRetryLetsTheOwnerTakeTheTextBackWithoutSending() {
        outcome = ApiError.UNKNOWN_RESULT
        chat().loaded(page(3)).apply { edit("全員へ"); send() }
        main.scheduler.runCurrent()
        val op = posts.single()

        val reopened = chat().loaded(page(3))
        assertEquals("", reopened.draft)
        outcome = ApiError.CONFLICT
        reopened.retry()
        main.scheduler.runCurrent()
        assertEquals(ApiError.CONFLICT, reopened.sendError)
        pages.trySend(page(3)) // The re-read after the refusal: the message is not in it.
        main.scheduler.runCurrent()
        assertEquals(op, reopened.operation)

        reopened.markAsNotSent()
        assertNull(reopened.operation)
        assertNull(stored)
        assertEquals("全員へ", reopened.draft)
        assertNull(reopened.sendError)
        assertEquals(listOf(op, op), posts)
        // Sending it again is a new operation the owner starts.
        outcome = null
        reopened.send()
        main.scheduler.runCurrent()
        assertEquals(listOf("id-1", "id-1", "id-2"), posts.map { it.messageId })
    }

    @Test
    fun aRefusedRetryWhoseMessageArrivedSettlesAsSent() {
        outcome = ApiError.UNKNOWN_RESULT
        val chat = chat().loaded(page(3))
        chat.edit("全員へ")
        chat.send()
        main.scheduler.runCurrent()
        outcome = ApiError.CONFLICT
        chat.retry()
        main.scheduler.runCurrent()
        pages.trySend(page(3, "id-1"))
        main.scheduler.runCurrent()
        assertNull(chat.operation)
        assertNull(stored)
        assertEquals("", chat.draft)
        assertEquals(2, posts.size)
    }
}
