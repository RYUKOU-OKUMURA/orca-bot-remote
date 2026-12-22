package dev.okumura.orcaremote

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** What waits for the owner's answer: [items] on top of the list, and a dot on the rows of [bots]. */
internal data class HomeWaiting(val items: List<PendingItem>, val bots: Set<String>)

/**
 * What still waits of [items], a list asked for at [askedAt]; null until the first read is over. When that one [failed], the
 * numbers that came with the bots tell at least whose row gets a dot.
 */
internal fun Outbox.homeWaiting(items: List<PendingItem>?, askedAt: Long, failed: Boolean, counted: CountedBots?): HomeWaiting? {
    if (items == null) {
        if (!failed) return null
        return HomeWaiting(emptyList(), counted?.let(::less).orEmpty().filter { it.needsYou > 0 }.map { it.name }.toSet())
    }
    val left = items.filter { it.status == "needs_you" && !hides(ItemRef(it.bot, it.number), it.questionId, askedAt) }
    return HomeWaiting(left, left.map { it.bot }.toSet())
}

internal enum class BotMark(val label: String) { WAITING("判断待ち"), WORKING("作業中") }

private class TopRow(val key: Any, val bot: String, val title: String, val open: () -> Unit)

/** How many rows of a card show before the owner asks for the rest. */
private const val ShownRows = 3

/**
 * What the list begins with: what waits for the owner's answer, and below it what [bots] work on. Neither before it is known
 * whether anything waits, as that would push the other one down. The list always has it, if only as thin as a line: it keeps the
 * row in front where it is, so what came in above that one, or grew from no height at all, would stay out of sight.
 */
@Composable
internal fun HomeTop(waiting: HomeWaiting?, bots: List<Bot>, avatar: (String) -> String?, openItem: (ItemRef) -> Unit, openBot: (String) -> Unit) =
    Box(Modifier.fillMaxWidth().heightIn(min = 1.dp)) {
        val colors = MaterialTheme.colorScheme
        val card = MaterialTheme.shapes.large
        val items = waiting?.items.orEmpty()
        val working = if (waiting == null) emptyList() else bots.filter { it.working }
        if (items.isNotEmpty() || working.isNotEmpty()) Column(
            // Behind both cards, so it also fills the corners between them.
            Modifier.padding(8.dp).clip(card).then(if (items.isEmpty()) Modifier else Modifier.background(waitingTint)),
        ) {
            if (items.isNotEmpty()) TopRows(BotMark.WAITING, avatar, items.map { item ->
                val ref = ItemRef(item.bot, item.number)
                TopRow(ref, item.bot, item.title) { openItem(ref) }
            })
            if (working.isNotEmpty()) Box(Modifier.clip(card).background(colors.surface).border(1.dp, colors.outlineVariant, card)) {
                TopRows(BotMark.WORKING, avatar, working.map { bot ->
                    TopRow(bot.id, bot.name, bot.activeWork?.takeIf(String::isNotBlank) ?: BotMark.WORKING.label) { openBot(bot.name) }
                })
            }
        }
    }

@Composable
private fun TopRows(mark: BotMark, avatar: (String) -> String?, rows: List<TopRow>) = Column(Modifier.padding(vertical = 4.dp)) {
    var all by rememberSaveable { mutableStateOf(false) }
    val type = MaterialTheme.typography
    for (row in if (all) rows else rows.take(ShownRows)) key(row.key) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = row.open)
                // Only the colour of the card says it otherwise.
                .semantics { if (mark == BotMark.WAITING) stateDescription = mark.label }
                .heightIn(min = 52.dp).padding(start = 8.dp, top = 4.dp, end = 12.dp, bottom = 4.dp),
            Arrangement.spacedBy(OrcaGap), Alignment.CenterVertically,
        ) {
            BotFace(row.bot, avatar(row.bot), 32.dp, row.bot)
            Text(row.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = if (mark == BotMark.WAITING) type.labelLarge else type.bodyMedium)
            if (mark == BotMark.WORKING) Box(Modifier.semantics { contentDescription = mark.label }) { WorkRing() }
        }
    }
    if (rows.size > ShownRows) Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { all = !all }.heightIn(min = 52.dp).padding(start = 52.dp, end = 12.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        Text(if (all) "たたむ" else "ほか ${rows.size - ShownRows}件", color = MaterialTheme.colorScheme.onSurfaceVariant, style = type.bodyMedium)
        OrcaIcon(R.drawable.ic_expanded, modifier = Modifier.size(18.dp).rotate(if (all) 180f else 0f))
    }
}
