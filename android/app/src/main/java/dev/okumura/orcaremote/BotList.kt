package dev.okumura.orcaremote

import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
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
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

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

internal enum class BotMark(val label: String) { WAITING("判断待ち"), WORKING("作業中"), NEW("新しい返事") }

/** A row has room for one mark: the one that asks most of the owner. */
internal fun botMark(bot: Bot, waiting: Boolean, news: Boolean) = when {
    waiting -> BotMark.WAITING
    bot.working -> BotMark.WORKING
    news -> BotMark.NEW
    else -> null
}

/** The replies that the rows showed. The owner knows them once they leave the list: a dot stays while they look at it. */
internal class ShownReplies(private val meta: ChatMetaStore) : ViewModel() {
    private val shown = mutableMapOf<String, Int>()

    /**
     * A row without a reply, which one that could not be read looks like too, leaves what was known. So does that of a paused bot,
     * which says only that it is paused.
     */
    fun show(bots: List<Bot>) = bots.filterNot(Bot::paused).forEach { bot ->
        shown[bot.name] = bot.replyHash.takeIf { it != 0 } ?: shown[bot.name] ?: meta.seen(bot.name) ?: 0
    }

    /** [recreating]: only the activity goes, as when the phone is turned. */
    fun left(recreating: Boolean) {
        if (!recreating) meta.saw(shown)
    }
}

internal fun botKey(bot: Bot) = "bot/${bot.id}"

/** Those of [bots] whose row can be seen from top to bottom. */
internal fun LazyListLayoutInfo.wholeRows(bots: List<Bot>): List<Bot> {
    val whole = visibleItemsInfo.filter { it.offset >= viewportStartOffset && it.offset + it.size <= viewportEndOffset }.map { it.key }.toSet()
    return bots.filter { botKey(it) in whole }
}

/**
 * Has [meta] remember which replies of [bots] the owner saw in [rows], unless something is [covered] over them. What comes in while
 * the app or this screen is being left was not seen.
 */
@Composable
internal fun RememberReplies(meta: ChatMetaStore, rows: LazyListState, covered: () -> Boolean, bots: () -> List<Bot>) {
    val replies = viewModel { ShownReplies(meta) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(replies, rows, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { if (covered()) emptyList() else rows.layoutInfo.wholeRows(bots()) }.collectLatest {
                // Not the ones that only rush past.
                delay(100)
                // Nor those that a link leads away from as the app comes back: it does so after the first frame, which may be yet to come.
                repeat(2) { withFrameNanos {} }
                replies.show(it)
            }
        }
    }
    val activity = LocalActivity.current
    LifecycleStartEffect(replies) { onStopOrDispose { replies.left(activity?.isChangingConfigurations == true) } }
}

private class TopRow(val key: Any, val bot: String, val title: String, val open: () -> Unit)

/** How many rows of a card show before the owner asks for the rest. */
private const val ShownRows = 3

/**
 * What the list begins with: what waits for the owner's answer, and below it what [bots] work on. Neither before it is known
 * whether anything waits, as that would push the other one down. The list always has it, if only as thin as a line: it keeps the
 * row in front where it is, so what came in above that one, or grew from no height at all, would stay out of sight.
 */
@Composable
internal fun HomeTop(waiting: HomeWaiting?, bots: List<Bot>, avatar: (String) -> String?, openItem: (PendingItem) -> Unit, openBot: (String) -> Unit) =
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
                TopRow(ItemRef(item.bot, item.number), item.bot, item.title) { openItem(item) }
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
            if (mark == BotMark.WORKING) Mark(mark)
        }
    }
    if (rows.size > ShownRows) Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { all = !all }.heightIn(min = 52.dp).padding(start = 52.dp, end = 12.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        val label = if (all) "たたむ" else "ほか ${rows.size - ShownRows}件"
        // Read out, the same words of the other card would sound the same.
        Text(label, Modifier.semantics { contentDescription = "${mark.label}、$label" }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = type.bodyMedium)
        OrcaIcon(R.drawable.ic_expanded, modifier = Modifier.size(18.dp).rotate(if (all) 180f else 0f))
    }
}

@Composable
private fun Mark(mark: BotMark) = Box(Modifier.semantics { contentDescription = mark.label }) {
    val colors = MaterialTheme.colorScheme
    if (mark == BotMark.WORKING) WorkRing()
    else Box(Modifier.size(10.dp).background(if (mark == BotMark.WAITING) colors.tertiary else colors.primary, CircleShape))
}

@Composable
internal fun BotRow(bot: Bot, mark: BotMark?, open: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(role = Role.Button, onClick = open)
        .padding(horizontal = 8.dp, vertical = 10.dp),
    horizontalArrangement = Arrangement.spacedBy(OrcaGap),
) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val type = MaterialTheme.typography
    BotFace(bot.name, bot.avatar)
    Column(Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(bot.name, Modifier.weight(1f), style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(start = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                mark?.let { Mark(it) }
                relativeTime(bot.lastActivityAt, compact = true)?.let { Text(it, color = quiet, style = type.bodySmall) }
            }
        }
        (if (bot.paused) "停止中" else markdownPreview(bot.lastSaid) ?: bot.specialty)?.let {
            Text(it, color = quiet, maxLines = 2, overflow = TextOverflow.Ellipsis, style = type.bodyMedium)
        }
    }
}

@Composable
internal fun HomeLine() = HorizontalDivider(Modifier.padding(8.dp), color = MaterialTheme.colorScheme.outlineVariant)

/** A row of the list that is no bot's. */
@Composable
internal fun HomeRow(title: String, @DrawableRes icon: Int, subtitle: String? = null, open: () -> Unit) = ListRow(
    title, open, Modifier.padding(vertical = 2.dp), subtitle = subtitle, showChevron = false,
    leading = {
        Box(Modifier.size(44.dp).clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.surface), Alignment.Center) {
            OrcaIcon(icon, modifier = Modifier.size(24.dp))
        }
    },
)
