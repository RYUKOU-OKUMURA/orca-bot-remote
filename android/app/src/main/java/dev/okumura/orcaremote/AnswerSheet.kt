package dev.okumura.orcaremote

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.serialization.Serializable

/** One question of a waiting item, which is one page of the sheet. */
internal data class AnswerPage(val item: ItemRef, val question: Int = 0) {
    val key get() = "${item.bot}/${item.number}/$question"
}

/** What the owner chose and wrote for the questions of one item so far, by the question's place in it. */
@Serializable
internal data class Work(
    val item: ItemRef,
    val questionId: String?,
    val id: String = UUID.randomUUID().toString(),
    val chosen: Map<Int, String> = emptyMap(),
    val drafts: Map<Int, String> = emptyMap(),
    /** The app was stopped after this had been given as an answer. */
    val given: Boolean = false,
    /** It was begun for a question that has been replaced since, and the owner has not answered the new one yet. */
    val changed: Boolean = false,
)

/** An item's question as read for its page. [questionId] is the one that an answer given there names. */
internal data class Card(val detail: ItemDetail? = null, val error: ApiError? = null, val questionId: String? = null)

/** What the sheet gives way to. */
internal sealed interface SheetExit {
    data class Item(val item: ItemRef) : SheetExit
    data class Conversation(val bot: String, val chatId: String, val title: String) : SheetExit
}

/** The server as the sheet sees it. */
internal class AnswerSource(
    val connection: Connection,
    val items: suspend () -> List<PendingItem>,
    val item: suspend (ItemRef) -> ItemDetail,
    /** Asks for an explanation in plain words; where it will come, or null without a chat to ask in. */
    val explain: suspend (ItemDetail) -> SheetExit.Conversation?,
)

@Serializable
private data class SavedSheet(val server: String = "", val open: Boolean = false, val item: ItemRef? = null, val works: List<Work> = emptyList())

/** The same limit as the server's, which counts UTF-16 units. */
private const val MaxAnswer = 8_000

/**
 * The sheet that takes the owner through everything that waits for an answer, one question at a time. Which item is in front, what
 * was chosen and what was written outlive the app being stopped; an answer that is complete goes to the [outbox].
 */
