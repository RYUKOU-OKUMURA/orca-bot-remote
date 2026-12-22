package dev.okumura.orcaremote

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay

internal enum class StripGroup(val label: String) { WAITING("判断待ち"), WORKING("進行中"), DONE("きょう終わったこと") }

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

private const val StripRowCap = 20

/** Spreads the groups across the line while all of them fit on it; once they wrap, each line starts at the left. */
private class SpreadWhenWhole(private val count: Int) : Arrangement.Horizontal {
    override fun Density.arrange(totalSize: Int, sizes: IntArray, layoutDirection: LayoutDirection, outPositions: IntArray) =
        with(if (sizes.size == count) Arrangement.SpaceBetween else Arrangement.Start) {
            arrange(totalSize, sizes, layoutDirection, outPositions)
        }
}

/** With [OrcaGap] outside, puts the numbers on the page's 16dp edge while the ripple reaches past them. */
private val StripCellPadding = OrcaInset - OrcaGap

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
        if (ready) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(30_000)
                model.load()
            }
        }
    }
    return model
}

@Composable
internal fun ActivityStrip(
    board: BoardSnapshot, today: LocalDate, openItem: (String, Long) -> Unit, openItems: () -> Unit,
) {
    val groups = board.stripGroups(today)
    if (groups.isEmpty()) return
    var chosen by rememberSaveable { mutableStateOf<StripGroup?>(null) }
    // The keyboard needs the room: a long list would push the input and send button off a small screen.
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val open = chosen.takeIf { !keyboard && it in groups }
    val maxList = minOf(240, (LocalConfiguration.current.screenHeightDp * 0.3f).toInt()).dp
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        // Number over label: three groups fit one line at 320dp; with large fonts whole groups wrap, never a label.
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = OrcaGap),
            horizontalArrangement = remember(groups.size) { SpreadWhenWhole(groups.size) },
        ) {
            for ((group, view) in groups) {
                val count = view.count
                val selected = open == group
                val color = when {
                    count == 0 -> colors.onSurfaceVariant
                    selected -> colors.primary
                    group == StripGroup.WAITING -> colors.tertiary
                    else -> colors.onSurface
                }
                Column(
                    Modifier.width(IntrinsicSize.Max).clip(MaterialTheme.shapes.small)
                        .clickable(enabled = count > 0, role = Role.Tab) { chosen = if (selected) null else group }
                        .semantics(mergeDescendants = true) { this.selected = selected }
                        .padding(start = StripCellPadding, end = StripCellPadding, top = 8.dp),
                ) {
                    Text("$count", style = MaterialTheme.typography.titleLarge, color = color)
                    Text(group.label, style = MaterialTheme.typography.labelLarge, color = color, maxLines = 1)
                    Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(2.dp)
                        .background(if (selected) colors.primary else Color.Transparent, CircleShape))
                }
            }
        }
        open?.let { group ->
            val view = groups.getValue(group)
            Column(Modifier.fillMaxWidth().heightIn(max = maxList).background(colors.surface).verticalScroll(rememberScrollState())) {
                for (row in view.rows) {
                    Row(
                        Modifier.fillMaxWidth().clickable { openItem(row.bot, row.number) }
                            .heightIn(min = 48.dp).padding(horizontal = OrcaInset, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(OrcaGap), verticalAlignment = Alignment.CenterVertically,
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
                if (view.hidden > 0) {
                    // Only waiting items have a list screen to go on to.
                    Text("ほか ${view.hidden}件", Modifier.fillMaxWidth()
                        .then(if (group == StripGroup.WAITING) Modifier.clickable(onClick = openItems) else Modifier)
                        .heightIn(min = 48.dp).padding(horizontal = OrcaInset, vertical = 12.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}
