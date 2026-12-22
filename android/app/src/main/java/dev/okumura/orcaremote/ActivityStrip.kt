package dev.okumura.orcaremote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal enum class StripGroup(val label: String) { WAITING("判断待ち"), WORKING("進行中"), DONE("きょう完了") }

/** [hidden] is how many more the server counted than it listed. */
internal data class StripGroupView(val count: Int, val rows: List<ActivityRow>, val hidden: Int)

/** Groups to show; one the server could not provide (old server, unreadable closed list) is absent, never 0. */
internal fun BoardSnapshot.stripGroups(today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Map<StripGroup, StripGroupView> {
    val activity = activity ?: return emptyMap()
    fun ActivityGroup.view() = StripGroupView(count, rows, (count - rows.size).coerceAtLeast(0))
    val todays = activity.done?.rows.orEmpty()
        .filter { Instant.ofEpochMilli(it.closedAt).atZone(zone).toLocalDate() == today }.sortedByDescending { it.closedAt }
    return buildMap {
        put(StripGroup.WAITING, activity.waiting.view())
        put(StripGroup.WORKING, activity.working.view())
        if (activity.done != null) put(StripGroup.DONE, StripGroupView(todays.size, todays.take(StripRowCap), (todays.size - StripRowCap).coerceAtLeast(0)))
    }
}

/** Without the rows that [gone] says are no longer there. */
internal fun StripGroupView.without(gone: (ActivityRow) -> Boolean): StripGroupView {
    val left = rows.filterNot(gone)
    return copy(count = count - (rows.size - left.size), rows = left)
}

private const val StripRowCap = 20

/** The groups the line under the newest message shows: running now and finished today, each only with something in it. */
internal fun Map<StripGroup, StripGroupView>.nowGroups() =
    listOf(StripGroup.WORKING, StripGroup.DONE).filter { (this[it]?.count ?: 0) > 0 }

/** The board for the main chat's numbers: once the conversation shows, whenever the board changes, and now and then in case nothing tells. */
@Composable
internal fun rememberStripModel(api: OrcaApi, enabled: Boolean, ready: Boolean): ScreenModel<BoardSnapshot>? {
    if (!enabled) return null
    val model: ScreenModel<BoardSnapshot> = viewModel(key = "activity strip") { ScreenModel { api.board() ?: BoardSnapshot() } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Subscribing replays "everything changed", so each return to the screen also reads once; not before the conversation shows.
    LaunchedEffect(model, lifecycle, api, ready) {
        if (ready) lifecycle.collectLiveUpdates(api.connection, ScreenUpdates.BOARD) { model.load(afterCurrent = true) }
    }
    LaunchedEffect(model, lifecycle, ready) {
        if (ready) lifecycle.reread({ rereadEvery(model.error, usual = 30_000) }) { model.load() }
    }
    return model
}

@Composable
internal fun NowLine(groups: Map<StripGroup, StripGroupView>, open: (StripGroup) -> Unit) = FlowRow(
    Modifier.padding(top = OrcaGap), horizontalArrangement = Arrangement.spacedBy(24.dp),
) {
    for (group in groups.nowGroups()) Row(
        Modifier.clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { open(group) }.heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(group.label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Text("${groups.getValue(group).count}", style = MaterialTheme.typography.labelLarge)
    }
}

/** The items behind one of those numbers. */
@Composable
internal fun StripSheet(group: StripGroup, view: StripGroupView, openItem: (String, Long) -> Unit, close: () -> Unit) = OrcaSheet(close) { leave ->
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Text(group.label, Modifier.padding(horizontal = OrcaInset, vertical = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    for (row in view.rows) Row(
        Modifier.fillMaxWidth().clickable { leave { openItem(row.bot, row.number) } }
            .heightIn(min = 52.dp).padding(horizontal = OrcaInset, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(OrcaGap), verticalAlignment = Alignment.CenterVertically,
    ) {
        BotFace(row.bot, row.avatar, 32.dp, row.bot)
        Column(Modifier.weight(1f)) {
            Text(row.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            row.result?.let {
                Text(it, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (view.hidden > 0) Text("ほか ${view.hidden}件", Modifier.padding(horizontal = OrcaInset, vertical = OrcaGap), color = quiet, style = MaterialTheme.typography.bodySmall)
}