internal class AnswerSheetModel(
    private val state: SavedStateHandle,
    val outbox: Outbox,
    private val now: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val saved = state.get<String>("sheet")?.let { apiJson.decodeFromString<SavedSheet>(it) } ?: SavedSheet()
    private var server = saved.server
    var open by mutableStateOf(saved.open)
        private set

    /** The page in front; null while nothing is known to wait. It stays until the sheet has moved on, even when it is done with. */
    var place by mutableStateOf(saved.item?.let { AnswerPage(it) })
        private set

    /** Where the sheet has to move by itself. */
    var target by mutableStateOf<AnswerPage?>(null)
        private set
    private var works by mutableStateOf(saved.works)

    /** Fixed while the sheet is open: what comes later goes last, and what is answered keeps its number. */
    private var order by mutableStateOf(emptyList<ItemRef>())
    private var listed by mutableStateOf<Map<ItemRef, PendingItem>?>(null)
    private var listedAt = 0L
    private var cards by mutableStateOf(emptyMap<ItemRef, Card>())
    var listError by mutableStateOf<ApiError?>(null)
        private set

    /** Opened by a link, or by something else that does not know whether its item still waits. */
    private var linked: ItemRef? = null

    /** What the owner has to know before they answer the page in front, or what stopped them. */
    var notice: String?
        get() = stopped ?: "質問が変わりました".takeIf { works.any { it.changed && it.item == (target ?: place)?.item } }
        set(value) { stopped = value }
    private var stopped by mutableStateOf<String?>(null)

    /** An answer that is ready to go, with the earlier try that may have arrived. */
    private var doubted by mutableStateOf<Pair<Answer, Outgoing>?>(null)

    /** The owner has to say whether it goes, unless the earlier one has turned out to have arrived. */
    val confirming get() = doubted?.takeIf { outbox.current(it.second) != null }?.first
    var explaining by mutableStateOf(false)
        private set
    var exit by mutableStateOf<SheetExit?>(null)
        private set
    private var source: AnswerSource? = null

    /** The reads of one opening. */
    private var reads: CoroutineScope? = null

    val loading get() = listed == null
    val total get() = order.size
    fun number(item: ItemRef) = order.indexOf(item) + 1
    fun card(item: ItemRef): Card? = cards[item]

    /** Why the page of [item] shows no question. One that only the list can name shows what became of the list. */
    fun failure(item: ItemRef) = cards[item]?.error ?: listError.takeIf { loading && item !in cards }
    fun title(item: ItemRef) = cards[item]?.detail?.title ?: listed?.get(item)?.title.orEmpty()
    fun chatId(item: ItemRef) = cards[item]?.detail?.chatId ?: listed?.get(item)?.chatId
    fun questions(item: ItemRef) = (cards[item]?.detail?.question?.questions?.size ?: 0).coerceAtLeast(1)
    fun chosen(page: AnswerPage) = works.firstOrNull { it.item == page.item }?.chosen?.get(page.question)
    fun draft(page: AnswerPage) = works.firstOrNull { it.item == page.item }?.drafts?.get(page.question).orEmpty()

    val pages: List<AnswerPage>
        get() {
            // Also while its item is read again, which may then ask less than before.
            val kept = listOfNotNull(place, target)
            return order.filter { item -> kept.any { it.item == item } || remains(item) }.flatMap { item ->
                val last = kept.filter { it.item == item }.maxOfOrNull { it.question } ?: 0
                List(maxOf(questions(item), last + 1)) { AnswerPage(item, it) }
            }
        }

    private fun remains(item: ItemRef): Boolean {
        val row = listed?.get(item)
        return (listed == null || row != null) &&
            !outbox.hides(item, row?.questionId ?: cards[item]?.questionId, listedAt)
    }

    /** Before anything is shown. Whatever the sheet holds belongs to one server. */
    fun use(source: AnswerSource) {
        this.source = source
        val key = source.connection.url.toString()
        if (server != key) {
            close()
            server = key
            works = emptyList()
            doubted = null
            save()
        } else if (open && reads == null) begin(place?.item, link = false)
    }

    /** Opens at [item], or at the first one that waits. [questionId] is what [item] asked where it was pressed, if that is known there. */
    fun open(item: ItemRef? = null, questionId: String? = null, link: Boolean = false) =
        // An answer on its way has left the list, whatever still points at its item.
        lead(item?.takeUnless { outbox.hides(it, questionId, now()) }, link)

    /** Opens at a [row] of the bot list, whose item may wait no more by now. */
    fun open(row: PendingItem) = open(ItemRef(row.bot, row.number), row.questionId, link = true)

    /** Leads to [item] itself, also while an earlier answer to it would still hide it. */
    private fun lead(item: ItemRef?, link: Boolean = false) {
        notice = null
        if (!open) begin(item, link)
        else if (item != null) {
            if (item !in order) order = order + item
            linked = item.takeIf { link && cards[it]?.detail == null }
            go(AnswerPage(item, firstOpen(item)))
        }
    }

    private fun begin(item: ItemRef?, link: Boolean) {
        listed = null
        listError = null
        cards = emptyMap()
        order = listOfNotNull(item)
        target = null
        linked = item.takeIf { link }
        place = item?.let { AnswerPage(it) }
        open = true
        reads = viewModelScope + SupervisorJob(viewModelScope.coroutineContext.job)
        save()
        readAhead()
    }

    fun close() {
        open = false
        reads?.cancel()
        reads = null
        save()
    }

    private fun leaveFor(next: SheetExit) {
        close()
        exit = next
    }

    fun openChat(item: ItemRef) {
        chatId(item)?.let { leaveFor(SheetExit.Conversation(item.bot, it, title(item))) }
    }

    fun exited() {
        exit = null
    }

    suspend fun load() {
        val began = now()
        val rows = try {
            source?.items?.invoke() ?: return
        } catch (failure: ApiFailure) {
            listError = failure.error
            return
        }
        if (!open || began < listedAt && listed != null) return
        val first = listed == null
        val items = rows.filter { it.status == "needs_you" }.associateBy { ItemRef(it.bot, it.number) }
        listError = null
        listedAt = began
        listed = items
        // The page in front stays, with its number, even when its item waits no more: the owner may be writing.
        order = if (first) (listOfNotNull(place?.item?.takeIf { it !in items }) + items.keys) else (order + items.keys).distinct()
        // Read again what failed, and what asks something else by now.
        cards = cards.filter { (item, card) ->
            val asked = items[item]?.questionId
            card.error == null && (asked == null || card.detail == null || card.questionId == asked)
        }
        works = works.filter { it.item in items || it.item == place?.item }
        val here = place?.item
        // What an older list of the app led to. Whether a linked item waits, only the item itself tells.
        if (first && here != null && here != linked && here !in items && cards[here]?.detail == null) {
            order = order - here
            place = null
        }
        if (place == null) place = order.firstOrNull(::remains)?.let { AnswerPage(it, firstOpen(it)) }
        save()
        readAhead()
    }

    /** For the owner's second try at [item], which must not depend on the list: that may go on failing. */
    suspend fun readAgain(item: ItemRef) {
        read(item)
        load()
    }

    /** Reads what the item in front asks, and the one after it. */
    private fun readAhead() {
        val here = (target ?: place)?.item
        val left = order.filter { it == here || remains(it) }
        left.drop(left.indexOf(here).coerceAtLeast(0)).take(2).filter { it !in cards }.forEach(::read)
    }

    private fun read(item: ItemRef) {
        val source = source ?: return
        cards = cards + (item to Card())
        reads?.launch {
            val card = try {
                // Where the server cannot read the question itself, the list still names it.
                source.item(item).let { Card(it, questionId = it.question?.eventId ?: listed?.get(item)?.questionId) }
            } catch (failure: ApiFailure) {
                Card(error = failure.error)
            }
            if (card.detail != null && card.detail.status != "needs_you" || card.error == ApiError.NOT_FOUND) return@launch gone(item)
            // Without its name, an answer could reach another question. The list may still name it, and has it read again then.
            if (card.detail != null && card.questionId == null && loading) {
                cards = cards - item
                return@launch
            }
            if (card.detail != null && linked == item) linked = null
            val changed = card.detail != null && fit(item, card.questionId)
            cards = cards + (item to card)
            val here = target ?: place
            // What was answered of it before the sheet was closed needs no second look. A new question begins with the first page.
            if (here?.item == item && (changed || here.question == 0 || here.question >= questions(item))) firstOpen(item).let {
                if (it != here.question) go(AnswerPage(item, it))
            }
        }
    }

    /** It turned out not to wait. */
    private fun gone(item: ItemRef) {
        if (linked == item) return leaveFor(SheetExit.Item(item))
        val next = after(item)
        listed = listed?.minus(item)
        order = order - item
        cards = cards - item
        if (target?.item == item) target = null
        if (place?.item == item) place = next?.let { AnswerPage(it, firstOpen(it)) }
        readAhead()
    }

    /**
     * What was chosen belongs to the question it was chosen for. The owner's words outlive it, unless they have arrived: they go
     * to the first question of the new ones. Whether any of that happened to what the owner had begun.
     */
    private fun fit(item: ItemRef, questionId: String?): Boolean {
        val work = works.firstOrNull { it.item == item } ?: return false
        val entry = outbox.from(work.id)
        if (work.questionId == questionId && entry?.state != OutState.DONE) return false
        // An item asks something else once it has its answer.
        val arrived = if (entry == null) work.given else entry.state == OutState.DONE
        val words = work.drafts.toSortedMap().values.filter { it.isNotBlank() }.joinToString("\n")
        val changed = !arrived && (words.isNotEmpty() || work.chosen.isNotEmpty() || work.changed)
        works = works - work
        if (changed) keep(Work(item, questionId, drafts = mapOf(0 to words), changed = true))
        save()
        return changed
    }

    private fun work(item: ItemRef) = works.firstOrNull { it.item == item } ?: Work(item, cards[item]?.questionId)

    private fun keep(work: Work) {
        works = works.filterNot { it.item == work.item } + work
        save()
    }

    private fun save() {
        val works = works.map { it.copy(given = it.given || outbox.from(it.id)?.given == true) }
        state["sheet"] = apiJson.encodeToString(SavedSheet(server, open, place?.item, works))
    }

    fun write(page: AnswerPage, text: String) =
        work(page.item).let { keep(it.copy(drafts = it.drafts + (page.question to text), given = false)) }

    private fun firstOpen(item: ItemRef): Int {
        val chosen = works.firstOrNull { it.item == item }?.chosen.orEmpty()
        return (0 until questions(item)).firstOrNull { it !in chosen } ?: 0
    }

    /**
     * Settles the question on [page], where the owner was [shown] it. The last one of its item completes the answer, which can be
     * taken back for [undoTime].
     */
    fun answer(page: AnswerPage, shown: Card, text: String, undoTime: Long) {
        val source = source ?: return
        // A second press while the page slides away must not answer again, nor one that was meant for a question just replaced.
        if (!open || target != null || page != place || shown != cards[page.item] || text.isBlank()) return
        val question = (shown.detail ?: return).question
        notice = null
        val asks = question?.questions.orEmpty()
        val work = work(page.item).copy(changed = false)
        val chosen = work.chosen + (page.question to text)
        val left = asks.indices.filter { it !in chosen }
        if (left.isNotEmpty()) {
            keep(work.copy(chosen = chosen))
            return go(AnswerPage(page.item, left.firstOrNull { it > page.question } ?: left.first()))
        }
        val whole = if (asks.size < 2) text else asks.withIndex().joinToString("\n") { (at, ask) -> answerText(ask, chosen.getValue(at), several = true) }
        if (whole.length > MaxAnswer) {
            notice = "1〜8,000文字で入力してください（空白を含め、絵文字などはUTF-16コード単位で数えます）"
            return
        }
        keep(work)
        val said = if (asks.size < 2) text else asks.indices.joinToString("、", transform = chosen::getValue)
        val answer = Answer(source.connection, page.item, shown.questionId, whole, said, work.id)
        val unknown = outbox.unknown(page.item)
        if (unknown != null) doubted = answer to unknown
        else {
            outbox.hold(answer, undoTime)
            save()
            moveOn(page.item)
        }
    }

    /** Sends [entry] again, at once or after the owner has confirmed that it may arrive twice. */
    fun retry(entry: Outgoing) {
        val now = outbox.current(entry) ?: return
        if (now.state == OutState.UNKNOWN) doubted = now.answer to now else resend(now.answer)
    }

    fun confirm(send: Boolean) {
        val (answer, earlier) = doubted ?: return
        doubted = null
        // The token may have been put right while the owner was asked.
        val connection = outbox.current(earlier)?.answer?.connection ?: return
        if (send) resend(answer.copy(connection = connection))
    }

    private fun resend(answer: Answer) {
        outbox.resend(answer)
        save()
        if (open && place?.item == answer.item) moveOn(answer.item)
    }

    /** Back to the question whose answer completed the item. */
    fun undo(entry: Outgoing) {
        outbox.undo(entry)?.let { lead(it.item) }
    }

    /** What its line says is behind the owner once they look at the item. */
    fun show(entry: Outgoing) {
        if (outbox.current(entry) == null) return
        outbox.drop(entry)
        outbox.noticeShown(entry)
        lead(entry.answer.item)
    }

    /** The one to look at once [item] is done with: what follows it, else the first that was passed over. */
    private fun after(item: ItemRef): ItemRef? {
        val left = order.filter { it != item && remains(it) }
        return left.firstOrNull { order.indexOf(it) > order.indexOf(item) } ?: left.firstOrNull()
    }

    private fun moveOn(from: ItemRef) {
        val next = after(from)
        when {
            next != null -> go(AnswerPage(next, firstOpen(next)))
            loading -> {
                order = order - from
                place = null
            }
            else -> close()
        }
    }

    private fun go(page: AnswerPage) {
        target = page.takeIf { it != place }
        save()
        readAhead()
    }

    /** The sheet has moved to [page], or the owner took hold of it on the way. */
    fun arrived(page: AnswerPage) {
        if (target != page) return
        place = page
        target = null
        save()
    }

    /** The owner moved the sheet. */
    fun moved(page: AnswerPage) {
        if (target != null || page == place) return
        place = page
        linked = null
        notice = null
        save()
        readAhead()
    }

    fun explain(item: ItemRef) {
        val detail = cards[item]?.detail ?: return
        val source = source ?: return
        if (explaining) return
        explaining = true
        notice = null
        viewModelScope.launch {
            try {
                val chat = source.explain(detail)
                if (chat == null) notice = "送り先のチャットがありません"
                // Closing the sheet meanwhile means the owner went on to something else.
                else if (open) leaveFor(chat)
            } catch (failure: ApiFailure) {
                notice = failure.error.text
            } finally {
                explaining = false
            }
        }
    }
}

