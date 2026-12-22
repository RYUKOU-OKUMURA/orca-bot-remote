package dev.okumura.orcaremote

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityStripTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private val today = LocalDate.of(2026, 12, 10)
    private fun at(hour: Int, day: Int = 10) = ZonedDateTime.of(2026, 12, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()
    private fun row(number: Long, closedAt: Long = 0, result: String? = null) = ActivityRow("A", null, number, "t$number", result, closedAt)

    @Test
    fun countsComeFromTheServerAndOnlyTodaysDoneInLocalTimeIsKept() {
        val board = BoardSnapshot(activity = BoardActivity(
            waiting = ActivityGroup(35, listOf(row(1))),
            working = ActivityGroup(3, listOf(row(2), row(3, result = "返事待ち"))),
            done = ActivityGroup(3, listOf(row(5, at(23, 9)), row(6, at(0), "メモ"), row(7, at(23)))),
        ))
        val groups = board.stripGroups(today, zone)
        assertEquals(35, groups.getValue(StripGroup.WAITING).count)
        assertEquals(34, groups.getValue(StripGroup.WAITING).hidden)
        assertEquals(3, groups.getValue(StripGroup.WORKING).count)
        assertEquals(1, groups.getValue(StripGroup.WORKING).hidden)
        val done = groups.getValue(StripGroup.DONE)
        assertEquals(listOf(7L, 6L), done.rows.map { it.number })
        assertEquals(2, done.count)
    }

    @Test
    fun anOldServerShowsNoStripAndAnUnreadableDoneListShowsNoDoneGroup() {
        assertTrue(BoardSnapshot().stripGroups(today, zone).isEmpty())
        val groups = BoardSnapshot(activity = BoardActivity(done = null)).stripGroups(today, zone)
        assertEquals(setOf(StripGroup.WAITING, StripGroup.WORKING), groups.keys)
        assertNull(groups[StripGroup.DONE])
        val empty = BoardSnapshot(activity = BoardActivity(done = ActivityGroup())).stripGroups(today, zone)
        assertEquals(0, empty.getValue(StripGroup.DONE).count)
    }

    @Test
    fun theLineUnderTheNewestMessageLeavesOutZerosAndWhatWaits() {
        val groups = BoardSnapshot(activity = BoardActivity(ActivityGroup(2, listOf(row(1))), ActivityGroup(1, listOf(row(2))), ActivityGroup()))
            .stripGroups(today, zone)
        assertEquals(listOf(StripGroup.WORKING), groups.nowGroups())
        assertTrue(emptyMap<StripGroup, StripGroupView>().nowGroups().isEmpty())
    }

    @Test
    fun doneOverTheRowCapReportsTheRest() {
        val rows = (1L..24L).map { row(it, at(12)) }
        val done = BoardSnapshot(activity = BoardActivity(done = ActivityGroup(24, rows))).stripGroups(today, zone).getValue(StripGroup.DONE)
        assertEquals(24, done.count)
        assertEquals(20, done.rows.size)
        assertEquals(4, done.hidden)
    }

    @Test
    fun answeredItemsLeaveTheRowsAndTheCount() {
        val waiting = BoardSnapshot(activity = BoardActivity(waiting = ActivityGroup(12, listOf(row(1), row(2), row(3)))))
            .stripGroups(today, zone).getValue(StripGroup.WAITING)
        val left = waiting.without { it.number == 1L }
        assertEquals(11, left.count)
        assertEquals(listOf(2L, 3L), left.rows.map { it.number })
        assertEquals(waiting, waiting.without { false })
    }

    @Test
    fun itemHeadingFollowsTheStatus() {
        assertEquals("判断待ち", itemStatusLabel("needs_you"))
        assertEquals("完了", itemStatusLabel("done"))
        assertEquals("進行中", itemStatusLabel("in_progress"))
        assertEquals("待機中", itemStatusLabel("waiting"))
    }

    @Test
    fun boardChangesAloneRefreshTheStrip() {
        fun affected(json: String) = ScreenUpdates.BOARD.affected(checkNotNull(StreamEvent("change", json).changes()))
        assertTrue(affected("""{"at":2,"items":false,"summary":false,"bots":false,"board":true}"""))
        assertEquals(false, affected("""{"at":2,"items":false,"summary":false,"bots":true,"board":false}"""))
    }
}
