package dev.okumura.orcaremote

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class EventStreamTest {
    @Test fun fragmentedUtf8CommentsAndMultilineData() = runTest {
        val text = "\uFEFF: ping\r\nevent: ready\rdata: {\"at\":1}\r\r" +
            "event: change\ndata: {\"items\":true,\ndata: \"summary\":false,\"bots\":true,\"at\":2,\"extra\":\"返信\"}\n\n" +
            "event: ready\ndata: {\"at\":3}"
        val stream = object : FilterInputStream(ByteArrayInputStream(text.toByteArray())) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(1, len))
        }
        val events = mutableListOf<StreamEvent>()
        readEvents(stream.bufferedReader(), events::add)
        assertEquals(listOf("ready", "change"), events.map { it.event })
        assertTrue(events[1].data.contains('\n'))
        assertEquals(listOf(SyncTarget.BOTH, SyncTarget.BOTH), events.map { it.changes()?.syncTarget() })
    }

    @Test fun malformedAndUnknownEventsDoNotInterruptNextFrame() = runTest {
        val sync = mutableListOf<SyncTarget?>()
        readEvents("event: change\ndata: not-json\n\nevent: change\ndata: {}\n\ndata: {}\n\nevent: ready\ndata: {\"at\":5}\n\n".reader().buffered()) {
            sync += it.changes()?.syncTarget()
        }
        assertEquals(listOf(null, null, null, SyncTarget.BOTH), sync)
    }

    @Test fun changeFlagsSelectOnlyAffectedSnapshots() {
        fun change(items: Boolean = false, summary: Boolean = false, bots: Boolean = false, board: Boolean? = null): SyncTarget? {
            val optionalBoard = board?.let { ""","board":$it""" }.orEmpty()
            val data = """{"at":2,"items":$items,"summary":$summary,"bots":$bots$optionalBoard}"""
            return StreamEvent("change", data).changes()?.syncTarget()
        }
        assertEquals(SyncTarget.BOARD, change(board = true))
        assertEquals(SyncTarget.NOTIFICATIONS, change(items = true, board = false))
        assertEquals(SyncTarget.NOTIFICATIONS, change(summary = true))
        assertEquals(SyncTarget.BOTH, change(bots = true))
        assertEquals(SyncTarget.BOTH, change(items = true, board = true))
        assertEquals(SyncTarget.BOTH, change(summary = true, board = true))
        assertNull(change())
    }

    @Test fun taskEventsRefreshTaskScreensAndBoardEventsOnlyTheStrip() {
        fun affected(json: String) = ScreenUpdates.entries.filter {
            it.affected(checkNotNull(StreamEvent("change", json).changes()))
        }
        assertEquals(listOf(ScreenUpdates.TASKS, ScreenUpdates.BOARD), affected(
            """{"at":2,"items":false,"summary":false,"bots":false,"board":true,"memoTasks":true}""",
        ))
        assertEquals(listOf(ScreenUpdates.BOARD), affected("""{"at":2,"items":false,"summary":false,"bots":false,"board":true}"""))
        assertEquals(listOf(ScreenUpdates.BOTS, ScreenUpdates.CHATS, ScreenUpdates.ITEMS, ScreenUpdates.BOARD), affected(
            """{"at":2,"items":true,"summary":false,"bots":false,"board":true}""",
        ))
    }

    @Test fun pcTabChangesRefreshOnlyChatListsAndNeverNotificationsOrWidgets() = runTest {
        val json = """{"at":3,"items":false,"summary":false,"bots":false,"board":false,"memoTasks":false,"chats":true}"""
        val change = checkNotNull(StreamEvent("change", json).changes())
        assertEquals(listOf(ScreenUpdates.CHATS), ScreenUpdates.entries.filter { it.affected(change) })
        val published = mutableListOf<ChangeEvent>()
        val synced = mutableListOf<SyncTarget>()
        deliver(change, { published.add(it) }) { synced.add(it) }
        assertEquals(listOf(change), published)
        assertTrue(synced.isEmpty())
        deliver(change.copy(chats = false, bots = true), { published.add(it) }) { synced.add(it) }
        assertEquals(listOf(SyncTarget.BOTH), synced)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun foregroundCollectionStartsFreshAndOnlyReceivesMatchingChanges() = runTest {
        val connection = checkNotNull(Connection.parse("http://100.100.1.1", "one"))
        val other = checkNotNull(Connection.parse("http://100.100.1.1", "two"))
        val task = ChangeEvent(items = false, summary = false, bots = false, at = 2, board = true, memoTasks = true)
        ForegroundUpdates.publish(connection, task.copy(at = 1))
        val seen = mutableListOf<Pair<Connection, ChangeEvent>>()
        val collecting = launch { ForegroundUpdates.forScreen(connection, ScreenUpdates.TASKS).take(2).toList(seen) }
        runCurrent()
        assertEquals(listOf(0L), seen.map { it.second.at })
        ForegroundUpdates.publish(other, task)
        runCurrent()
        ForegroundUpdates.publish(connection, task.copy(memoTasks = false))
        runCurrent()
        assertEquals(1, seen.size)
        ForegroundUpdates.publish(connection, task)
        collecting.join()
        assertEquals(listOf(0L, 2L), seen.map { it.second.at })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun boardOnlyBurstDoesNotEraseAnUnreadTaskSignal() = runTest {
        val connection = checkNotNull(Connection.parse("http://100.100.1.1", "burst"))
        val seen = mutableListOf<Long>()
        val collecting = launch {
            ForegroundUpdates.forScreen(connection, ScreenUpdates.TASKS).take(2).collect { seen.add(it.second.at) }
        }
        runCurrent()
        val task = ChangeEvent(items = false, summary = false, bots = false, at = 7, board = true, memoTasks = true)
        launch {
            ForegroundUpdates.publish(connection, task)
            ForegroundUpdates.publish(connection, task.copy(at = 8, memoTasks = false))
        }
        runCurrent()
        collecting.cancel()
        assertEquals(listOf(0L, 7L), seen)
    }

    @Test fun silentEventStreamRetriesAndDeliversReadyAgain() = runBlocking {
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/events") { exchange ->
            val at = attempts.incrementAndGet()
            try {
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write("event: ready\ndata: {\"at\":$at}\n\n".toByteArray())
                exchange.responseBody.flush()
                if (at == 1) release.await(10, TimeUnit.SECONDS)
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            val production = OrcaApi.eventsClient
            assertEquals(60_000, production.readTimeoutMillis)
            assertEquals(0, production.callTimeoutMillis)
            val client = production.newBuilder().readTimeout(250, TimeUnit.MILLISECONDS).build()
            val request = Request.Builder().url("http://127.0.0.1:${server.address.port}/events").build()
            val ready = Channel<ChangeEvent>(Channel.UNLIMITED)
            val unlock = Channel<Unit>(Channel.RENDEZVOUS)
            val listening = launch {
                listenToEvents({ client.newCall(request) }, Channel(Channel.CONFLATED), unlock) {
                    ready.trySend(it)
                }
            }
            try {
                withTimeout(8_000) {
                    assertEquals(1L, ready.receive().at)
                    assertFalse(unlock.trySend(Unit).isSuccess)
                    val next = ready.receive()
                    assertEquals(2L, next.at)
                    assertEquals(SyncTarget.BOTH, next.syncTarget())
                }
            } finally {
                listening.cancelAndJoin()
            }
        } finally {
            release.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test fun unlockRefreshCooldownCountsFromLastAcceptedUnlock() {
        val cooldown = UnlockRefreshCooldown()
        assertTrue(cooldown.take(0))
        assertFalse(cooldown.take(10_000))
        assertFalse(cooldown.take(14_999))
        assertTrue(cooldown.take(15_000))
        assertFalse(cooldown.take(15_001))
    }

    @Test fun reconnectBackoffIsCapped() {
        assertEquals(listOf(3000L, 6000L, 12000L, 30000L, 60000L, 60000L), (0..5).map(::reconnectDelay))
    }
}
