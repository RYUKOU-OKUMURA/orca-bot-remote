package dev.okumura.orcaremote

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

internal data class BotSection(val folder: SidebarFolder?, val bots: List<Bot>)

/**
 * Bots in no folder first, in the server's order (below a folder they would read as its members),
 * then desktop folders in their order, each with its bots in the folder's order.
 * Only bots the server listed appear, each once; a folder left empty is dropped. Without readable folders the list is as before.
 */
internal fun folderSections(bots: List<Bot>, sidebar: Sidebar?): List<BotSection> {
    if (sidebar?.foldersAvailable != true) return if (bots.isEmpty()) emptyList() else listOf(BotSection(null, bots))
    val byId = bots.associateBy { it.id }
    val placed = mutableSetOf<String>()
    val sections = sidebar.folders.distinctBy { it.id }.mapNotNull { folder ->
        val members = folder.botIds.mapNotNull { byId[it] }.filter { placed.add(it.id) }
        if (members.isEmpty()) null else BotSection(folder, members)
    }
    val rest = bots.filter { it.id !in placed }
    return if (rest.isEmpty()) sections else listOf(BotSection(null, rest)) + sections
}

internal sealed interface HomeEntry {
    data class BotEntry(val bot: Bot) : HomeEntry
    data class GroupEntry(val group: GroupRef) : HomeEntry
}

internal data class HomeSection(val folder: SidebarFolder?, val entries: List<HomeEntry>)

/** [separateGroups] are listed under their own heading; with mixed folders every group is already in [sections]. */
internal data class HomeLayout(val sections: List<HomeSection>, val separateGroups: List<GroupRef>) {
    val bots get() = sections.flatMap { it.entries }.filterIsInstance<HomeEntry.BotEntry>().map { it.bot }

    /** Whether the section at [index] is outside the folders but would read as part of the one above it: all rows start at one edge. */
    fun lineBefore(index: Int) = sections[index].folder == null && sections.getOrNull(index - 1)?.folder != null
}

/**
 * With mixed folders, the desktop's own layout: folders in order, then everything outside them, each with bots and groups
 * interleaved as on the desktop. Listed items the server did not expose are skipped, each item appears once, and anything
 * the desktop placed nowhere joins the end of the loose items. Without them, the bot-only layout of [folderSections].
 */
internal fun homeLayout(bots: List<Bot>, sidebar: Sidebar?): HomeLayout {
    val groups = visibleGroups(sidebar)
    val folders = sidebar?.folders?.distinctBy { it.id }.orEmpty()
    val loose = sidebar?.looseItems
    if (sidebar?.foldersAvailable != true || loose == null || folders.any { it.items == null }) {
        return HomeLayout(folderSections(bots, sidebar).map { section ->
            HomeSection(section.folder, section.bots.map { HomeEntry.BotEntry(it) })
        }, groups)
    }
    val botById = bots.associateBy { it.id }
    val groupById = groups.associateBy { it.id }
    val placed = mutableSetOf<String>()
    fun entries(items: List<SidebarItem>) = items.mapNotNull { item ->
        val entry = when (item.kind) {
            "bot" -> botById[item.id]?.let { HomeEntry.BotEntry(it) }
            "group" -> groupById[item.id]?.let { HomeEntry.GroupEntry(it) }
            else -> null
        }
        entry?.takeIf { placed.add(item.kind + "/" + item.id) }
    }
    val sections = folders.mapNotNull { folder -> entries(folder.items!!).takeIf { it.isNotEmpty() }?.let { HomeSection(folder, it) } }
    val looseEntries = entries(loose)
    val rest = bots.filter { "bot/${it.id}" !in placed }.map { HomeEntry.BotEntry(it) } +
        groups.filter { "group/${it.id}" !in placed }.map { HomeEntry.GroupEntry(it) }
    val all = looseEntries + rest
    val top = sidebar.topLevel ?: return HomeLayout(if (all.isEmpty()) sections else sections + HomeSection(null, all), emptyList())
    // The owner's manual order: folders and loose items interleaved; anything it does not mention keeps the usual place after.
    fun key(entry: HomeEntry) = when (entry) {
        is HomeEntry.BotEntry -> "bot/" + entry.bot.id
        is HomeEntry.GroupEntry -> "group/" + entry.group.id
    }
    val folderById = sections.associateBy { it.folder!!.id }
    val looseByKey = all.associateBy(::key)
    val used = mutableSetOf<String>()
    val ordered = mutableListOf<HomeSection>()
    var run = mutableListOf<HomeEntry>()
    fun flush() {
        if (run.isNotEmpty()) ordered += HomeSection(null, run)
        run = mutableListOf()
    }
    for (item in top) {
        val section = if (item.kind == "folder") folderById[item.id] else null
        val entry = if (item.kind == "bot" || item.kind == "group") looseByKey[item.kind + "/" + item.id] else null
        if ((section == null && entry == null) || !used.add(item.kind + "/" + item.id)) continue
        if (section != null) {
            flush()
            ordered += section
        } else run += entry!!
    }
    sections.filter { "folder/${it.folder!!.id}" !in used }.forEach {
        flush()
        ordered += it
    }
    run += all.filter { key(it) !in used }
    flush()
    return HomeLayout(ordered, emptyList())
}

