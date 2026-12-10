package dev.okumura.orcaremote

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Test
import org.junit.Assert.assertEquals

class ActivityStripTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private val today = LocalDate.of(2026, 12, 10)
    private fun at(hour: Int, day: Int = 10) = ZonedDateTime.of(2026, 12, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun groupsByStatusAndKeepsOnlyTodaysDoneInLocalTime() {
        val board = BoardSnapshot(
            tasks = listOf(
                BoardTask("A", null, 1, "判断", "needs_you"),
                BoardTask("A", null, 2, "進行", "in_progress"),
                BoardTask("B", null, 3, "待機", "waiting", result = "返事待ち"),
                BoardTask("B", null, 4, "予定", "planned"),
            ),
            done = listOf(
                BoardDone("A", null, 5, "昨夜", closedAt = at(23, 9)),
                BoardDone("A", null, 6, "今朝0時", closedAt = at(0), result = "メモ"),
                BoardDone("B", null, 7, "夜", closedAt = at(23)),
            ),
        )
        val rows = board.stripRows(today, zone)
        assertEquals(listOf(1L), rows.getValue(StripGroup.WAITING).map { it.number })
        assertEquals(listOf(2L, 3L), rows.getValue(StripGroup.WORKING).map { it.number })
        assertEquals("返事待ち", rows.getValue(StripGroup.WORKING)[1].result)
        assertEquals(listOf(7L, 6L), rows.getValue(StripGroup.DONE).map { it.number })
    }

    @Test
    fun blankTitleFallsBackToNumber() {
        val rows = BoardSnapshot(tasks = listOf(BoardTask("A", null, 9, "", "in_progress"))).stripRows(today, zone)
        assertEquals("#9", rows.getValue(StripGroup.WORKING).single().title)
    }
}