/** With less than this between the status bar and the keyboard, a page gives up its head and the sheet its distance to the top. */
private val CrampedRoom = 400.dp

/** How long a page takes to its new height, in milliseconds. */
private const val PageGrowth = 300

/** [settings] is where a wrong token is put right. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AnswerSheet(sheet: AnswerSheetModel, api: OrcaApi, meta: ChatMetaStore, settings: () -> Unit) {
    sheet.confirming?.let { ResendDialog({ sheet.confirm(send = false) }) { sheet.confirm(send = true) } }
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Still there while it slides out.
    var present by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    LaunchedEffect(sheet.open) {
        if (sheet.open) {
            focus.clearFocus()
            if (present) state.show() else present = true
        } else if (present) try {
            state.hide()
        } finally {
            if (!sheet.open) present = false
        }
    }
    if (!present) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(sheet.open, lifecycle, api) {
        if (sheet.open) lifecycle.collectLiveUpdates(api.connection, ScreenUpdates.ITEMS) { sheet.load() }
    }
    val leave = {
        sheet.close()
        settings()
    }
    val colors = MaterialTheme.colorScheme
    SheetFrame(state, sheet::close, Modifier.statusBarsPadding(), Color.Transparent, handle = null, insets = { WindowInsets(0) }) {
        val density = LocalDensity.current
        val window = LocalWindowInfo.current
        val keyboard = WindowInsets.ime
        val status = WindowInsets.statusBars
        val cramped by remember(density, window, keyboard, status) {
            derivedStateOf {
                val taken = keyboard.getBottom(density)
                taken > 0 && window.containerSize.height - status.getTop(density) - taken < with(density) { CrampedRoom.roundToPx() }
            }
        }
        Layout(
            contents = listOf(
                { SlidingLine(sheet.outbox.shown) { OutboxLine(it, sheet, meta, leave, Modifier.docked(OrcaInset)) } },
                {
                    Column(
                        Modifier.fillMaxWidth().clip(SlotShape).background(colors.surface).drawBehind {
                            // Only along the top does it stay inside.
                            val line = 1.dp.toPx()
                            val round = SlotTuck.toPx()
                            drawRoundRect(colors.outlineVariant, Offset(-line, line / 2), Size(size.width + 2 * line, size.height + round), CornerRadius(round), Stroke(line))
                        }.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (!cramped) SheetHandle()
                        if (sheet.place == null) NoQuestion(sheet, leave)
                        else {
                            Questions(sheet, meta, cramped, leave, Modifier.weight(1f, fill = false))
                            OwnWords(sheet)
                        }
                    }
                },
            ),
        ) { (above, below), constraints ->
            val line = above.firstOrNull()?.measure(constraints.copy(minHeight = 0))
            val shown = ((line?.height ?: 0) - SlotTuck.roundToPx()).coerceAtLeast(0)
            val top = if (cramped) 0 else 24.dp.roundToPx()
            val panel = below.first().measure(constraints.copy(minHeight = 0, maxHeight = (constraints.maxHeight - top - shown).coerceAtLeast(0)))
            layout(panel.width, shown + panel.height) {
                line?.place(0, 0)
                panel.place(0, shown)
            }
        }
    }
}

@Composable
private fun NoQuestion(sheet: AnswerSheetModel, settings: () -> Unit) = Box(Modifier.fillMaxWidth().heightIn(min = 160.dp), Alignment.Center) {
    val error = sheet.listError
    val retry = rememberRetry(error) { sheet.load() }
    when {
        !sheet.loading -> Text("判断待ちはありません")
        error != null -> LoadError(error, retry.busy, settings, Modifier, retry.run)
        else -> CircularProgressIndicator()
    }
}

/** One page per question, as tall as the one in front and, between two of them, as far on the way from one height to the other. */
@Composable
private fun Questions(sheet: AnswerSheetModel, meta: ChatMetaStore, cramped: Boolean, settings: () -> Unit, modifier: Modifier) {
    val pages by rememberUpdatedState(sheet.pages)
    val pager = remember { PagerState(pages.indexOf(sheet.place).coerceAtLeast(0)) { pages.size } }
    val heights = remember { mutableStateMapOf<String, Int>() }
    val target = sheet.target
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect
        try {
            do {
                // Until it is laid out again, the pager still counts by the pages it had.
                snapshotFlow { pager.layoutInfo.visiblePagesInfo }.first { shown -> shown.isNotEmpty() && shown.all { pages.getOrNull(it.index)?.key == it.key } }
                pager.animateScrollToPage(pages.indexOf(target), animationSpec = tween(300))
                // The way was measured at its start: an item on it that turned out to ask more leaves the sheet short of the end.
            } while (target in pages && pages.getOrNull(pager.currentPage) != target)
        } finally {
            sheet.arrived(target)
        }
    }
    LaunchedEffect(pager) {
        snapshotFlow {
            if (sheet.target != null || pager.isScrollInProgress) null
            else pager.layoutInfo.visiblePagesInfo.minByOrNull { abs(it.offset) }?.key
        }.filterNotNull().collect { key -> pages.firstOrNull { it.key == key }?.let(sheet::moved) }
    }
    HorizontalPager(
        pager,
        modifier.layout { measurable, constraints ->
            val at = pager.currentPage + pager.currentPageOffsetFraction
            val left = floor(at).toInt()
            val near = pages.getOrNull(left)?.let { heights[it.key] }
            val far = pages.getOrNull(left + 1)?.takeIf { at > left }?.let { heights[it.key] }
            val height = if (near != null && far != null) lerp(near, far, at - left) else near ?: far
            val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = minOf(constraints.maxHeight, height ?: constraints.maxHeight)))
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        },
        verticalAlignment = Alignment.Top,
        key = { pages[it].key },
    ) { at ->
        pages.getOrNull(at)?.let { page -> QuestionPage(sheet, page, meta.avatar(page.item.bot), cramped, settings) { heights[page.key] = it } }
    }
}

