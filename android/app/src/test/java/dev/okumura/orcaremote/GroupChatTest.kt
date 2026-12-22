package dev.okumura.orcaremote

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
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
    /** Holds back the answer to a send until it completes. */
    private var answer = CompletableDeferred(Unit)
    private var stored: String? = null
    /** Mimics SharedPreferences: memory takes the value even when the disk write then fails. */
    private var saveFails: Boolean? = null // null: saves; false: commit returns false; true: throws
    private var ids = 0

    @Before fun setMain() = Dispatchers.setMain(main)
    @After fun resetMain() = Dispatchers.resetMain()

    private val members = listOf(GroupMember("a", "開発A"))
    private val morning = GroupTarget("朝会", members, "全員")
    private fun page(revision: Long, vararg ids: String, target: GroupTarget? = morning) =
        GroupMessages(revision, ids.map { GroupMessage(it, "owner", "あなた", "t", 1) }, target = target)

    private fun chat(connection: String = "https://a.example/", group: String = "g", state: SavedStateHandle = SavedStateHandle()) = GroupChat(
        connection, group, state,
        loadOperation = { stored }, saveOperation = {
            stored = it
            if (saveFails == true) throw IllegalStateException()
            saveFails == null
        },
        fetch = { pages.receive().let { it as? GroupMessages ?: throw ApiFailure(it as ApiError) } },
        post = { op -> posts += op; answer.await(); outcome?.let { throw ApiFailure(it) } },
        newId = { "id-${++ids}" },
    )

    private fun GroupChat.refresh(quiet: Boolean = false) {
        viewModelScope.launch { load(quiet = quiet) }
    }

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
        assertEquals(listOf(GroupOperation("https://a.example/", "g", "id-1", "全員へ", 3, morning)), posts)
        assertEquals("", chat.draft)
        assertNull(stored)
    }

    @Test
    fun aChangedRevisionKeepsTheDraftAndWaitsForConfirmation() {
        val chat = chat().loaded(page(3))
        chat.edit("全員へ")
        chat.loaded(page(4))
        assertEquals(3L, chat.addressee?.revision)
        assertTrue(chat.needsConfirm)
        assertFalse(chat.canSend)
        chat.send()
        main.scheduler.runCurrent()
        assertTrue(posts.isEmpty())
        assertEquals("全員へ", chat.draft)
        chat.confirm(chat.data!!.addressee)
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(4L, posts.single().revision)
    }

    @Test
    fun aQuietReadUnderWayHoldsUpNoConfirmationAndStillAsksAgainForWhatItBrings() {
        val chat = chat().loaded(page(3))
        chat.edit("全員へ")
        chat.loaded(page(4))
        chat.refresh(quiet = true)
        main.scheduler.runCurrent()
        assertFalse(chat.loading)
        chat.confirm(chat.data!!.addressee)
        assertTrue(chat.canSend)
        pages.trySend(page(5))
        main.scheduler.runCurrent()
        assertEquals(4L, chat.addressee?.revision)
        assertFalse(chat.canSend)
        assertEquals("全員へ", chat.draft)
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
        chat.confirm(chat.data!!.addressee)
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

        val reopened = chat().loaded(page(3))
        assertEquals(op, reopened.operation)
        reopened.edit("別の文")
        assertFalse(reopened.canSend)
        reopened.send()
        main.scheduler.runCurrent()
        assertEquals(1, posts.size)

        // Another group or connection never picks it up.
        assertNull(chat(group = "other").operation)
        assertNull(chat(connection = "https://b.example/").operation)

        reopened.retry()
        main.scheduler.runCurrent()
        assertEquals(listOf(op, op), posts)
        assertEquals(op, reopened.operation)
        assertTrue(reopened.canRetry)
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
        chat.confirm(Addressee(4, null))
        assertEquals(3L, chat.addressee?.revision)
        chat.loaded(page(4))
        chat.confirm(chat.data!!.addressee)
        assertEquals(4L, chat.addressee?.revision)
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(listOf(4L), posts.map { it.revision })
    }

    @Test
    fun onlyTheRevisionOnScreenCanBeApproved() {
        val chat = chat().loaded(page(3))
        val drawn = chat.loaded(page(4, target = GroupTarget("朝会（新）", members, "開発A"))).data!!.addressee
        chat.loaded(page(5, target = GroupTarget("夜会", members, "全員")))
        chat.confirm(drawn) // Drawn before the newer read landed.
        assertEquals(3L, chat.addressee?.revision)
        assertTrue(chat.needsConfirm)
        chat.confirm(chat.data!!.addressee)
        assertEquals(5L, chat.addressee?.revision)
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

    @Test
    fun aSendThatArrivedFreesTheBoxWhileTheReadsAroundItHang() {
        val chat = chat().loaded(page(3))
        chat.refresh() // Under way before the send, and not answered yet.
        main.scheduler.runCurrent()
        chat.edit("全員へ")
        chat.send()
        main.scheduler.runCurrent()
        assertFalse(chat.sending)
        assertNull(stored)
        assertEquals("", chat.draft)
        assertEquals(posts, chat.sent)

        // That earlier read may not know the message yet: it stays on screen until the read after the send is in.
        pages.trySend(page(3))
        main.scheduler.runCurrent()
        assertEquals(posts, chat.sent)
        chat.edit("次")
        assertTrue(chat.canSend)
        pages.trySend(page(3, "id-1"))
        main.scheduler.runCurrent()
        assertTrue(chat.sent.isEmpty())
    }

    @Test
    fun aSentMessageIsNeverShownTwice() {
        val chat = chat().loaded(page(3))
        chat.refresh()
        main.scheduler.runCurrent()
        chat.edit("全員へ")
        chat.send()
        main.scheduler.runCurrent()
        pages.trySend(page(3, "id-1")) // The read from before the send already has it.
        main.scheduler.runCurrent()
        assertTrue(chat.sent.isEmpty())
    }

    @Test
    fun aMessageReadBeforeItsSendIsAnsweredIsNotShownTwiceEither() {
        val chat = chat().loaded(page(3))
        chat.refresh()
        main.scheduler.runCurrent()
        answer = CompletableDeferred()
        chat.edit("全員へ")
        chat.send()
        main.scheduler.runCurrent()
        pages.trySend(page(3, "id-1"))
        main.scheduler.runCurrent()
        assertTrue(chat.sending)
        answer.complete(Unit)
        main.scheduler.runCurrent()
        assertFalse(chat.sending)
        // The read after the send is still under way.
        assertEquals(listOf("id-1"), chat.data!!.messages.map { it.id } + chat.sent.map { it.messageId })
    }

    private fun uncertain(text: String = "全員へ"): GroupOperation {
        outcome = ApiError.UNKNOWN_RESULT
        chat().loaded(page(3)).apply { edit(text); send() }
        main.scheduler.runCurrent()
        return posts.single()
    }

    @Test
    fun theSameRevisionWithSwappedNamesNeedsConfirmingAgain() {
        val state = SavedStateHandle()
        val two = listOf(GroupMember("a", "開発A"), GroupMember("b", "開発B"))
        val swapped = listOf(GroupMember("a", "開発B"), GroupMember("b", "開発A"))
        val chat = chat(state = state).loaded(page(3, target = GroupTarget("朝会", two, "開発A")))
        chat.edit("全員へ")
        val before = chat.data!!.addressee
        chat.loaded(page(3, target = GroupTarget("朝会", swapped, "開発A")))
        assertTrue(chat.needsConfirm)
        assertFalse(chat.canSend)
        val drawn = chat.data!!.addressee
        chat.loaded(page(3, target = GroupTarget("朝会", swapped, "全員")))
        chat.confirm(drawn) // Same revision, but the replier on screen is not the latest one.
        assertEquals(before, chat.addressee)
        chat.loaded(page(3, target = GroupTarget("朝会", swapped, "開発A")))
        // The pinned pair outlives the process, so a restored screen does not adopt the newer read silently.
        assertTrue(chat(state = state).loaded(page(3, target = GroupTarget("朝会", swapped, "開発A"))).needsConfirm)
        chat.confirm(chat.data!!.addressee)
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(GroupTarget("朝会", swapped, "開発A"), posts.single().target)
        assertEquals(3L, posts.single().revision)
    }

    @Test
    fun aRecordFromBeforeTargetsIsNeverSentAgainNorGivenAGuessedTarget() {
        stored = """{"connection":"https://a.example/","groupId":"g","messageId":"id-0","text":"昔の文","revision":3}"""
        val chat = chat().loaded(page(3))
        assertNull(chat.operation!!.target)
        assertFalse(chat.canRetry)
        chat.retry()
        main.scheduler.runCurrent()
        assertTrue(posts.isEmpty())
        chat.markAsNotSent()
        assertEquals("昔の文", chat.draft)
        // The text's target is unknown, so even the unchanged revision has to be confirmed first.
        assertTrue(chat.needsConfirm)
        assertFalse(chat.canSend)
        chat.confirm(chat.data!!.addressee)
        chat.send()
        main.scheduler.runCurrent()
        assertEquals(listOf(GroupOperation("https://a.example/", "g", "id-1", "昔の文", 3, morning)), posts)
    }

    @Test
    fun aChangedTargetStopsTheRetryAndTheReturnedTextNeedsConfirming() {
        val op = uncertain()
        val chat = chat().loaded(page(3, target = GroupTarget("朝会", members, "開発A")))
        assertFalse(chat.canRetry)
        chat.retry()
        main.scheduler.runCurrent()
        assertEquals(listOf(op), posts)
        chat.markAsNotSent()
        assertEquals("全員へ", chat.draft)
        assertEquals(op.addressee, chat.addressee)
        assertTrue(chat.needsConfirm)
        assertFalse(chat.canSend)
    }

    @Test
    fun notArrivedNeedsAReadStartedAfterTheRefusalAndAnArrivalStillSettlesLater() {
        val op = uncertain()
        val chat = chat().loaded(page(3))
        chat.refresh() // Already reading when the retry is refused.
        main.scheduler.runCurrent()
        outcome = ApiError.CONFLICT
        chat.retry()
        main.scheduler.runCurrent()
        assertTrue(chat.canRetry.not())
        pages.trySend(page(3)) // The earlier read: it started before the refusal.
        main.scheduler.runCurrent()
        assertFalse(chat.canMarkAsNotSent)
        chat.markAsNotSent()
        assertEquals(op, chat.operation)
        pages.trySend(ApiError.CONNECTION) // The read after the refusal fails.
        main.scheduler.runCurrent()
        assertFalse(chat.canMarkAsNotSent)
        assertEquals(op, chat.operation)

        // Reopened later, the same id is still there and the history settles it once it shows up.
        val reopened = chat().loaded(page(3, "id-1"))
        assertNull(reopened.operation)
        assertNull(stored)
        assertEquals(listOf(op, op), posts)

        // Before that, a successful read after the refusal would have allowed it.
        assertTrue(chat.loaded(page(3)).canMarkAsNotSent)
    }

    @Test
    fun anotherDraftIsNeitherOverwrittenNorMergedAndTheRecordStays() {
        val op = uncertain()
        val chat = chat().loaded(page(3))
        outcome = ApiError.CONFLICT
        chat.retry()
        main.scheduler.runCurrent()
        pages.trySend(page(3))
        main.scheduler.runCurrent()
        chat.edit("別の文")
        assertFalse(chat.canMarkAsNotSent)
        chat.markAsNotSent()
        assertEquals("別の文", chat.draft)
        assertEquals(op, chat.operation)
        assertEquals(op, apiJson.decodeFromString<GroupOperation>(stored!!))
        chat.edit("全員へ") // The very same text is no conflict.
        chat.markAsNotSent()
        assertEquals("全員へ", chat.draft)
        assertNull(chat.operation)
        assertEquals(listOf(op, op), posts)
    }
}
