package dev.okumura.orcaremote

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal enum class StripGroup(val label: String) { WAITING("判断待ち"), WORKING("進行中"), DONE("きょう終わったこと") }

/** [number] <= 0 means no item: a tap opens [chatId] or the bot's chats. */
internal data class StripRow(val bot: String, val avatar: String?, val title: String, val result: String?, val number: Long, val chatId: String?)

/** Rows per group. Waiting items (needs_you) are counted by the bot's own count elsewhere; this list is capped by the board. */
internal fun BoardSnapshot.stripRows(today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Map<StripGroup, List<StripRow>> {
    fun BoardTask.row() = StripRow(bot, avatar, title.ifBlank { "#$number" }, result, number, chatId)
    return mapOf(
        StripGroup.WAITING to tasks.filter { it.status == "needs_you" }.map { it.row() },
        StripGroup.WORKING to tasks.filter { it.status == "in_progress" || it.status == "waiting" }.map { it.row() },
        StripGroup.DONE to done.filter { Instant.ofEpochMilli(it.closedAt).atZone(zone).toLocalDate() == today }
            .sortedByDescending { it.closedAt }
            .map { StripRow(it.bot, it.avatar, it.title.ifBlank { "#${it.number}" }, it.result, it.number, it.chatId) },
    )
}

@Composable
internal fun ActivityStrip(
    board: BoardSnapshot, today: LocalDate, openItem: (String, Long) -> Unit, openChat: (String, String) -> Unit,
    openChats: (String) -> Unit,
) {
    val rows = board.stripRows(today)
    // The waiting count is the bots' own, so it stays right past the board's row cap.
    val counts = StripGroup.entries.associateWith { if (it == StripGroup.WAITING) board.pendingCount else rows.getValue(it).size }
    var open by rememberSaveable { mutableStateOf<StripGroup?>(null) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = OrcaInset), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            for (group in StripGroup.entries) {
                val count = counts.getValue(group)
                Text(
                    "${group.label} $count",
                    Modifier.clickable(enabled = count > 0) { open = if (open == group) null else group }
                        .semantics { selected = open == group }.padding(vertical = 10.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = when {
                        count == 0 -> colors.onSurfaceVariant
                        open == group -> colors.primary
                        group == StripGroup.WAITING -> colors.tertiary
                        else -> colors.onSurface
                    },
                    maxLines = 1,
                )
            }
        }
        open?.let { group ->
            Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                for (row in rows.getValue(group)) {
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            when {
                                row.number > 0 -> openItem(row.bot, row.number)
                                row.chatId != null -> openChat(row.bot, row.chatId)
                                else -> openChats(row.bot)
                            }
                        }.padding(horizontal = OrcaInset, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(painterResource(boardIcon(row.avatar)), row.bot, Modifier.size(28.dp).clip(CircleShape))
                        Column(Modifier.weight(1f)) {
                            Text(row.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            row.result?.let {
                                Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}