@Composable
private fun QuestionPage(
    sheet: AnswerSheetModel, page: AnswerPage, avatar: String?, cramped: Boolean, settings: () -> Unit, measured: (Int) -> Unit,
) {
    val surface = MaterialTheme.colorScheme.surface
    val scroll = rememberScrollState()
    var questionTop by remember { mutableIntStateOf(0) }
    // Over the keyboard of a small screen the question is worth more than the name above it, as soon as the page can move that far.
    LaunchedEffect(cramped) {
        if (cramped) snapshotFlow { scroll.maxValue }.first {
            scroll.scrollTo(questionTop)
            scroll.value == questionTop
        }
    }
    val card = sheet.card(page.item)
    val error = sheet.failure(page.item)
    val retry = rememberRetry(error) { sheet.readAgain(page.item) }
    // None for a page that its item no longer has, until the sheet has left it.
    val detail = card?.detail?.takeIf { page.question < sheet.questions(page.item) }
    val asks = detail?.question?.questions?.getOrNull(page.question)?.prompt ?: sheet.title(page.item)
    Column(
        // Tells TalkBack what the sheet has moved on to.
        Modifier.semantics { paneTitle = "${page.item.bot}、$asks" }.fillMaxWidth().drawWithContent {
            drawContent()
            val below = scroll.maxValue - scroll.value
            val fade = 24.dp.toPx()
            if (below > 0) drawRect(
                Brush.verticalGradient(listOf(surface.copy(alpha = 0f), surface), size.height - fade, size.height),
                Offset(0f, size.height - fade), Size(size.width, fade), alpha = minOf(1f, below / fade),
            )
        }.verticalScroll(scroll).onSizeChanged { measured(it.height) }.animateContentSize(tween(PageGrowth)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PageHead(sheet, page, avatar)
        Column(Modifier.fillMaxWidth().onPlaced { questionTop = it.positionInParent().y.roundToInt() }, horizontalAlignment = Alignment.CenterHorizontally) {
            when {
                error != null -> LoadError(error, retry.busy, settings, Modifier, retry.run)
                detail == null -> CircularProgressIndicator(Modifier.padding(56.dp))
                else -> QuestionBody(sheet, page, card, detail)
            }
        }
    }
}

/** Who asks, about what, and how many of them wait. */
@Composable
private fun PageHead(sheet: AnswerSheetModel, page: AnswerPage, avatar: String?) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val chat = sheet.chatId(page.item) != null
    Row(
        // The button brings the rest of its own margin.
        Modifier.fillMaxWidth().padding(start = OrcaInset, end = if (chat) 4.dp else OrcaInset).heightIn(min = 56.dp),
        horizontalArrangement = Arrangement.spacedBy(OrcaGap), verticalAlignment = Alignment.CenterVertically,
    ) {
        BotFace(page.item.bot, avatar)
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(page.item.bot, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            Text(sheet.title(page.item), color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
        if (sheet.total > 1) Text(
            "${sheet.number(page.item)} / ${sheet.total}",
            Modifier.clearAndSetSemantics { contentDescription = "${sheet.total}件のうち${sheet.number(page.item)}件目" },
            color = quiet, style = MaterialTheme.typography.bodyMedium,
        )
        if (chat) IconButton({ sheet.openChat(page.item) }) {
            OrcaIcon(R.drawable.ic_chat, "このチャットを開く", Modifier.size(24.dp))
        }
    }
}

@Composable
private fun QuestionBody(sheet: AnswerSheetModel, page: AnswerPage, card: Card, detail: ItemDetail) {
    val colors = MaterialTheme.colorScheme
    val question = detail.question
    val asks = question?.questions.orEmpty()
    val ask = asks.getOrNull(page.question)
    val chosen = sheet.chosen(page)
    val answer = answering(sheet)
    if (asks.size > 1) Row(
        Modifier.fillMaxWidth().padding(start = OrcaInset, top = OrcaGap, end = OrcaInset)
            .semantics { contentDescription = "${asks.size}問のうち${page.question + 1}問目" },
        Arrangement.spacedBy(6.dp),
    ) {
        for (at in asks.indices) Box(
            Modifier.weight(1f).height(3.dp)
                .background(if (at == page.question || sheet.chosen(page.copy(question = at)) != null) colors.onSurface else colors.secondaryContainer, CircleShape),
        )
    }
    val words = Modifier.fillMaxWidth().padding(start = OrcaInset, top = OrcaInset, end = OrcaInset)
    // Older servers send only the full text, and none at all when the question cannot be read.
    if (asks.isEmpty() && question != null) MarkdownText(question.text, words)
    else (ask?.prompt ?: detail.title).takeIf { it.isNotBlank() }?.let {
        Text(it, words.semantics { heading() }, style = MaterialTheme.typography.titleLarge.copy(lineBreak = LineBreak.Heading))
    }
    val options = ask?.options?.map { it.label } ?: question?.options.orEmpty()
    if (options.isNotEmpty()) Column(
        Modifier.fillMaxWidth().padding(start = OrcaInset, top = 20.dp, end = OrcaInset), Arrangement.spacedBy(8.dp),
    ) {
        options.forEachIndexed { at, label ->
            Choice(label, recommended = at == ask?.recommended, chosen = label == chosen) { answer(page, card, label) }
        }
    }
    if (question == null) return Spacer(Modifier.height(OrcaInset))
    val reason = hasReasonContent(question, ask)
    var open by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val opened = remember { BringIntoViewRequester() }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = OrcaInset, vertical = 8.dp),
        Arrangement.SpaceBetween, Alignment.CenterVertically,
    ) {
        if (reason) Row(
            Modifier.clip(MaterialTheme.shapes.small).clickable(role = Role.Button) {
                open = !open
                // Once the page has grown, or it cannot move that far.
                if (open) scope.launch { delay(PageGrowth.toLong()); opened.bringIntoView() }
            }
                .semantics { stateDescription = if (open) "展開" else "折りたたみ" }.heightIn(min = 48.dp),
            Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
        ) {
            Text("理由", style = MaterialTheme.typography.labelLarge)
            OrcaIcon(R.drawable.ic_expanded, modifier = Modifier.size(20.dp).rotate(if (open) 180f else 0f), tint = colors.onSurface)
        } else Box(Modifier)
        OrcaTextButton({ sheet.explain(page.item) }, enabled = !sheet.explaining, flush = true) { Text("よく分からん") }
    }
    if (reason && open) CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
        val type = MaterialTheme.typography
        MaterialTheme(typography = type.copy(bodyLarge = type.bodyMedium)) {
            Column(
                Modifier.bringIntoViewRequester(opened).fillMaxWidth().padding(start = OrcaInset, end = OrcaInset, bottom = OrcaGap), Arrangement.spacedBy(8.dp),
            ) {
                question.reason?.let { MarkdownText(it) }
                (ask?.options ?: emptyList()).forEach { option ->
                    option.detail?.let { Text("${option.label}：$it", style = type.bodyMedium) }
                }
            }
        }
    }
}

