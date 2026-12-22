package dev.okumura.orcaremote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Scaffold
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** A narrow screen with large text has no room for both the face and the name. */
internal fun roomForFace(widthDp: Int, fontScale: Float) = widthDp >= 360 || fontScale <= 1.15f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Page(
    title: String,
    back: (() -> Unit)? = null,
    action: @Composable () -> Unit = {},
    snackbar: SnackbarHostState? = null,
    container: Color = MaterialTheme.colorScheme.background,
    onTitleClick: (() -> Unit)? = null,
    face: (@Composable () -> Unit)? = null,
    content: @Composable (Modifier) -> Unit,
) {
    Scaffold(
        containerColor = container,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            Column {
                TopAppBar(
                    expandedHeight = 56.dp,
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = container),
                    title = {
                        Row(
                            if (onTitleClick == null) Modifier else Modifier.clip(MaterialTheme.shapes.small)
                                .clickable(onClickLabel = "チャット一覧を開く", onClick = onTitleClick).heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (face != null && roomForFace(LocalConfiguration.current.screenWidthDp, LocalDensity.current.fontScale)) {
                                Box(Modifier.padding(end = 10.dp)) { face() }
                            }
                            Text(title, Modifier.weight(1f, fill = false).semantics { heading() }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (onTitleClick != null) OrcaIcon(R.drawable.ic_expanded, modifier = Modifier.padding(start = 4.dp).size(20.dp))
                        }
                    },
                    navigationIcon = {
                        if (back != null) {
                            IconButton(onClick = back) { OrcaIcon(R.drawable.ic_back, "戻る") }
                        }
                    },
                    actions = { action() },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        },
        snackbarHost = { if (snackbar != null) SnackbarHost(snackbar) },
    ) { padding ->
        ProvideTextStyle(MaterialTheme.typography.bodyLarge) {
            content(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding))
        }
    }
}

@Composable
internal fun <T> screenModel(key: String? = null, fetch: suspend () -> T): ScreenModel<T> {
    val model: ScreenModel<T> = viewModel(key = key) { ScreenModel(fetch) }
    LaunchedEffect(model) {
        if (model.data == null && model.error == null) model.refresh()
    }
    return model
}

@Composable
internal fun <T> liveScreenModel(
    api: OrcaApi,
    updates: ScreenUpdates,
    key: String? = null,
    fetch: suspend () -> T,
): ScreenModel<T> {
    val model: ScreenModel<T> = viewModel(key = key) { ScreenModel(fetch) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model, lifecycle, api, updates) {
        lifecycle.collectLiveUpdates(api.connection, updates) { model.load(afterCurrent = true) }
    }
    return model
}

internal suspend fun Lifecycle.collectLiveUpdates(connection: Connection, updates: ScreenUpdates, refresh: suspend () -> Unit) {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        ForegroundUpdates.forScreen(connection, updates).conflate().collect { refresh() }
    }
}

/** The item screen's heading follows the item's state; before it loads it is the approval card's. */
internal fun itemStatusLabel(status: String?) = when (status) {
    "in_progress" -> "進行中"
    "waiting" -> "待機中"
    "planned" -> "予定"
    "done" -> "完了"
    "canceled" -> "中止"
    else -> "判断待ち"
}

internal fun canAnswerItem(status: String?, error: ApiError?) =
    status == "needs_you" && when (error) {
        null, ApiError.CONNECTION, ApiError.TIMEOUT, ApiError.ORCA, ApiError.RESPONSE -> true
        else -> false
    }