/** Groups to list on the home screen; none when the server could not read them. */
internal fun visibleGroups(sidebar: Sidebar?): List<GroupRef> =
    if (sidebar?.groupsAvailable == true) sidebar.groups.distinctBy { it.id } else emptyList()

/**
 * One group's screen state. The draft is addressed to [addressee], the revision and target the owner last saw or confirmed,
 * held as one; later reads never move it. A send that may have arrived is kept outside the screen (see [loadOperation])
 * under one id, so reopening the group still shows it and only an explicit retry sends the very same operation again.
 */
internal class GroupChat(
    private val connection: String,
    private val groupId: String,
    private val savedState: SavedStateHandle,
    private val loadOperation: () -> String?,
    /** False (or a throw) when the record may not have reached storage. */
    private val saveOperation: (String?) -> Boolean,
    private val fetch: suspend () -> GroupMessages,
    private val post: suspend (GroupOperation) -> Unit,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) : ViewModel() {
    private val loadMutex = Mutex()
    var data by mutableStateOf<GroupMessages?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var loadError by mutableStateOf<ApiError?>(null)
        private set

    var draft by mutableStateOf(savedState.get<String>("draft").orEmpty())
        private set
    var addressee by mutableStateOf(
        savedState.get<String>("addressee")?.let { runCatching { apiJson.decodeFromString<Addressee>(it) }.getOrNull() }
    )
        private set
    /** A send was refused as stale: a read that starts after it, then the owner's confirmation, must come first. */
    var conflicted by mutableStateOf(savedState.get<Boolean>("conflicted") == true)
        private set
    private var refreshedAfterConflict by mutableStateOf(false)
    private var loadsStarted = 0L
    private var conflictMark = 0L
    /** Reads that started after the last attempt ended; only those can show the operation did not arrive. */
    private var attemptMark = 0L
    private var checkedSinceAttempt by mutableStateOf(false)

    var operation by mutableStateOf(
        loadOperation()?.let { runCatching { apiJson.decodeFromString<GroupOperation>(it) }.getOrNull() }
            ?.takeIf { it.connection == connection && it.groupId == groupId }
    )
        private set
    var sending by mutableStateOf(false)
        private set
    var sendError by mutableStateOf<ApiError?>(null)
        private set
    /** Arrived, but not in the page on screen yet. */
    var sent by mutableStateOf(emptyList<GroupOperation>())
        private set

    val needsConfirm: Boolean get() = data.let { it != null && (it.addressee != addressee || conflicted) }
    val canConfirm: Boolean
        get() = needsConfirm && data?.target != null && !loading && (!conflicted || refreshedAfterConflict)
    val canSend: Boolean
        get() = data != null && addressee?.target != null && !needsConfirm && operation == null && !sending && draft.isNotBlank()
    /** Only to the very revision and target the operation was made for, as the latest read still shows them, and never once refused. */
    val canRetry: Boolean
        get() = operation.let { it != null && it.target != null && data?.addressee == it.addressee } &&
            !sending && sendError != ApiError.CONFLICT
    /** After a read that started once the last attempt ended, and never over a different text in the draft. */
    val canMarkAsNotSent: Boolean
        get() = operation.let { it != null && (draft.isBlank() || draft == it.text) } && !sending && checkedSinceAttempt

    fun edit(text: String) {
        draft = text
        savedState["draft"] = text
    }

    /** [quiet] is the screen's own repeated read: it does not hold up the confirmation, which checks what it approves by itself. */
    suspend fun load(afterCurrent: Boolean = false, quiet: Boolean = false) {
        if (afterCurrent) loadMutex.lock() else if (!loadMutex.tryLock()) return
        loading = !quiet
        try {
            val started = ++loadsStarted
            val arrived = sent
            val page = fetch()
            data = page
            // A read that began before a send may not know it yet.
            sent = sent.filter { op -> op !in arrived && page.messages.none { it.id == op.messageId } }
            loadError = null
            if (addressee == null) pin(page.addressee)
            if (conflicted && started > conflictMark) refreshedAfterConflict = true
            // The owner's own message id is the operation id: once it is in the history, it arrived.
            operation?.let { op ->
                if (sending) return@let
                if (page.messages.any { it.id == op.messageId }) settle(op)
                else if (started > attemptMark) checkedSinceAttempt = true
            }
        } catch (failure: ApiFailure) {
            loadError = failure.error
            // A page that breaks the contract (such as a missing revision) leaves nothing safe to address.
            if (failure.error == ApiError.RESPONSE) data = null
        } finally {
            loading = false
            loadMutex.unlock()
        }
    }

    /** Approves only [shown], the revision, name, members and replier that were on screen when the owner tapped. */
    fun confirm(shown: Addressee) {
        if (!canConfirm || data?.addressee != shown) return
        pin(shown)
        conflicted = false
        savedState["conflicted"] = false
        sendError = null
    }

    fun send() {
        if (!canSend) return
        if (!validGroupText(draft)) {
            sendError = ApiError.BAD_REQUEST
            return
        }
        val to = addressee!!
        val op = GroupOperation(connection, groupId, newId(), draft, to.revision, to.target)
        // Stored before the request leaves, so even a killed app knows the send may have arrived.
        // Unsaved means unsent: nothing goes out, the draft stays, and the next try is a new operation.
        if (!keep(op)) {
            runCatching { saveOperation(null) }
            sendError = ApiError.NOT_SAVED
            return
        }
        attempt(op, fresh = true)
    }

    /** The owner confirmed: the same id, text, revision and target go again; the server refuses a duplicate id. */
    fun retry() {
        val op = operation ?: return
        if (canRetry) attempt(op, fresh = false)
    }

    fun markAsSent() {
        operation?.let { if (!sending) settle(it) }
    }

    /**
     * The owner checked the conversation and it never arrived: the text goes back to the draft, nothing is sent,
     * and the draft is addressed to where the text was meant to go, so any change since needs confirming again.
     */
    fun markAsNotSent() {
        val op = operation ?: return
        if (!canMarkAsNotSent) return
        keep(null)
        edit(op.text)
        pin(op.addressee)
        sendError = null
    }

    private fun attempt(op: GroupOperation, fresh: Boolean) {
        sending = true
        sendError = null
        checkedSinceAttempt = false
        viewModelScope.launch {
            try {
                val failure = try {
                    post(op)
                    null
                } catch (failure: ApiFailure) {
                    failure
                }
                attemptMark = loadsStarted
                checkedSinceAttempt = false
                if (failure == null) {
                    settle(op)
                    // A read from before the send may have brought it already.
                    if (data?.messages.orEmpty().none { it.id == op.messageId }) sent = sent + op
                    // On its own: a read can take a minute, and the owner may go on writing.
                    viewModelScope.launch { load(afterCurrent = true) }
                    return@launch
                }
                sendError = failure.error
                // Only a first attempt that the server refused is known not to have arrived; an earlier try still might.
                if (fresh && failure.error != ApiError.UNKNOWN_RESULT) keep(null)
                // A refused retry may mean the first try arrived (its id is taken): read again so the history can settle it.
                if (!fresh && failure.error == ApiError.CONFLICT) viewModelScope.launch { load(afterCurrent = true) }
                if (fresh && failure.error == ApiError.CONFLICT) {
                    conflicted = true
                    savedState["conflicted"] = true
                    refreshedAfterConflict = false
                    conflictMark = loadsStarted
                    viewModelScope.launch { load(afterCurrent = true) }
                }
            } finally {
                sending = false
            }
        }
    }

    private fun settle(op: GroupOperation) {
        keep(null)
        if (draft == op.text) edit("")
        sendError = null
    }

    private fun keep(op: GroupOperation?): Boolean {
        val saved = try {
            saveOperation(op?.let { apiJson.encodeToString(it) })
        } catch (_: Exception) {
            false
        }
        // A clear that did not reach storage may bring the record back after reopening: the safe side.
        if (saved || op == null) operation = op
        return saved
    }

    private fun pin(to: Addressee) {
        addressee = to
        savedState["addressee"] = apiJson.encodeToString(to)
    }
}