@Composable
private fun Choice(label: String, recommended: Boolean, chosen: Boolean, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val (box, line, text) = when {
        chosen -> Triple(colors.secondaryContainer, colors.onSurface, colors.onSurface)
        recommended -> Triple(colors.primary, colors.primary, colors.onPrimary)
        else -> Triple(colors.surfaceContainerLow, colors.outline, colors.onSurface)
    }
    Surface(
        choose,
        Modifier.fillMaxWidth().semantics {
            role = Role.Button
            stateDescription = listOfNotNull("選択中".takeIf { chosen }, "おすすめ".takeIf { recommended }).joinToString("、")
        },
        shape = MaterialTheme.shapes.medium, color = box, contentColor = text, border = BorderStroke(1.dp, line),
    ) {
        Box(Modifier.heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 11.dp), Alignment.Center) {
            Text(label, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge.copy(
                lineBreak = LineBreak.Heading, fontWeight = if (chosen || recommended) FontWeight.SemiBold else null,
            ))
        }
    }
}

/** The box for the owner's own answer to the question in front, or to the one that is sliding in. */
@Composable
private fun OwnWords(sheet: AnswerSheetModel) {
    val page = sheet.target ?: sheet.place ?: return
    val answer = answering(sheet)
    val draft = sheet.draft(page)
    val card = sheet.card(page.item)
    val ready = sheet.target == null && card?.detail != null
    sheet.notice?.let {
        Text(it, Modifier.fillMaxWidth().padding(start = OrcaInset, end = OrcaInset, bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    // The text lives in the sheet; only the cursor lives here, at the end whenever something else changed the text.
    var field by remember { mutableStateOf(TextFieldValue()) }
    Box(Modifier.padding(start = OrcaInset, end = OrcaInset, bottom = 8.dp)) {
        ChatInput(
            field.takeIf { it.text == draft } ?: TextFieldValue(draft, TextRange(draft.length)),
            {
                field = it
                if (it.text != draft) sheet.write(page, it.text)
            },
            "自分の言葉で答える",
            locked = !ready, sending = false, canSend = ready && draft.isNotBlank(),
            send = { if (card != null) answer(page, card, draft) },
        ) {
            VoiceInput(ready, autoStart = false, icon = 24.dp, failed = { sheet.notice = it }, spoken = { text ->
                sheet.place?.let { sheet.write(it, appendSpeech(sheet.draft(it), text)) }
            })
        }
    }
}

/** Settles a question and puts the keyboard away, as what comes next begins with something to read. */
@Composable
private fun answering(sheet: AnswerSheetModel): (AnswerPage, Card, String) -> Unit {
    val focus = LocalFocusManager.current
    // To take the answer back, or longer for whoever needs more time to act.
    val undoTime = readingTime(5_000, controls = true)
    return { page, shown, text ->
        focus.clearFocus()
        sheet.answer(page, shown, text, undoTime)
    }
}

/** Where [OutboxLine] stands on top of a message box, or of the sheet. */
@Composable
internal fun Modifier.docked(start: Dp = 8.dp) = fillMaxWidth().clip(SlotShape).background(MaterialTheme.colorScheme.surfaceContainer)
    .padding(start = start, end = 4.dp, bottom = SlotTuck).heightIn(min = 48.dp)

/** Where [OutboxLine] stands on screens without a message box. */
@Composable
internal fun Modifier.afloat() = padding(start = OrcaInset, end = OrcaInset, bottom = 8.dp).fillMaxWidth()
    .clip(MaterialTheme.shapes.extraLarge).background(MaterialTheme.colorScheme.surfaceContainer)
    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.extraLarge)
    .padding(start = 12.dp, end = 4.dp).heightIn(min = 56.dp)

/** An answer that can still be taken back, or what came of it, with the one thing to do about it. */
@Composable
internal fun OutboxLine(entry: Outgoing, sheet: AnswerSheetModel, meta: ChatMetaStore, settings: () -> Unit, modifier: Modifier) {
    val item = entry.answer.item
    val held = entry.state == OutState.HELD
    val wrongToken = entry.error == ApiError.UNAUTHORIZED
    val noticeTime = readingTime(4_000)
    LaunchedEffect(entry.id, entry.notice) {
        if (entry.notice != null) {
            delay(noticeTime)
            sheet.outbox.noticeShown(entry)
        }
    }
    Row(modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(OrcaGap), Alignment.CenterVertically) {
        val open = Modifier.clickable(onClickLabel = "質問を開く") { sheet.show(entry) }
        Row(
            Modifier.weight(1f).clip(MaterialTheme.shapes.small).then(if (held || entry.state == OutState.DONE) Modifier else open)
                .heightIn(min = 48.dp).padding(vertical = 8.dp),
            Arrangement.spacedBy(OrcaGap), Alignment.CenterVertically,
        ) {
            BotFace(item.bot, meta.avatar(item.bot), 32.dp, item.bot)
            Text(
                when {
                    held -> entry.answer.said
                    entry.notice != null -> entry.notice
                    // Says what its button is for; what became of the answer shows once the token is right.
                    wrongToken -> ApiError.UNAUTHORIZED.text
                    entry.state == OutState.UNKNOWN -> "送れたか確認できません"
                    entry.error == ApiError.WRITE_UNAVAILABLE -> ApiError.WRITE_UNAVAILABLE.text
                    else -> "送れませんでした"
                },
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (held) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
            )
        }
        when {
            held -> UndoButton(entry) { sheet.undo(entry) }
            wrongToken -> SlotButton("設定を開く", click = settings)
            entry.pressing -> SlotButton("再試行") { sheet.retry(entry) }
        }
    }
}

/** The line under its name runs out with the time. */
@Composable
private fun UndoButton(entry: Outgoing, undo: () -> Unit) {
    val color = orcaAccentText
    var left by remember(entry.id) { mutableFloatStateOf(1f) }
    LaunchedEffect(entry.id) {
        if (currentCoroutineContext()[MotionDurationScale]?.scaleFactor == 0f) return@LaunchedEffect
        while (left > 0f) withFrameMillis {
            left = (1 - (System.currentTimeMillis() - entry.heldAt) / entry.undoTime.toFloat()).coerceIn(0f, 1f)
        }
    }
    OrcaTextButton(undo) {
        Text("取り消す", Modifier.drawBehind { drawRect(color, Offset(0f, size.height + 2.dp.toPx()), Size(size.width * left, 2.dp.toPx())) })
    }
}