@Composable
internal fun <T> DataContent(
    modifier: Modifier,
    model: ScreenModel<T>,
    settings: () -> Unit,
    keepDataOnError: Boolean = false,
    content: @Composable (T) -> Unit,
) {
    val error = model.error
    val data = model.data
    Box(modifier) {
        when {
            error != null && (!keepDataOnError || data == null) -> {
                LoadError(model, error, settings, Modifier.align(Alignment.Center))
            }
            data != null && keepDataOnError -> Column {
                if (error != null) RefreshError(error, settings)
                Box(Modifier.weight(1f)) { content(data) }
            }
            data != null -> content(data)
            else -> CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
        if (error != null && model.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun RefreshError(error: ApiError, settings: () -> Unit) {
    Text(
        error.text,
        modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
    if (error == ApiError.UNAUTHORIZED) {
        OrcaTextButton(onClick = settings) { Text("設定を開く") }
    }
}

@Composable
private fun LoadError(
    model: ScreenModel<*>,
    error: ApiError,
    settings: () -> Unit,
    modifier: Modifier,
    retry: () -> Unit = { model.refresh() },
) = LoadError(error, model.loading, settings, modifier, withLocalNetworkPermission(onDenied = {}, onGranted = retry).takeIf { error == ApiError.CONNECTION } ?: retry)

/** A read the owner asked for: [busy] while it runs. */
internal class Retry(val busy: Boolean, val run: () -> Unit)

/** For a screen that also reads by itself: waits for such a read, so a tap is never lost to one. */
@Composable
internal fun rememberRetry(error: ApiError?, load: suspend () -> Unit): Retry {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val read: () -> Unit = {
        if (!busy) {
            busy = true
            scope.launch { try { load() } finally { busy = false } }
        }
    }
    val asking = withLocalNetworkPermission(onDenied = {}, onGranted = read)
    return Retry(busy, if (error == ApiError.CONNECTION) asking else read)
}

@Composable
internal fun LoadError(error: ApiError, loading: Boolean, settings: () -> Unit, modifier: Modifier, retry: () -> Unit) {
    Column(
        modifier.widthIn(max = 450.dp).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(error.text, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        when (error) {
            ApiError.UNAUTHORIZED -> OrcaButton(onClick = settings) { Text("設定を開く") }
            else -> OrcaButton(onClick = retry, enabled = !loading) { Text("再試行") }
        }
    }
}

/** The start screen: the main bot's conversation. Only a missing main bot makes [fallBack] show the bot list instead. */
@Composable
internal fun MainScreen(
    api: OrcaApi,
    meta: ChatMetaStore,
    destination: androidx.lifecycle.SavedStateHandle,
    isCurrent: Boolean,
    settings: () -> Unit,
    openBots: () -> Unit,
    openChats: () -> Unit,
    openItem: (String, Long) -> Unit,
    openItems: () -> Unit,
    fallBack: () -> Unit,
) {
    val chats = liveScreenModel(api, ScreenUpdates.CHATS, "main chats") { api.chats(MainBotName).also { meta.observeChats(MainBotName, it.chats) } }
    // The shown chat lives only here (the list screen writes its pick here too), so nothing can write it back and forth.
    val shown by destination.getStateFlow<String?>(MainChatKey, null).collectAsState()
    val found = chats.data?.let { explainChat(it.chats) }
    // Fixed once found, so a later list change never swaps the conversation under the user.
    LaunchedEffect(found?.id) { if (shown == null && found != null) destination[MainChatKey] = found.id }
    // Only a missing main bot leaves: any other failure keeps this screen with a retry, so the way back never disappears.
    LaunchedEffect(chats.error, isCurrent) {
        if (isCurrent && shown == null && chats.error == ApiError.NOT_FOUND) fallBack()
    }
    val id = shown
    var quotaOpen by rememberSaveable { mutableStateOf(false) }
    if (quotaOpen) QuotaSheet(api) { quotaOpen = false }
    val actions: @Composable () -> Unit = {
        QuotaButton { quotaOpen = true }
        IconButton(onClick = openBots) { OrcaIcon(R.drawable.ic_bots, "Bot一覧", Modifier.size(24.dp)) }
    }
    if (id == null) {
        Page(MainBotName, action = actions, onTitleClick = openChats, face = { BotFace(MainBotName, meta.avatar(MainBotName), 32.dp) }) { modifier ->
            val error = chats.error
            if (error != null) LoadError(chats, error, settings, modifier)
            else if (chats.data == null) Box(modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else Column(modifier) {
                ListRow(
                    title = "新しく頼む",
                    onClick = openChats,
                    modifier = Modifier.padding(OrcaRowListPadding),
                    leading = { OrcaIcon(R.drawable.ic_new, tint = MaterialTheme.colorScheme.primary) },
                )
            }
        }
        return
    }
    val scope = rememberCoroutineScope()
    // Per chat: the scroll position, the draft and the send target all belong to the chat shown.
    key(id) {
        ConversationScreen(
            api, meta, MainBotName, id, MainBotName, destination, back = null, settings, openItem, openItems,
            onTitleClick = openChats,
            actions = actions,
            // The chat is gone (or the list is newer): pick again; with none left the empty state offers a new one.
            historyNotFound = {
                scope.launch {
                    chats.load(afterCurrent = true)
                    when (val move = mainChatAfterMissing(id, if (chats.error == null) chats.data?.chats else null)) {
                        is MainChatMove.Switch -> destination[MainChatKey] = move.id
                        MainChatMove.Empty -> destination[MainChatKey] = null
                        MainChatMove.Stay -> Unit
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScreen(
    api: OrcaApi,
    meta: ChatMetaStore,
    showSuccess: Boolean,
    successShown: () -> Unit,
    refreshCounts: Boolean,
    countsRefreshStarted: () -> Unit,
    back: (() -> Unit)?,
    settings: () -> Unit,
    openBot: (String) -> Unit,
    openItems: () -> Unit,
    openSummary: () -> Unit,
    openTasks: () -> Unit,
    openChat: (String, String, String) -> Unit,
    openGroup: (GroupRef) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    // Optional: an old server or a failed read leaves the plain bot list, and a failed refresh keeps the last order.
    val sidebar = screenModel("sidebar") { api.sidebar() }
    // Only folders the owner opened or closed here; the rest follow the desktop's folded state.
    var folderOpen by rememberSaveable { mutableStateOf(emptyMap<String, Boolean>()) }
    var groupsOpen by rememberSaveable { mutableStateOf(true) }
    val bots = liveScreenModel(api, ScreenUpdates.BOTS, "bots") {
        val publish = QuickMemoWidgetProvider.startCountRead(context, api.connection)
        api.bots().bots.also { list ->
            meta.observeBots(list)
            publish(list.sumOf { it.needsYou })
        }
    }
    val summary = liveScreenModel(api, ScreenUpdates.SUMMARY, "summary") { api.summary() }
    val openTaskCount = liveScreenModel(api, ScreenUpdates.TASKS, "home tasks") { api.tasks().tasks.count { !it.done } }
    var expandedBot by rememberSaveable { mutableStateOf<String?>(null) }
    var inlineHistory by rememberSaveable(expandedBot) { mutableStateOf(false) }
    val inlineChats = expandedBot?.let { bot ->
        liveScreenModel(api, ScreenUpdates.CHATS, "inline chats: $bot") { api.chats(bot).also { meta.observeChats(bot, it.chats) } }
    }
    val refresh = {
        SecretaryBoardWidgetProvider.requestRefresh(context)
        bots.refresh()
        sidebar.refresh()
        summary.refresh()
        openTaskCount.refresh()
        inlineChats?.refresh()
        Unit
    }
    val snackbar = remember { SnackbarHostState() }
    val archive = archiveWithUndo(meta, snackbar)
    LaunchedEffect(refreshCounts) {
        if (refreshCounts) {
            bots.refresh(afterCurrent = true)
            countsRefreshStarted()
        }
    }
    LaunchedEffect(showSuccess) {
        if (showSuccess) {
            snackbar.showSnackbar("接続できました。設定を保存しました")
            successShown()
        }
    }
    Page(
        "Bots",
        back,
        action = { IconButton(onClick = settings) { OrcaIcon(R.drawable.ic_settings, "設定") } },
        snackbar = snackbar,
        container = MaterialTheme.colorScheme.surfaceContainer,
    ) { modifier ->
        val botError = bots.error
        if (botError != null && bots.data == null) {
            Box(modifier) {
                LoadError(bots, botError, settings, Modifier.align(Alignment.Center), retry = refresh)
                if (bots.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            return@Page
        }
        Column(modifier) {
            if (botError != null) RefreshError(botError, settings)
            PullToRefreshBox(
                isRefreshing = bots.loading || summary.loading,
                onRefresh = refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().semantics {
                        customActions = listOf(CustomAccessibilityAction("更新") {
                            refresh()
                            true
                        })
                    },
                    contentPadding = OrcaRowListPadding,
                ) {
                    val botList = bots.data
                    if (botList?.isEmpty() == true) item { Text("Bot が見つかりません", Modifier.padding(OrcaInset)) }
                    fun botRows(bot: Bot, indent: Dp) {
                        val expanded = expandedBot == bot.name
                        val chats = if (expanded) meta.split(bot.name, inlineChats?.data?.chats.orEmpty()) else null
                        item(key = "bot/${bot.id}") {
                            Box(Modifier.padding(start = indent)) {
                                BotRow(
                                    bot, unread = meta.unread(bot),
                                    expanded = expanded,
                                    open = { openBot(bot.name) },
                                    toggle = { expandedBot = if (expanded) null else bot.name },
                                )
                            }
                            if (expanded && inlineChats != null) {
                                when {
                                    inlineChats.error == ApiError.UNAUTHORIZED -> OrcaTextButton(
                                        onClick = settings,
                                        modifier = Modifier.padding(start = 48.dp),
                                    ) { Text("設定を開く") }
                                    inlineChats.error != null -> OrcaTextButton(
                                        onClick = { openBot(bot.name) },
                                        modifier = Modifier.padding(start = 48.dp),
                                    ) { Text("チャット一覧を開く") }
                                    inlineChats.data == null -> LinearProgressIndicator(
                                        Modifier.fillMaxWidth().padding(horizontal = 48.dp, vertical = 8.dp),
                                    )
                                    chats != null && chats.open.isEmpty() && chats.history.isEmpty() -> Text(
                                        "チャットはまだありません",
                                        Modifier.padding(start = 56.dp, top = 8.dp, bottom = 8.dp),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }
                        if (chats != null && inlineChats?.error == null) {
                            chatGroups(chats, inlineHistory, { inlineHistory = !inlineHistory }, "chat/${bot.id}/",
                                Modifier.padding(start = 40.dp)) { chat ->
                                ChatRow(chat, bot.name, meta, Modifier.padding(start = 40.dp), showPreview = false,
                                    archive = { archive(bot.name, listOf(chat), false) }) {
                                    openChat(bot.name, chat.id, chat.displayTitle)
                                }
                            }
                        }
                    }
                    fun groupRow(group: GroupRef, indent: Dp) = item(key = "group/${group.id}") {
                        ListRow(title = group.name, onClick = { openGroup(group) }, modifier = Modifier.padding(start = indent),
                            leading = { OrcaIcon(R.drawable.ic_chat) })
                    }
                    val layout = homeLayout(botList.orEmpty(), sidebar.data)
                    layout.sections.forEach { section ->
                        val folder = section.folder
                        val open = folder == null || folderOpen[folder.id] ?: !folder.folded
                        if (folder != null) item(key = "folder/${folder.id}") {
                            FoldHeader(folder.name, section.entries.size, open) { folderOpen = folderOpen + (folder.id to !open) }
                        }
                        // Folder members sit one step in, so loose items after the last folder do not read as its members.
                        val indent = if (folder == null) 0.dp else 16.dp
                        if (open) section.entries.forEach { entry ->
                            when (entry) {
                                is HomeEntry.BotEntry -> botRows(entry.bot, indent)
                                is HomeEntry.GroupEntry -> groupRow(entry.group, indent)
                            }
                        }
                    }
                    if (botList != null && layout.separateGroups.isNotEmpty()) {
                        item(key = "groups") {
                            FoldHeader("グループ", layout.separateGroups.size, groupsOpen) { groupsOpen = !groupsOpen }
                        }
                        if (groupsOpen) layout.separateGroups.forEach { groupRow(it, 0.dp) }
                    }
                    item {
                        HorizontalDivider(
                            Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                        ListRow(
                            title = summaryTitle(summary.data?.summary?.runAt),
                            onClick = openSummary,
                            leading = { OrcaIcon(R.drawable.ic_summary) },
                            subtitle = if (summary.error != null) "まとめを読めませんでした" else summary.data?.let { result ->
                                markdownPreview(result.summary?.content) ?: "まだありません"
                            },
                        )
                    }
                    item {
                        val count = botList?.sumOf { it.needsYou }
                        ListRow(
                            title = if (count == null) "判断待ち" else "判断待ち ${count}件",
                            onClick = openItems,
                            leading = {
                                OrcaIcon(
                                    R.drawable.ic_pending,
                                    tint = if ((count ?: 0) > 0) MaterialTheme.colorScheme.tertiary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                        )
                    }
                    item {
                        val count = openTaskCount.data
                        ListRow(
                            title = if (count == null || count == 0) "タスクリスト" else "タスクリスト ${count}件",
                            onClick = openTasks,
                            leading = { OrcaIcon(R.drawable.ic_task) },
                        )
                    }
                }
            }
        }
    }
}

internal val Chat.displayTitle: String
    get() = if (home) "Home Chat" else title?.takeIf { it.isNotBlank() } ?: "タイトルなし"

@Composable
internal fun ChatsScreen(
    api: OrcaApi,
    meta: ChatMetaStore,
    bot: String,
    back: () -> Unit,
    settings: () -> Unit,
    refreshChats: Boolean,
    chatsRefreshFinished: () -> Unit,
    openNewChat: () -> Unit,
    openChat: (Chat) -> Unit,
) {
    val model = liveScreenModel(api, ScreenUpdates.CHATS) { api.chats(bot).also { meta.observeChats(bot, it.chats) } }
    LaunchedEffect(refreshChats) {
        if (refreshChats) {
            model.load(afterCurrent = true)
            chatsRefreshFinished()
        }
    }
    val snackbar = remember { SnackbarHostState() }
    val archive = archiveWithUndo(meta, snackbar)
    var showArchived by rememberSaveable { mutableStateOf(false) }
    var showHistory by rememberSaveable { mutableStateOf(false) }
    Page(bot, back, action = {
        CleanupMenu(bot, model.data?.chats, meta) { archive(bot, it, true) }
        RefreshAction(model)
    }, snackbar = snackbar, container = MaterialTheme.colorScheme.surfaceContainer) { modifier ->
        Column(modifier) {
            ListRow(
                title = "新しく頼む",
                onClick = openNewChat,
                modifier = Modifier.padding(OrcaRowListPadding),
                leading = { OrcaIcon(R.drawable.ic_new, tint = MaterialTheme.colorScheme.primary) },
            )
            DataContent(Modifier.weight(1f).fillMaxWidth(), model, settings) { result ->
                val groups = meta.split(bot, result.chats)
                EntryList(empty = result.chats.isEmpty(), emptyText = "チャットはまだありません") {
                    chatGroups(groups, showHistory, { showHistory = !showHistory }) { chat ->
                        ChatRow(chat, bot, meta, archive = { archive(bot, listOf(chat), false) }) { openChat(chat) }
                    }
                    if (groups.archived.isNotEmpty()) item(key = "header:archived") {
                        FoldHeader("アーカイブ済み", groups.archived.size, showArchived) { showArchived = !showArchived }
                    }
                    if (showArchived) items(groups.archived, key = { it.id }) { chat ->
                        ChatRow(chat, bot, meta, restore = { meta.restore(bot, chat.id) }) { openChat(chat) }
                    }
                }
            }
        }
    }
}

/** PC tabs first; the other chats wait folded under 履歴. Phone-archived chats are left to the caller. */
internal fun LazyListScope.chatGroups(
    groups: ChatGroups, showHistory: Boolean, toggleHistory: () -> Unit, keyPrefix: String = "",
    headerModifier: Modifier = Modifier, row: @Composable (Chat) -> Unit,
) {
    items(groups.open, key = { keyPrefix + it.id }) { row(it) }
    if (groups.history.isNotEmpty()) item(key = keyPrefix + "header:history") {
        FoldHeader("履歴", groups.history.size, showHistory, headerModifier, toggle = toggleHistory)
    }
    if (showHistory) items(groups.history, key = { keyPrefix + it.id }) { row(it) }
}

/** Archives [chats] and offers to undo it from the snackbar. */
@Composable
private fun archiveWithUndo(meta: ChatMetaStore, snackbar: SnackbarHostState): (String, List<Chat>, Boolean) -> Unit {
    val scope = rememberCoroutineScope()
    return { bot, chats, bulk ->
        meta.archive(bot, chats)?.let { change ->
            snackbar.currentSnackbarData?.dismiss()
            scope.launch {
                val message = if (bulk) "${change.ids.size}件をアーカイブしました" else "アーカイブしました"
                if (snackbar.showSnackbar(message, "元に戻す", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) {
                    meta.undo(change)
                }
            }
        }
    }
}

@Composable
private fun CleanupMenu(bot: String, chats: List<Chat>?, meta: ChatMetaStore, archive: (List<Chat>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OrcaTextButton(onClick = { open = true }, enabled = chats != null) { Text("片付け") }
        if (chats != null) DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val now = System.currentTimeMillis()
            listOf("3日以上前" to now - 3 * DayMillis, "7日以上前" to now - 7 * DayMillis, "既読をすべて" to null).forEach { (label, before) ->
                val targets = meta.cleanupTargets(bot, chats, before)
                DropdownMenuItem(text = { Text("$label (${targets.size}件)") }, enabled = targets.isNotEmpty(), onClick = {
                    open = false
                    archive(targets)
                })
            }
        }
    }
}

@Composable
internal fun NewChatScreen(
    api: OrcaApi,
    sender: SendModel<String>,
    bot: String,
    back: () -> Unit,
    settings: () -> Unit,
    checkChats: () -> Unit,
) {
    BackHandler(sender.sending) {}
    Page("新しく頼む", back = { if (!sender.sending) back() }) { modifier ->
        DetailContent(modifier.imePadding()) {
            Text(bot, style = MaterialTheme.typography.titleMedium)
            val chat = requireNotNull(sender.chat)
            val enabled = !sender.sending && sender.result == null
            ModelPicker(api, bot, sender.savedState, enabled && !sender.deliveryUncertain) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AttachmentPicker(chat, enabled)
                    VoiceInput(sender, enabled)
                }
            }
            AttachmentPreview(chat, enabled)
            DraftField(sender, "Bot に頼みたいこと", Modifier.fillMaxWidth(), minLines = 5)
            SendButton(sender, Modifier.fillMaxWidth())
            SendStatus(
                sender, settings,
                badRequest = if (sender.savedState.modelChoice(bot) != ModelChoice()) ModelBadRequest
                else "本文や添付の形式・サイズを確認してください",
                unknown = "送れたか確認できませんでした。チャット一覧を更新して、新しいチャットができていないか確かめてください",
            )
            if (sender.deliveryUncertain) {
                OrcaOutlinedButton(
                    onClick = checkChats,
                    enabled = !sender.sending,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("チャット一覧で確かめる")
                }
            }
        }
    }
}

private data class ConversationSnapshot(val messages: Messages, val requestedAt: Long)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConversationScreen(
    api: OrcaApi,
    meta: ChatMetaStore,
    bot: String,
    chatId: String,
    title: String,
    destination: androidx.lifecycle.SavedStateHandle,
    back: (() -> Unit)?,
    settings: () -> Unit,
    openItem: (String, Long) -> Unit = { _, _ -> },
    openItems: () -> Unit = {},
    onTitleClick: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
    historyNotFound: () -> Unit = {},
) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val sender: SendModel<String> = viewModel(key = "send/$chatId") {
        val state = createSavedStateHandle()
        val chat = ChatDraft(state, AttachmentLimits.Conversation)
        SendModel(state, chat, showPendingMessage = true) { text ->
            chat.sendMessage(api, bot, chatId, text) { it.open(resolver) }
            meta.markRead(bot, chatId)
            ""
        }
    }
    val chat = requireNotNull(sender.chat)
    ApplySharedDraft(destination, sender)
    val model = liveScreenModel(api, ScreenUpdates.BOTS, "messages/$chatId") {
        val requestedAt = System.currentTimeMillis()
        ConversationSnapshot(sender.loadHistory { api.messages(bot, chatId) }, requestedAt)
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val snapshot = model.data
    LaunchedEffect(snapshot, lifecycle) {
        if (snapshot != null) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            meta.markRead(bot, chatId, snapshot.requestedAt)
        }
    }
    // Also after the history was shown once: the chat may have been deleted since.
    LaunchedEffect(model.error) { if (model.error == ApiError.NOT_FOUND) historyNotFound() }
    val messages = snapshot?.messages
    val every = rereadEvery(model.error, messages?.working == true)
    LaunchedEffect(lifecycle, model, every) {
        if (every != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(every)
                model.load()
            }
        }
    }
    val retry = rememberRetry(model.error) { model.load(afterCurrent = true) }
    val ready = messages != null
    val today = rememberToday()
    val strip = rememberStripModel(api, bot == MainBotName, ready)?.data
    val groups = remember(strip, today) { strip?.stripGroups(today).orEmpty() }
    LaunchedEffect(strip) { strip?.let { meta.observeFaces(it.bots) } }
    LoadUnseenFaces(api, meta, listOf(bot))

    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val commands: ScreenModel<ChatCommands> = viewModel(key = "commands/$chatId") { ScreenModel { api.commands(bot, chatId) } }
    LaunchedEffect(ready) { if (ready) commands.refresh() }
    val catalog = commands.data.takeIf { commands.error == null }
    val asksCommand = slashQuery(sender.draft) != null
    LaunchedEffect(asksCommand) { if (asksCommand && ready && catalog == null) commands.refresh() }
    var adding by rememberSaveable { mutableStateOf(false) }
    // The model or effort just tapped, shown as chosen until the server's own list says so.
    var picked by remember { mutableStateOf<Pair<String, String>?>(null) }
    // Switches without touching the draft, attachments or skills; the slash command path rewrites the draft.
    fun switch(name: String, value: String) {
        picked = name to value
        chat.notice = null
        scope.launch {
            try {
                // While the list reloads, its efforts may still belong to the previous model.
                snapshotFlow { commands.loading }.first { !it }
                val option = commands.data?.options.chipMenus().firstOrNull { it.first == name }?.second
                if (option == null || option.choices.none { it.value == value }) throw ApiFailure(ApiError.BAD_REQUEST)
                api.runCommand(bot, chatId, name, value)
            } catch (failure: ApiFailure) {
                picked = null
                chat.notice = (if (name == "model") "モデル" else "推論の強さ") + "を変更できませんでした: " + when (failure.error) {
                    ApiError.CONFLICT -> "このチャットは閉じています"
                    ApiError.BAD_REQUEST -> "選択肢を選び直してください"
                    ApiError.UNKNOWN_RESULT -> "変わったか確認できません。選択中の表示で確かめてください"
                    else -> failure.error.text
                }
            }
            // Also after a failure: the switch may have landed even when the reply was lost.
            commands.load(afterCurrent = true)
            picked = null
        }
    }
    val editable = !sender.sending && sender.result == null && !chat.reading
    val choose = rememberAttachmentChooser(chat, editable)
    if (adding) AddSheet(
        catalog?.options, picked, enabled = picked == null && editable && !sender.deliveryUncertain,
        error = chat.notice ?: "モデルと推論の強さを読み取れませんでした".takeIf { commands.error != null },
        choose.images, choose.files, ::switch,
    ) {
        adding = false
        chat.notice = null
    }

    var opened by remember { mutableStateOf<StripGroup?>(null) }
    opened?.let { group -> groups[group]?.let { StripSheet(group, it, openItem) { opened = null } } }
    var range by remember { mutableStateOf<String?>(null) }
    range?.let { RangeSheet(it) { range = null } }
    val fetchImage: ImageFetcher = remember(api, bot, chatId) { { id -> api.image(bot, chatId, id) } }
    var viewing by remember { mutableStateOf<ChatImageRef?>(null) }
    val openImage: (ChatImageRef) -> Unit = remember { { viewing = it } }
    val pickRange: (String) -> Unit = remember { { range = it } }
    viewing?.let { ImageViewer(it, fetchImage) { viewing = null } }

    val listState = rememberLazyListState()
    val pending = sender.pendingMessage
    val pendingStatus = pendingState(
        sender.sending, sender.error != null || sender.pendingAttachmentError != null,
        sender.deliveryUncertain,
    )
    // What the failed message's own bubble says; the line above the message box leaves that out.
    val reason = if (pending != null && pendingStatus == PendingState.FAILED) {
        sender.pendingAttachmentError ?: sender.error?.let(::conversationSendError)
    } else null
    LaunchedEffect(pending, sender.sending) {
        if (pending != null && sender.sending) listState.requestScrollToItem(0)
    }
    var news by remember { mutableStateOf<String?>(null) }
    val newsTime = readingTime(4_000)
    LaunchedEffect(news) {
        if (news != null) {
            delay(newsTime)
            news = null
        }
    }
    val result = sender.result
    LaunchedEffect(result) {
        if (result != null) {
            if (result.isNotEmpty()) {
                commands.refresh(afterCurrent = true)
                news = result
            }
            sender.resultShown()
            model.refresh(afterCurrent = true)
            listState.requestScrollToItem(0)
        }
    }
    BackHandler(sender.sending) {}
    val keyboard = WindowInsets.isImeVisible
    val rows = remember(messages) {
        messages?.entries.orEmpty().let { entryKeys(it).zip(it) }
            .filterNot { (_, entry) -> entry is Entry.Message && isSilentReply(entry.role, entry.text) }.asReversed()
    }
    Page(title, back?.let { { if (!sender.sending) it() } }, actions, onTitleClick = onTitleClick,
        face = { BotFace(bot, meta.avatar(bot), 32.dp, bot.takeIf { it != title }) }) { modifier ->
        Column(modifier.imePadding()) {
            val body = Modifier.weight(1f).fillMaxWidth()
            val error = model.error
            if (messages == null) Box(body, Alignment.Center) {
                if (error == null) CircularProgressIndicator() else LoadError(error, retry.busy, settings, Modifier, retry.run)
            } else ChatList(
                listState, rows.firstOrNull { (_, entry) -> entry is Entry.Message && entry.role == "assistant" }?.first,
                empty = messages.entries.isEmpty() && sender.sentMessages.isEmpty() && pending == null, body,
                end = {
                    if (messages.activeWorkers.isNotEmpty()) WorkingLine("作業中 · " + messages.activeWorkers.joinToString("、") { it.title })
                    else if (messages.working) WorkingLine("応答を作成中…")
                    if (keyboard || groups.nowGroups().isEmpty()) Spacer(Modifier.height(OrcaGap)) else NowLine(groups) { opened = it }
                },
            ) {
                if (pending != null) item("pending-message") { PendingBubble(pending, pendingStatus, reason) }
                items(sender.sentMessages.asReversed()) { message ->
                    PendingBubble(message, PendingState.SENT, if (error != null) "会話の更新に失敗" else null)
                }
                items(rows, key = { it.first }) { (_, entry) ->
                    when (entry) {
                        is Entry.Message -> MessageRow(entry, fetchImage, openImage, pickRange)
                        is Entry.Tool -> Row(
                            Modifier.fillMaxWidth().padding(start = OrcaGap, top = OrcaGap, end = OrcaGap),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OrcaIcon(R.drawable.ic_tool, modifier = Modifier.size(16.dp))
                            Text(
                                entry.name,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            val slot = dockSlot(
                keyboard,
                notice = chat.notice?.takeIf { !adding && it != reason },
                uncertain = sender.deliveryUncertain && !sender.sending,
                sendError = sender.error?.takeIf { reason == null || it == ApiError.UNAUTHORIZED },
                loadError = error.takeIf { ready },
                news = news,
                waiting = groups[StripGroup.WAITING],
            )
            ConversationInput(
                sender, catalog, ready, busy = picked != null, slot, retry.busy,
                act = {
                    when (it) {
                        is DockSlot.Waiting -> if (it.count == 1) openItem(it.first.bot, it.first.number) else openItems()
                        is DockSlot.Notice -> when (it.action) {
                            SlotAction.RETRY -> retry.run()
                            SlotAction.SETTINGS -> settings()
                            SlotAction.CLOSE -> if (chat.notice != null) chat.notice = null else sender.errorShown()
                            SlotAction.MARK_SENT -> sender.markAsSent()
                            null -> Unit
                        }
                    }
                },
                openAdd = {
                    focus.clearFocus()
                    chat.notice = null
                    commands.refresh()
                    adding = true
                },
            ) { cmd, confirmed ->
                sender.submit(sender.draft, confirmed) {
                    api.runCommand(bot, chatId, cmd.name, cmd.argument)
                    when (cmd.name) {
                        "clear" -> "会話をリセットしました"
                        "compact" -> "会話の圧縮をリクエストしました"
                        "model" -> "モデルを ${cmd.argument} に変更しました"
                        else -> "推論の強さを ${cmd.argument} に変更しました"
                    }
                }
            }
        }
    }
}

/** Reads the bots once when one of [names] was never seen; until then, and without an answer, its first letter stands in. */
@Composable
internal fun LoadUnseenFaces(api: OrcaApi, meta: ChatMetaStore, names: List<String>) {
    val unseen = names.any { meta.avatar(it) == null }
    LaunchedEffect(api, unseen) {
        if (unseen) try {
            meta.observeFaces(api.bots().bots)
        } catch (_: ApiFailure) {
        }
    }
}

@Composable
internal fun PendingBubble(message: PendingMessage, state: PendingState, reason: String?) = Spoken("あなた") {
    val status = when (state) {
        PendingState.SENDING -> "送信中…"
        PendingState.UNCERTAIN -> "送れたか確認できません"
        PendingState.FAILED -> "送れませんでした"
        PendingState.SENT -> "送信済み"
    }
    OwnerBubble(
        (listOf(message.text).filter { it.isNotEmpty() } + message.attachments).joinToString("\n"),
        listOfNotNull(status, reason).joinToString("\n"),
        failed = state == PendingState.UNCERTAIN || state == PendingState.FAILED,
    )
}

@Composable
private fun MessageRow(message: Entry.Message, fetchImage: ImageFetcher, openImage: (ChatImageRef) -> Unit, pickRange: (String) -> Unit) {
    val presentation = remember(message) { presentMessage(message.role, message.text, message.images.isNotEmpty(), message.typed) }
    val images: (@Composable () -> Unit)? = if (message.images.isEmpty()) null else ({ ChatImages(message.images, fetchImage, openImage) })
    when (presentation.kind) {
        MessageKind.MAIL, MessageKind.NOTE -> FoldedMessage(presentation)
        MessageKind.OWNER -> Spoken(presentation.heading) { OwnerBubble(presentation.body, images = images) }
        MessageKind.OTHER -> Spoken(presentation.heading) { Reply(presentation.body, pickRange, images) }
    }
}

/** Mail between bots and Orca's own notes: one line until tapped. */
@Composable
private fun FoldedMessage(presentation: MessagePresentation) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.padding(top = OrcaGap)) {
        // Closed: one ellipsized line. Open: the full subject, then the body.
        FoldHeader(if (open) presentation.heading else listOfNotNull(presentation.heading, presentation.subject).joinToString(" · "),
            null, open) { open = !open }
        if (open) {
            presentation.subject?.let { SelectionContainer { Text(it, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.titleSmall) } }
            MarkdownText(presentation.body)
        }
    }
}

internal fun conversationSendError(error: ApiError) = when (error) {
    ApiError.CONFLICT -> "このチャットは閉じているため送れません"
    ApiError.BAD_REQUEST -> "本文・コマンドの引数・スキル・添付を確認してください"
    else -> error.text
}

@Composable
internal fun ItemsScreen(
    api: OrcaApi,
    back: () -> Unit,
    settings: () -> Unit,
    refreshItems: Boolean,
    itemsRefreshStarted: () -> Unit,
    answered: Boolean,
    answerShown: () -> Unit,
    openChat: (String, String, String) -> Unit,
    openItem: (PendingItem) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val model = liveScreenModel(api, ScreenUpdates.ITEMS) {
        val publish = QuickMemoWidgetProvider.startCountRead(context, api.connection)
        api.items().also { publish(it.items.count { item -> item.status == "needs_you" }) }
    }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(refreshItems) {
        if (refreshItems) {
            model.refresh(afterCurrent = true)
            itemsRefreshStarted()
        }
    }
    LaunchedEffect(answered) {
        if (answered) {
            snackbar.showSnackbar("答えました")
            answerShown()
        }
    }
    Page("判断待ち", back, action = { RefreshAction(model) }, snackbar = snackbar) { modifier ->
        DataContent(modifier, model, settings) { result ->
            EntryList(empty = result.items.isEmpty(), emptyText = "判断待ちはありません") {
                items(result.items, key = { "${it.bot}/${it.number}" }) { item ->
                    Column {
                        ListRow(
                            title = item.title,
                            titleMaxLines = 2,
                            subtitle = item.bot,
                            caption = relativeTime(item.lastActivityAt),
                            leading = { OrcaIcon(R.drawable.ic_pending, tint = MaterialTheme.colorScheme.tertiary) },
                            onClick = { openItem(item) },
                        )
                        item.chatId?.let { chatId ->
                            OrcaTextButton(onClick = { openChat(item.bot, chatId, item.title) }) {
                                Text("このチャットを開く")
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val AnsweredQuestion = "questionId"

@Composable
internal fun ItemScreen(
    api: OrcaApi,
    bot: String,
    number: Long,
    back: () -> Unit,
    settings: () -> Unit,
    openChat: (String, String, String) -> Unit,
    refreshAfterAnswer: () -> Unit,
    isCurrent: Boolean,
    answered: () -> Unit,
) {
    val model = liveScreenModel(api, ScreenUpdates.ITEMS) { api.item(bot, number) }
    val sender: SendModel<Unit> = viewModel {
        val handle = createSavedStateHandle()
        SendModel(handle, onFailure = {
            if (it == ApiError.CONFLICT) {
                // The next answer is bound to the question the refreshed card shows.
                handle[AnsweredQuestion] = null
                refreshAfterAnswer()
                model.load(afterCurrent = true)
            }
        }) { api.answer(bot, number, it, handle.get<String>(AnsweredQuestion)) }
    }
    val result = sender.result
    LaunchedEffect(result) {
        if (result != null) refreshAfterAnswer()
    }
    LaunchedEffect(result, isCurrent) {
        if (result != null && isCurrent) answered()
    }
    var choice by rememberSaveable { mutableStateOf<String?>(null) }
    var choiceId by rememberSaveable { mutableStateOf<String?>(null) }
    val shownQuestion = model.data?.question?.eventId
    var reasonOpen by rememberSaveable { mutableStateOf(false) }
    var explaining by remember { mutableStateOf(false) }
    var explainError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val canAnswer = canAnswerItem(model.data?.status, model.error)
    val focus = LocalFocusManager.current
    if (canAnswer) choice?.let { label ->
        if (sender.deliveryUncertain) {
            ResendDialog({ choice = null }) {
                choice = null
                sender.savedState[AnsweredQuestion] = choiceId
                sender.submit(label, resendConfirmed = true)
            }
        } else {
            AlertDialog(
                onDismissRequest = { choice = null },
                textContentColor = MaterialTheme.colorScheme.onSurface,
                text = { Text("『${label}』と答えますか？", style = MaterialTheme.typography.bodyLarge) },
                confirmButton = {
                    OrcaTextButton(onClick = {
                        choice = null
                        sender.savedState[AnsweredQuestion] = choiceId
                        sender.submit(label)
                    }) { Text("はい") }
                },
                dismissButton = { OrcaTextButton(onClick = { choice = null }) { Text("キャンセル") } },
            )
        }
    }
    BackHandler(sender.sending) {}
    Page(itemStatusLabel(model.data?.status), back = { if (!sender.sending) back() }, action = { RefreshAction(model) }) { modifier ->
        DetailContent(modifier.imePadding()) {
            val item = model.data
            val error = model.error
            if (error != null) {
                LoadError(model, error, settings, Modifier.align(Alignment.CenterHorizontally))
            }
            if (model.loading || (item == null && error == null)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (item != null) {
                Text(bot, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelLarge)
                val question = item.question
                if (question == null) {
                    Text(item.title, style = MaterialTheme.typography.headlineSmall)
                    item.result?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                } else {
                    val enabled = canAnswer && !sender.sending && sender.result == null
                    val choose = { text: String ->
                        focus.clearFocus()
                        choiceId = question.eventId
                        choice = text
                    }
                    if (question.questions.isEmpty()) {
                        // Older servers send only the full text; show it whole with the labels.
                        MarkdownText(question.text)
                        if (canAnswer) Column(verticalArrangement = Arrangement.spacedBy(OrcaChoiceGap)) {
                            question.options.forEach { label ->
                                OrcaOutlinedButton({ choose(label) }, Modifier.fillMaxWidth(), enabled) { ChoiceLabel(label) }
                            }
                        }
                    }
                    val several = question.questions.size > 1
                    // Questions sit a section apart, so each prompt plainly owns the choices under it.
                    if (question.questions.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(OrcaSection)) {
                        question.questions.forEach { ask ->
                            // A question and its choices read as one block.
                            Column(verticalArrangement = Arrangement.spacedBy(OrcaChoiceGap)) {
                                if (ask.prompt.isNotBlank()) {
                                    Text(ask.prompt, Modifier.padding(bottom = 4.dp),
                                        style = if (several) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall)
                                }
                                if (canAnswer) ask.options.forEachIndexed { index, option ->
                                    val text = answerText(ask, option.label, several)
                                    if (index == ask.recommended) {
                                        OrcaButton({ choose(text) }, Modifier.fillMaxWidth(), enabled) { ChoiceLabel("${option.label}（おすすめ）") }
                                    } else {
                                        OrcaOutlinedButton({ choose(text) }, Modifier.fillMaxWidth(), enabled) { ChoiceLabel(option.label) }
                                    }
                                }
                            }
                        }
                    }
                    // The two ways to learn more share one line under the choices, the reason opening below it.
                    Row(horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        if (hasReasonContent(question)) {
                            FoldHeader("理由", null, reasonOpen, Modifier.weight(1f), inset = 0.dp) { reasonOpen = !reasonOpen }
                        }
                        OrcaTextButton(
                            onClick = {
                                explaining = true
                                explainError = null
                                scope.launch {
                                    val failure = try {
                                        // A confidential bot's item is explained in its own chat, never the main bot's.
                                        val own = bot in ConfidentialBots
                                        val target = if (own) bot else MainBotName
                                        val chatId = if (own) item.chatId else explainChat(api.chats(MainBotName).chats)?.id
                                        if (chatId == null) {
                                            "送り先のチャットがありません"
                                        } else {
                                            api.sendMessage(target, chatId, explainRequest(bot, number, item.title, question))
                                            openChat(target, chatId, if (own) item.title else "Home Chat")
                                            null
                                        }
                                    } catch (failure: ApiFailure) { failure.error.text }
                                    explaining = false
                                    explainError = failure
                                }
                            },
                            enabled = !explaining && !sender.sending,
                            flush = true,
                        ) { Text("よく分からん") }
                    }
                    if (hasReasonContent(question) && reasonOpen) {
                        question.reason?.let { MarkdownText(it) }
                        // Details stay with their own question: the same label can recur in several.
                        question.questions.filter { ask -> ask.options.any { it.detail != null } }.forEach { ask ->
                            if (ask.prompt.isNotBlank()) Text(ask.prompt, style = MaterialTheme.typography.titleSmall)
                            ask.options.filter { it.detail != null }.forEach { option ->
                                Text("${option.label}：${option.detail}", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    explainError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
            if (canAnswer || sender.draft.isNotEmpty()) {
                DraftField(sender, "自分の言葉で答える", Modifier.fillMaxWidth(), enabled = canAnswer)
                // A typed answer is tied to the question on screen when it is first sent; a resend keeps that tie.
                SendButton(sender, Modifier.fillMaxWidth(), enabled = canAnswer,
                    beforeSubmit = { sender.savedState[AnsweredQuestion] = shownQuestion })
            }
            SendStatus(
                sender, settings,
                conflict = "この項目はもう答え済みか、状態が変わりました",
                badRequest = "1〜8,000文字で入力してください（空白を含め、絵文字などはUTF-16コード単位で数えます）",
            )
            if (item != null) {
                item.chatId?.let { chatId ->
                    OrcaTextButton(
                        onClick = { openChat(item.bot, chatId, item.title) },
                        enabled = !sender.sending,
                        flush = true,
                    ) { Text("このチャットを開く") }
                }
            }
        }
    }
}

@Composable
internal fun SummaryScreen(
    api: OrcaApi,
    back: () -> Unit,
    settings: () -> Unit,
    openChat: (String, String, String) -> Unit,
) {
    val model = screenModel { api.summary() }
    Page(summaryTitle(model.data?.summary?.runAt), back, action = { RefreshAction(model) }) { modifier ->
        DataContent(modifier, model, settings) { result ->
            DetailContent {
                val summary = result.summary
                if (summary == null) {
                    Text("まだありません")
                } else {
                    Text(summary.bot, color = orcaAccentText, style = MaterialTheme.typography.labelLarge)
                    MarkdownText(summary.content)
                    summary.chatId?.let { chatId ->
                        OrcaButton(onClick = { openChat(summary.bot, chatId, summary.bot) }) {
                            Text("このチャットを開く")
                        }
                    }
                }
            }
        }
    }
}

private val OrcaChoiceGap = 8.dp

@Composable
private fun ChoiceLabel(text: String) = Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)

@Composable
internal fun DetailContent(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(OrcaInset),
        verticalArrangement = Arrangement.spacedBy(OrcaInset),
        content = content,
    )
}

@Composable
internal fun DraftField(
    sender: SendModel<*>,
    label: String,
    modifier: Modifier,
    minLines: Int = 1,
    enabled: Boolean = true,
) {
    OutlinedTextField(
        value = sender.draftField,
        onValueChange = sender::edit,
        label = { Text(label) },
        minLines = minLines,
        maxLines = 5,
        readOnly = !enabled || sender.sending || sender.result != null,
        modifier = modifier,
        textStyle = MaterialTheme.typography.bodyLarge,
        colors = draftColors(),
    )
}

@Composable
internal fun DraftField(value: String, onValueChange: (String) -> Unit, label: String, modifier: Modifier, readOnly: Boolean) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        maxLines = 5,
        readOnly = readOnly,
        modifier = modifier,
        textStyle = MaterialTheme.typography.bodyLarge,
        colors = draftColors(),
    )
}

@Composable
private fun draftColors() = OutlinedTextFieldDefaults.colors(
    focusedLabelColor = orcaAccentText,
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
)

@Composable
internal fun SendButton(
    sender: SendModel<*>, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: (() -> Unit)? = null,
    label: String = "送信", beforeSubmit: () -> Unit = {},
) {
    val focus = LocalFocusManager.current
    var resendText by remember { mutableStateOf<String?>(null) }
    if (enabled) resendText?.let { text ->
        ResendDialog({ resendText = null }) {
            resendText = null
            sender.submit(text, resendConfirmed = true)
        }
    }
    OrcaButton(
        onClick = {
            focus.clearFocus()
            if (onClick != null) onClick()
            else if (sender.deliveryUncertain) resendText = sender.draft else {
                beforeSubmit()
                sender.submit(sender.draft)
            }
        },
        enabled = enabled && !sender.sending && sender.result == null && sender.chat?.reading != true &&
            (sender.draft.isNotBlank() || !sender.chat?.attachments.isNullOrEmpty()),
        modifier = modifier,
    ) {
        if (sender.sending) {
            CircularProgressIndicator(
                Modifier.size(20.dp).semantics { stateDescription = "送信中" },
                strokeWidth = 2.dp,
            )
        } else {
            Text(label)
        }
    }
}

@Composable
internal fun ResendDialog(cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        text = { Text("前の送信が届いているかもしれません。もう一度送りますか？", style = MaterialTheme.typography.bodyLarge) },
        confirmButton = { OrcaTextButton(onClick = confirm) { Text("もう一度送る") } },
        dismissButton = { OrcaTextButton(onClick = cancel) { Text("やめる") } },
    )
}

@Composable
internal fun SendStatus(
    sender: SendModel<*>,
    settings: () -> Unit,
    conflict: String = ApiError.CONFLICT.text,
    badRequest: String = ApiError.BAD_REQUEST.text,
    unknown: String = ApiError.UNKNOWN_RESULT.text,
    showError: Boolean = true,
) {
    val error = sender.error
    if (error != null) {
        if (showError) Text(
            when (error) {
                ApiError.CONFLICT -> conflict
                ApiError.BAD_REQUEST -> badRequest
                else -> error.text
            },
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error,
        )
        if (error == ApiError.UNAUTHORIZED) OrcaTextButton(onClick = settings) { Text("設定を開く") }
    }
    if (sender.deliveryUncertain) {
        Text(
            unknown,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error,
        )
        OrcaTextButton(onClick = sender::markAsSent, enabled = !sender.sending) {
            Text("送信済みとして閉じる")
        }
    }
}

@Composable
private fun EntryList(
    empty: Boolean,
    emptyText: String,
    content: LazyListScope.() -> Unit,
) {
    if (empty) {
        Text(emptyText, Modifier.padding(OrcaInset))
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = OrcaRowListPadding,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            content = content,
        )
    }
}

@Composable
internal fun RefreshAction(model: ScreenModel<*>) {
    OrcaTextButton(onClick = { model.refresh() }, enabled = !model.loading) { Text("更新") }
}

@Composable
internal fun MessageBubble(
    presentation: MessagePresentation,
    status: String? = null,
    images: (@Composable () -> Unit)? = null,
) {
    val owner = presentation.kind == MessageKind.OWNER
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier.align(if (owner) Alignment.CenterEnd else Alignment.CenterStart)
                .fillMaxWidth(if (owner) 0.88f else 1f),
            shape = MaterialTheme.shapes.large,
            color = when (presentation.kind) {
                MessageKind.OWNER -> colors.surfaceContainer
                MessageKind.MAIL, MessageKind.NOTE -> colors.surface
                MessageKind.OTHER -> Color.Transparent
            },
            contentColor = colors.onSurface,
            border = if (presentation.kind != MessageKind.OTHER) BorderStroke(1.dp, colors.outlineVariant) else null,
        ) {
            Column(
                Modifier.padding(
                    horizontal = if (presentation.kind == MessageKind.OTHER) 0.dp else OrcaGap,
                    vertical = 8.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    presentation.heading,
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant,
                )
                presentation.subject?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.titleSmall) } }
                // An image-only message has no text left once its "[image]" lines are dropped.
                if (images == null || presentation.body.isNotBlank()) {
                    if (owner) SelectionContainer { Text(presentation.body) } else MarkdownText(presentation.body)
                }
                images?.invoke()
                status?.let {
                    Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}
