package dev.okumura.orcaremote

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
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

    @Test fun transientItemFailureKeepsExistingAnswerControlsEnabled() {
        assertTrue(canAnswerItem("needs_you", ApiError.TIMEOUT))
        assertTrue(canAnswerItem("needs_you", ApiError.CONNECTION))
        assertTrue(canAnswerItem("needs_you", ApiError.ORCA))
        assertFalse(canAnswerItem("needs_you", ApiError.UNAUTHORIZED))
        assertFalse(canAnswerItem("needs_you", ApiError.NOT_FOUND))
        assertFalse(canAnswerItem(null, ApiError.TIMEOUT))
        assertFalse(canAnswerItem("done", null))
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
