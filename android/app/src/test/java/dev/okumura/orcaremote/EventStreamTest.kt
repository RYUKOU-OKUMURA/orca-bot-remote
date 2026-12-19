package dev.okumura.orcaremote

import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.net.SocketTimeoutException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun readTimeoutWaitsForRetryAndUnlockReconnectsImmediately() = runTest {
        val production = OrcaApi.eventsClient
        assertEquals(60_000, production.readTimeoutMillis)
        assertEquals(0, production.callTimeoutMillis)
        val eventsType = "text/event-stream".toMediaType()
        var attempts = 0
        val client = production.newBuilder().addInterceptor { chain ->
            val at = ++attempts
            val ready = "event: ready\ndata: {\"at\":$at}\n\n"
            val body = if (at <= 2) object : ResponseBody() {
                private val pending = Buffer().writeUtf8(ready)
                private val stream = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (pending.size == 0L) throw SocketTimeoutException()
                        return pending.read(sink, byteCount)
                    }
                    override fun timeout() = Timeout.NONE
                    override fun close() = Unit
                }.buffer()
                override fun contentType() = eventsType
                override fun contentLength() = -1L
                override fun source() = stream
            } else ready.toResponseBody(eventsType)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build()
        val request = Request.Builder().url("http://127.0.0.1/events").build()
        val ready = mutableListOf<ChangeEvent>()
        val unlock = Channel<Unit>(Channel.RENDEZVOUS)
        backgroundScope.launch {
            listenToEvents({ client.newCall(request) }, Channel(Channel.CONFLATED), unlock,
                readerDispatcher = StandardTestDispatcher(testScheduler)) { change ->
                assertFalse(unlock.trySend(Unit).isSuccess) // The reader is active.
                ready.add(change)
            }
        }
        runCurrent()
        assertEquals(listOf(1L), ready.map { it.at })
        advanceTimeBy(reconnectDelay(0) - 1)
        runCurrent()
        assertEquals(1, attempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(1L, 2L), ready.map { it.at })

        assertTrue(unlock.trySend(Unit).isSuccess) // The second read timed out.
        runCurrent()
        assertEquals(listOf(1L, 2L, 3L), ready.map { it.at })
        assertEquals(SyncTarget.BOTH, ready.last().syncTarget())
        assertEquals(reconnectDelay(0), testScheduler.currentTime)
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