private fun Context.groupOperations() = getSharedPreferences("groupOperations", Context.MODE_PRIVATE)

/** One group's latest messages and a box that sends only to this group. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GroupScreen(
    api: OrcaApi, meta: ChatMetaStore, groupId: String, name: String, back: () -> Unit, settings: () -> Unit, sheet: AnswerSheetModel,
) {
    val context = LocalContext.current.applicationContext
    val chat: GroupChat = viewModel(key = "group/$groupId") {
        val connection = api.connection.url.toString()
        val key = "$connection $groupId"
        val prefs = context.groupOperations()
        GroupChat(
            connection, groupId, createSavedStateHandle(),
            loadOperation = { prefs.getString(key, null) },
            saveOperation = { value -> prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit() },
            fetch = { api.groupMessages(groupId) },
            post = { api.sendGroupMessage(it) },
        )
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(chat, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { chat.load() } }
    LaunchedEffect(chat, lifecycle) { lifecycle.reread({ rereadEvery(chat.loadError) }, { chat.sending }) { chat.load(quiet = true) } }
    val retry = rememberRetry(chat.loadError) { chat.load(afterCurrent = true) }
    val listState = rememberLazyListState()
    val covered = remember { mutableIntStateOf(0) }
    val operation = chat.operation
    LaunchedEffect(operation, chat.sending) { if (operation != null && chat.sending) listState.requestScrollToItem(0) }
    var resend by remember { mutableStateOf(false) }
    if (resend) ResendDialog({ resend = false }) {
        resend = false
        chat.retry()
    }
    var range by remember { mutableStateOf<String?>(null) }
    range?.let { RangeSheet(it) { range = null } }
    val pickRange: (String) -> Unit = remember { { range = it } }
    var voiceNotice by remember { mutableStateOf<String?>(null) }
    // Leaving would cancel the request mid-flight and leave its delivery unknown.
    BackHandler(chat.sending) {}
    val data = chat.data
    // The newest name the server gave; the route's name only until the first read.
    val title = data?.target?.name?.takeIf { it.isNotBlank() } ?: name
    val messages = remember(data) { data?.messages.orEmpty().distinctBy { it.id }.asReversed() }
    LoadUnseenFaces(api, meta, messages.filter { it.role != "owner" }.map { it.author })
    val focus = LocalFocusManager.current
    Page(title, back = { if (!chat.sending) back() }) { modifier ->
        Column(modifier.imePadding()) {
            val body = Modifier.weight(1f).fillMaxWidth()
            val loadError = chat.loadError
            if (data == null) Box(body, Alignment.Center) {
                if (loadError == null) CircularProgressIndicator() else LoadError(loadError, retry.busy, settings, Modifier, retry.run)
            } else ChatList(
                listState, covered, messages.firstOrNull { it.role != "owner" }?.let { ReplyMark(it.id, it.text) },
                empty = messages.isEmpty() && operation == null && chat.sent.isEmpty(), body,
                end = { Spacer(Modifier.height(OrcaGap)) },
            ) {
                if (operation != null) item("operation") {
                    PendingBubble(PendingMessage(operation.text, emptyList()),
                        if (chat.sending) PendingState.SENDING else PendingState.UNCERTAIN, null)
                }
                items(chat.sent.asReversed()) {
                    PendingBubble(PendingMessage(it.text, emptyList()), PendingState.SENT, if (loadError != null) "会話の更新に失敗" else null)
                }
                itemsIndexed(messages, key = { _, message -> message.id }) { index, message ->
                    if (message.role == "owner") Spoken("あなた") { OwnerBubble(message.text) }
                    else {
                        val continues = messages.getOrNull(index + 1)?.let { it.role == message.role && it.author == message.author } == true
                        Column(Modifier.padding(top = if (continues) OrcaGap else MessageGap)) {
                            if (!continues) Speaker(message.author, meta.avatar(message.author))
                            Reply(message.text, pickRange)
                        }
                    }
                }
                if (data.hasEarlier) item("earlier") {
                    Text(
                        "これより前の発言は省略しています",
                        Modifier.fillMaxWidth().padding(top = OrcaGap),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val error = chat.sendError
            val stopped = operation != null && !chat.sending || chat.needsConfirm || data != null && data.target == null || error != null
            val slot = dockSlot(
                WindowInsets.isImeVisible, notice = voiceNotice, stopped = stopped, loadError = loadError.takeIf { data != null },
                answered = sheet.outbox.shown.takeUnless { sheet.open },
            )
            val act: (SlotAction) -> Unit = {
                when (it) {
                    SlotAction.SETTINGS -> settings()
                    SlotAction.CLOSE -> voiceNotice = null
                    else -> retry.run()
                }
            }
            ChatDock(
                slot, retry.busy, act, covered,
                answered = { OutboxLine(it, sheet, meta, settings, Modifier.docked()) },
                panel = if (!stopped) null else {
                    {
                        SlotPanel {
                            val lines = @Composable { if (slot is DockSlot.Notice) SlotLines(slot, retry.busy, act) }
                            // The way out comes first: here often only a new read, below the two buttons of the operation.
                            if (operation == null) lines()
                            when {
                                operation != null && !chat.sending -> {
                                    // Why the same operation cannot go again, if it cannot; then only the owner's reading of the conversation ends it.
                                    val stuck = when {
                                        error == ApiError.CONFLICT -> "同じ内容は送り直せませんでした。"
                                        operation.target == null -> "以前の送信は送信先の記録がないため送り直せません。"
                                        data?.target != null && data.addressee != operation.addressee -> "送信先が変わったため同じ内容は送り直せません。"
                                        else -> null
                                    }
                                    PanelText(when {
                                        stuck != null -> stuck + "会話に届いているかを確かめて選んでください。"
                                        error == null -> ApiError.UNKNOWN_RESULT.text
                                        else -> error.text
                                    })
                                    if (stuck != null && chat.draft.isNotBlank() && chat.draft != operation.text) Text(
                                        "入力欄に別の文章があるため、下書きには戻せません。",
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    PanelButtons {
                                        SlotButton("送信済みとして閉じる", click = chat::markAsSent)
                                        if (stuck != null) SlotButton("未着として下書きに戻す", chat.canMarkAsNotSent, chat::markAsNotSent)
                                        else SlotButton("同じ内容で再送", chat.canRetry) { resend = true }
                                    }
                                }
                                chat.needsConfirm -> {
                                    val shown = data?.addressee
                                    // The server answers 409 alike for a changed group and for a refused @mention or replier;
                                    // only a changed revision or target tells them apart, so an unchanged one points at the text.
                                    PanelText(if (shown != chat.addressee) "送信先のグループが変わりました。最新の会話を確認してから送ってください。"
                                        else "送れませんでした。@での宛先指定や返信の担当を見直すか、最新の会話を確認してください。")
                                    val target = shown?.target
                                    if (target != null) GroupTargetSummary(target, title) else PanelText(MissingTarget)
                                    // Captures the revision and target drawn above, so a read landing before the tap is never approved unseen.
                                    PanelButtons { SlotButton("この送信先で続ける", chat.canConfirm) { shown?.let(chat::confirm) } }
                                }
                                data != null && data.target == null -> PanelText(MissingTarget)
                                error != null -> PanelText(error.text)
                            }
                            if (error == ApiError.UNAUTHORIZED && loadError != error) PanelButtons { SlotButton("設定を開く", click = settings) }
                            if (operation != null) lines()
                        }
                    }
                },
            ) {
                // The draft lives in the chat; only the cursor lives here, at the end whenever something else changed the text.
                var field by remember { mutableStateOf(TextFieldValue()) }
                ChatInput(
                    field.takeIf { it.text == chat.draft } ?: TextFieldValue(chat.draft, TextRange(chat.draft.length)),
                    {
                        field = it
                        if (it.text != chat.draft) chat.edit(it.text)
                    },
                    "$title に送る",
                    locked = chat.sending, sending = chat.sending, canSend = chat.canSend,
                    send = {
                        focus.clearFocus()
                        chat.send()
                    },
                ) {
                    VoiceInput(!chat.sending, autoStart = false, icon = 24.dp, failed = { voiceNotice = it },
                        spoken = { if (!chat.sending) chat.edit(appendSpeech(chat.draft, it)) })
                }
            }
        }
    }
}

@Composable
private fun Speaker(name: String, avatar: String?) = Row(
    Modifier.padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    BotFace(name, avatar, 28.dp)
    Text(name, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
}

@Composable
private fun PanelText(text: String) = Text(text, Modifier.padding(top = OrcaGap, end = OrcaGap), style = MaterialTheme.typography.bodyMedium)

@Composable
private fun PanelButtons(buttons: @Composable () -> Unit) = FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { buttons() }

private const val MissingTarget = "送信先の情報を読み取れないため送れません。"

/** What a confirmation approves: the group's name, everyone in it and who replies, exactly as the server put them. */
@Composable
private fun GroupTargetSummary(target: GroupTarget, title: String) {
    SelectionContainer {
        Column(Modifier.padding(top = 8.dp, end = OrcaGap), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text("参加者：" + target.members.joinToString("、") { it.name }, style = MaterialTheme.typography.bodyMedium)
            Text("返信：" + target.replyTo, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
