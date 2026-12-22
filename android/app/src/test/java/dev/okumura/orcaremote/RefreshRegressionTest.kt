package dev.okumura.orcaremote

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RefreshRegressionTest {
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    @Test fun liveScreenReadsDuringStartBeforeResume() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val owner = Owner()
            val connection = checkNotNull(Connection.parse("http://100.100.1.1", "test"))
            var refreshes = 0
            val collection = launch { owner.lifecycle.collectLiveUpdates(connection, ScreenUpdates.TASKS) { refreshes++ } }
            runCurrent()
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            runCurrent()
            collection.cancel()
            assertEquals(1, refreshes)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun onMain(test: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            test()
        } finally {
            backgroundScope.coroutineContext.cancelChildren()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    /** Lets time pass as the app sees it, where a changed state is known at once. */
    private fun TestScope.pass(seconds: Int) = repeat(seconds) {
        Snapshot.sendApplyNotifications()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test fun anOpenScreenIsReadAgainOnlyWhileItShowsAndNothingIsBeingSent() = onMain {
        val owner = Owner()
        var reads = 0
        var sending = false
        backgroundScope.launch { owner.lifecycle.reread({ rereadEvery(null) }, { sending }) { reads++ } }
        fun readsIn(seconds: Int): Int {
            reads = 0
            pass(seconds)
            return reads
        }
        assertEquals("not on screen yet", 0, readsIn(60))
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(3, readsIn(30))
        sending = true
        assertEquals(0, readsIn(30))
        sending = false
        assertEquals(3, readsIn(30))
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        assertEquals("left the screen", 0, readsIn(60))
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(3, readsIn(30))
    }

    @Test fun readingAgainEndsWithAnErrorItCannotCureUntilTheOwnersReadWorks() = onMain {
        val owner = Owner().apply { lifecycle.currentState = Lifecycle.State.STARTED }
        var answer: ApiError? = null
        var reads = 0
        val board = ScreenModel { reads++; answer?.let { throw ApiFailure(it) } }
        backgroundScope.launch { owner.lifecycle.reread({ rereadEvery(board.error, usual = 30_000) }) { board.load() } }
        pass(60)
        assertEquals(2, reads)
        answer = ApiError.ORCA
        pass(60)
        assertEquals("goes on trying", 4, reads)
        answer = ApiError.UNAUTHORIZED
        pass(300)
        assertEquals("the read that finds out is the last", 5, reads)
        answer = null
        board.load()
        pass(60)
        assertEquals(8, reads)
    }

    @Test fun whatWasReadCountsFromWhenItWasAskedForAndAFailureChangesNothing() = onMain {
        val slow = CompletableDeferred<Unit>()
        var answer: ApiError? = null
        val model = ScreenModel { slow.await(); answer?.let { throw ApiFailure(it) }; 1 }
        val before = System.currentTimeMillis()
        launch { model.load() }
        runCurrent()
        val asked = System.currentTimeMillis()
        // The answer comes at a later time than the question went.
        while (System.currentTimeMillis() == asked) Unit
        slow.complete(Unit)
        runCurrent()
        assertEquals(1, model.data)
        assertTrue(model.askedAt in before..asked)
        answer = ApiError.TIMEOUT
        model.load()
        assertTrue(model.askedAt in before..asked)
        // The same again is still newer, and a screen has to notice.
        val shown = derivedStateOf { model.askedAt }
        assertTrue(shown.value in before..asked)
        answer = null
        model.load()
        assertTrue(shown.value > asked)
    }

    @Test fun aConversationIsReadFasterFromTheMomentItWorks() = onMain {
        val owner = Owner().apply { lifecycle.currentState = Lifecycle.State.STARTED }
        var working by mutableStateOf(false)
        var reads = 0
        backgroundScope.launch { owner.lifecycle.reread({ rereadEvery(null, working) }) { reads++ } }
        pass(8)
        working = true
        pass(6)
        assertEquals(1, reads)
        pass(10)
        assertEquals(3, reads)
    }

    @Test fun aConversationIsStoredAsReadOnlyForNewContentAndOnLeavingYetTheListsTellTheSame() = onMain {
        val owner = Owner().apply { lifecycle.currentState = Lifecycle.State.RESUMED }
        var writes = 0
        val meta = ChatMetaStore(emptyMap()) { _, _ -> writes++ }
        val markedByEveryRead = ChatMetaStore(emptyMap()) { _, _ -> }
        val shown = MutableStateFlow<ConversationSnapshot?>(null)
        backgroundScope.launch { owner.lifecycle.keepRead(shown, meta, "B", "c") }
        fun writesAfter(change: () -> Unit): Int {
            writes = 0
            change()
            runCurrent()
            return writes
        }
        fun read(at: Long, text: String) = writesAfter {
            shown.value = ConversationSnapshot(Messages(entries = listOf(Entry.Message("assistant", text))), at)
            markedByEveryRead.markRead("B", "c", at)
        }
        assertEquals(1, read(10, "一"))
        for (at in 20L..60L step 10) assertEquals(0, read(at, "一"))
        assertEquals(1, read(70, "二"))
        assertEquals(0, read(80, "二"))
        assertEquals(1, writesAfter { owner.lifecycle.currentState = Lifecycle.State.STARTED })
        // The chat's own row and the bot's, for activity at any time.
        fun ChatMetaStore.unreadAt(at: Long): List<Boolean> {
            val chat = Chat("c", home = true, lastActivityAt = at)
            observeChats("B", listOf(chat))
            return listOf(unread("B", chat), unread(Bot("1", "B", lastActivityAt = at)))
        }
        for (at in 0L..100L) {
            assertEquals("$at", List(2) { at > 80 }, markedByEveryRead.unreadAt(at))
            assertEquals("$at", List(2) { at > 80 }, meta.unreadAt(at))
        }
    }

    @Test fun leavingAConversationKeepsAReplyItNeverShowedUnread() = onMain {
        val owner = Owner().apply { lifecycle.currentState = Lifecycle.State.RESUMED }
        val meta = ChatMetaStore(emptyMap()) { _, _ -> }
        fun listed(at: Long) = Chat("c", home = true, lastActivityAt = at).also { meta.observeChats("B", listOf(it)) }
        listed(10)
        val shown = MutableStateFlow<ConversationSnapshot?>(ConversationSnapshot(Messages(entries = emptyList()), 20))
        backgroundScope.launch { owner.lifecycle.keepRead(shown, meta, "B", "c") }
        runCurrent()
        val reply = listed(30)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        runCurrent()
        assertTrue(meta.unread("B", reply))
        assertTrue(meta.unread(Bot("1", "B", lastActivityAt = 30)))

        // Once shown it is read, even when the phone's clock is behind the server's.
        shown.value = ConversationSnapshot(Messages(entries = listOf(Entry.Message("assistant", "返事"))), 29)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        runCurrent()
        assertFalse(meta.unread("B", reply))
    }

    @Test fun boardRefreshesWhenLeavingOrDisposingExactlyOnce() {
        val owner = Owner()
        var refreshes = 0
        val stop = owner.lifecycle.watchBoardRefresh { refreshes++ }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(1, refreshes)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(2, refreshes)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        stop()
        assertEquals(4, refreshes)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(4, refreshes)
    }

    @Test fun lateWidgetCountCannotOverwriteNewerCountOrConnectionReset() {
        val updates = WidgetPendingUpdates()
        val older = updates.start()
        val newer = updates.start()
        val abandoned = updates.start()
        val writes = mutableListOf<Int>()
        updates.publish(abandoned, isCurrent = { false }) { writes.add(9) }
        updates.publish(newer) { writes.add(5) }
        updates.publish(older) { writes.add(2) }
        val inFlight = updates.start()
        updates.reset { writes.add(-1) }
        updates.publish(inFlight) { writes.add(8) }
        assertEquals(listOf(5, -1), writes)
    }

    @Test fun slowQuickMemoPlacementFallsBackToOneTimeWork() = runTest {
        var queued = 0
        refreshQuickMemoWithinBroadcast(read = { delay(7_001) }, retry = { queued++ })
        assertEquals(1, queued)
        refreshQuickMemoWithinBroadcast(read = {}, retry = { queued++ })
        assertEquals(1, queued)
    }

    @Test fun boardRefreshPublishesQuickMemoCountFromItsOwnSnapshot() = runTest {
        val snapshot = apiJson.decodeFromString<BoardSnapshot>("""{"bots":[
            {"id":"a","name":"A","needsYou":2},{"id":"b","name":"B","needsYou":3}]}""")
        var reads = 0
        val counts = mutableListOf<Int>()
        val board = readBoardForWidgets({ reads++; snapshot }, counts::add)
        assertSame(snapshot, board)
        assertEquals(1, reads)
        assertEquals(listOf(5), counts)
        readBoardForWidgets({ null }, counts::add)
        assertEquals(listOf(5), counts)
    }
}
