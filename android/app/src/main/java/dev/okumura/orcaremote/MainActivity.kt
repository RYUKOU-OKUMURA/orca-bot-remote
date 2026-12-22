package dev.okumura.orcaremote

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.navigation.NavDestination.Companion.hasRoute
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

class MainActivity : ComponentActivity() {
    private var incoming by mutableStateOf<ExternalOpen?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        incoming = if (savedInstanceState == null) {
            intent.externalOpen()
        } else {
            savedInstanceState.getString("externalOpen")?.let { apiJson.decodeFromString<ExternalOpen>(it) }
        }
        enableEdgeToEdge()
        setContent {
            OrcaTheme {
                RemoteApp(incoming) { incoming = null }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        incoming = intent.externalOpen()
    }

    override fun onStop() {
        super.onStop()
        outbox().appLeft(isChangingConfigurations)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        incoming?.let {
            outState.putString("externalOpen", apiJson.encodeToString(it))
        }
    }
}

internal fun Lifecycle.watchBoardRefresh(refresh: () -> Unit): () -> Unit {
    var resumed = false
    val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> {
                resumed = true
                refresh()
            }
            Lifecycle.Event.ON_PAUSE -> {
                resumed = false
                refresh()
            }
            else -> Unit
        }
    }
    addObserver(observer)
    return {
        removeObserver(observer)
        if (resumed) refresh()
    }
}

internal class ConnectionStore(application: Application) : AndroidViewModel(application) {
    private val preferences = application.connectionPreferences()
    var connection by mutableStateOf(preferences.savedConnection())
        private set
    var notificationsEnabled by mutableStateOf(preferences.getBoolean(NotificationsEnabled, true))
        private set

    var notificationPrefs by mutableStateOf(preferences.notificationPrefs())
        private set

    fun updateNotificationPrefs(value: NotificationPrefs) {
        viewModelScope.launch {
            notificationSettingsMutex.withLock {
                preferences.edit().putString("notificationDetails", apiJson.encodeToString(value)).apply()
                notificationPrefs = value
                updateNotificationSchedule()
            }
        }
    }

    init {
        createNotificationChannels(application)
        updateNotificationSchedule()
    }

    suspend fun save(verified: Connection) = notificationSettingsMutex.withLock {
        val connectionChanged = !verified.matches(connection)
        val editor = preferences.edit()
            .putString("url", verified.url.toString())
            .putString("token", verified.token)
        if (connectionChanged) {
            editor.putString(NotificationConnectionId, java.util.UUID.randomUUID().toString())
            getApplication<Application>().getSystemService(NotificationManager::class.java).cancelAll()
        }
        getApplication<Application>().outbox().use(verified)
        if (verified.url != connection?.url) {
            editor.remove("lastMemoBot")
            editor.remove(NotifiedItems)
        }
        editor.apply()
        if (connectionChanged) QuickMemoWidgetProvider.resetCount(getApplication())
        connection = verified
        updateNotificationSchedule()
    }

    fun setNotifications(enabled: Boolean) {
        viewModelScope.launch {
            notificationSettingsMutex.withLock {
                preferences.edit().putBoolean(NotificationsEnabled, enabled).apply()
                notificationsEnabled = enabled
                updateNotificationSchedule()
            }
        }
    }

    fun claimNotificationPrompt(): Boolean {
        if (preferences.getBoolean("notificationPermissionAsked", false)) return false
        preferences.edit().putBoolean("notificationPermissionAsked", true).apply()
        return true
    }

    private fun updateNotificationSchedule() {
        reconcileNotifications(getApplication())
    }
}

internal fun Context.connectionPreferences(): SharedPreferences = getSharedPreferences("connection", Context.MODE_PRIVATE)

internal fun SharedPreferences.savedConnection(): Connection? =
    Connection.parse(getString("url", "").orEmpty(), getString("token", "").orEmpty())

@Serializable private object SettingsRoute
@Serializable private data class MainRoute(val connectionVerified: Boolean = false)
@Serializable private data class HomeRoute(val connectionVerified: Boolean = false)
@Serializable private data class ChatsRoute(val bot: String, val shareId: String = "", val pick: Boolean = false)
@Serializable private data class NewChatRoute(val bot: String, val shareId: String = "", val pick: Boolean = false)
@Serializable private data class ConversationRoute(val bot: String, val chatId: String, val title: String)
@Serializable private data class GroupRoute(val id: String, val name: String)
@Serializable private data class ItemRoute(val bot: String, val number: Long)
@Serializable private object ShareRoute
@Serializable private object SummaryRoute
@Serializable private object TasksRoute

internal const val MainChatKey = "mainChatId"
private const val RefreshChats = "refreshChats"

@Composable
private fun newChatSender(entry: NavBackStackEntry, api: OrcaApi, bot: String, meta: ChatMetaStore): SendModel<String> {
    val resolver = LocalContext.current.applicationContext.contentResolver
    return viewModel(viewModelStoreOwner = entry) {
        val state = createSavedStateHandle()
        val chat = ChatDraft(state, AttachmentLimits.NewChat)
        SendModel(state, chat) {
            val choice = state.modelChoice(bot)
            api.startChat(bot, it, chat.inline { file -> file.open(resolver) }, choice.model, choice.effort, choice.agent)
                .also { id -> meta.markRead(bot, id) }
        }
    }
}

/** What the sheet of waiting items reads and asks for. */
private fun answerSource(context: Context, api: OrcaApi) = AnswerSource(
    api.connection,
    items = {
        val publish = QuickMemoWidgetProvider.startCountRead(context, api.connection)
        api.items().items.also { items -> publish(items.count { it.status == "needs_you" }) }
    },
    item = { api.item(it.bot, it.number) },
    explain = { item ->
        // A confidential bot's item is explained in its own chat, never the main bot's.
        val own = item.bot in ConfidentialBots
        val target = if (own) item.bot else MainBotName
        val question = item.question
        val chatId = if (own) item.chatId else explainChat(api.chats(MainBotName).chats)?.id
        if (chatId == null || question == null) null else {
            api.sendMessage(target, chatId, explainRequest(item.bot, item.number, item.title, question))
            // That chat may be the one behind the sheet.
            ForegroundUpdates.publish(api.connection, ChangeEvent(items = false, summary = false, bots = true, at = 0))
            SheetExit.Conversation(target, chatId, if (own) item.title else "Home Chat")
        }
    },
)

@Composable
private fun RemoteApp(
    incoming: ExternalOpen?,
    store: ConnectionStore = viewModel(),
    consumeIncoming: () -> Unit,
) {
    val nav = rememberNavController()
    val currentEntry by nav.currentBackStackEntryAsState()
    val settingsFirst = rememberSaveable { store.connection == null }
    val connection = store.connection
    val context = LocalContext.current.applicationContext
    val meta = remember(connection) { context.chatMetaStore(connection?.url?.toString().orEmpty()) }
    val api = remember(connection) { connection?.let { OrcaApi(it) } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, connection) {
        val stop = connection?.let { lifecycle.watchBoardRefresh { SecretaryBoardWidgetProvider.requestRefresh(context) } }
        onDispose { stop?.invoke() }
    }
    val openSettings = { nav.navigate(SettingsRoute) { launchSingleTop = true } }
    val back: () -> Unit = { nav.navigateUp() }
    val scope = rememberCoroutineScope()
    // Right after a cold start the main screen may not have chosen its chat yet: ask the server which one it will pick.
    suspend fun chatAction(bot: String, chatId: String): ChatOpenAction {
        fun main() = runCatching { nav.getBackStackEntry<MainRoute>() }.getOrNull()
        fun chosen() = main()?.savedStateHandle?.get<String>(MainChatKey)
        val mainChatId = if (main() != null && bot == MainBotName && api != null) {
            resolveMainChatId(::chosen) { api.chats(MainBotName).chats }
        } else chosen()
        return chatOpenAction(bot, chatId, mainChatId, main() != null)
    }
    // Returns once the chat is in front.
    suspend fun showConversation(bot: String, chatId: String, title: String) {
        when (chatAction(bot, chatId)) {
            ChatOpenAction.POP_TO_MAIN -> nav.popBackStack<MainRoute>(inclusive = false)
            ChatOpenAction.PUSH -> nav.navigate(ConversationRoute(bot, chatId, title)) { launchSingleTop = true }
        }
    }
    val openConversation = { bot: String, chatId: String, title: String ->
        scope.launch { showConversation(bot, chatId, title) }
        Unit
    }

    // The main screen shows whichever of the main bot's chats is picked in the chat list, so picking one goes back to it.
    val showInMain = { bot: String, pick: Boolean, chatId: String ->
        val main = runCatching { nav.getBackStackEntry<MainRoute>() }.getOrNull()
        val show = picksInMain(bot, pick, main != null)
        if (show) main?.savedStateHandle?.set(MainChatKey, chatId)
        show && nav.popBackStack<MainRoute>(inclusive = false)
    }

    if (api != null) RequestNotificationPermission(store)

    val sheet = viewModel { AnswerSheetModel(createSavedStateHandle(), context.outbox()) }
    // Before a link opens it, and before it shows again what it had when the app was stopped.
    DisposableEffect(api) {
        if (api != null) sheet.use(answerSource(context, api))
        onDispose { }
    }
    LaunchedEffect(sheet.exit) {
        when (val exit = sheet.exit) {
            null -> return@LaunchedEffect
            is SheetExit.Item -> {
                val route = ItemRoute(exit.item.bot, exit.item.number)
                if (runCatching { nav.getBackStackEntry(route) }.isSuccess) nav.popBackStack(route, inclusive = false) else nav.navigate(route)
            }
            // On top of the conversation the sheet was opened over, so that going back leads there.
            is SheetExit.Conversation -> if (chatAction(exit.bot, exit.chatId) == ChatOpenAction.POP_TO_MAIN) {
                nav.popBackStack<MainRoute>(inclusive = false)
            } else nav.navigate(ConversationRoute(exit.bot, exit.chatId, exit.title)) {
                launchSingleTop = runCatching { nav.currentBackStackEntry?.toRoute<ConversationRoute>()?.chatId }.getOrNull() == exit.chatId
            }
        }
        sheet.exited()
    }
    LaunchedEffect(lifecycle) {
        val unsure = { sheet.outbox.entries.any { it.state == OutState.UNKNOWN } }
        lifecycle.reread({ 5_000L.takeIf { unsure() } }) { sheet.outbox.verify() }
    }

    // Screens with a message box show it on top of that. The main one has a box only while it shows a chat.
    val mainChat = remember(currentEntry) {
        currentEntry?.takeIf { it.destination.hasRoute<MainRoute>() }?.savedStateHandle?.getStateFlow<String?>(MainChatKey, null)
    }?.collectAsState()
    val hasDock = currentEntry?.destination?.let { mainChat?.value != null || it.hasRoute<ConversationRoute>() || it.hasRoute<GroupRoute>() }
    val inSettings = currentEntry?.destination?.hasRoute<SettingsRoute>() == true
    var afloat by remember { mutableIntStateOf(0) }
    CompositionLocalProvider(LocalAfloat provides with(LocalDensity.current) { afloat.toDp() }) { NavHost(nav, if (settingsFirst) SettingsRoute else MainRoute()) {
        composable<SettingsRoute> {
            SettingsScreen(
                connection,
                if (nav.previousBackStackEntry != null) back else null,
                store.notificationsEnabled,
                store::setNotifications,
                store.notificationPrefs,
                store::updateNotificationPrefs,
            ) {
                store.save(it)
                nav.navigate(MainRoute(connectionVerified = true)) {
                    popUpTo(nav.graph.id)
                }
            }
        }
        composable<MainRoute> { entry ->
            LaunchedEffect(api) { if (api == null) openSettings() }
            if (api != null) MainScreen(
                api, meta, entry.savedStateHandle, currentEntry == entry, openSettings,
                openBots = { nav.navigate(HomeRoute()) { launchSingleTop = true } },
                openChats = { nav.navigate(ChatsRoute(MainBotName, pick = true)) { launchSingleTop = true } },
                sheet,
                openItem = { itemBot, number -> nav.navigate(ItemRoute(itemBot, number)) },
                // No readable main-bot chat: the bot list takes this entry's place and shows the saved-settings notice.
                // Only while this screen is on top: a late answer must not pop away what opened over it.
                fallBack = {
                    if (nav.currentBackStackEntry == entry) {
                        nav.navigate(HomeRoute(entry.toRoute<MainRoute>().connectionVerified)) {
                            popUpTo<MainRoute> { inclusive = true }
                        }
                    }
                },
            )
        }
        composable<HomeRoute> { entry ->
            val verified = entry.toRoute<HomeRoute>().connectionVerified
            var showSuccess by rememberSaveable { mutableStateOf(verified) }
            LaunchedEffect(api) { if (api == null) openSettings() }
            if (api != null) {
                HomeScreen(
                    api,
                    meta, showSuccess,
                    { showSuccess = false },
                    sheet,
                    if (nav.previousBackStackEntry != null) back else null,
                    openSettings,
                    { nav.navigate(ChatsRoute(it)) },
                    { nav.navigate(SummaryRoute) },
                    { nav.navigate(TasksRoute) },
                ) { nav.navigate(GroupRoute(it.id, it.name)) { launchSingleTop = true } }
            }
        }
        composable<QuickMemoRoute> { entry ->
            if (api != null) QuickMemoScreen(api, meta, entry.savedStateHandle, entry.toRoute<QuickMemoRoute>(), back, openSettings,
                { nav.navigate(TasksRoute) { launchSingleTop = true } }) { bot, chatId ->
                // The main bot's own conversation is the screen below: go back to it instead of stacking it again.
                scope.launch {
                    if (chatAction(bot, chatId) == ChatOpenAction.POP_TO_MAIN) {
                        nav.popBackStack<MainRoute>(inclusive = false)
                    } else nav.navigate(ConversationRoute(bot, chatId, bot)) { popUpTo<QuickMemoRoute> { inclusive = true } }
                }
            }
        }
        composable<ShareRoute> { entry ->
            if (api != null) ShareScreen(api, meta, back, openSettings) { bot, chat ->
                // On its way out the screen still takes a second tap.
                if (nav.currentBackStackEntry != entry) return@ShareScreen
                val draft = entry.savedStateHandle.get<String>(SharedDraftKey)
                nav.navigate(ChatsRoute(bot, entry.id)) { popUpTo<ShareRoute> { inclusive = true } }
                // At once, unless the server has to be asked first.
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    if (chat == null) nav.navigate(NewChatRoute(bot, entry.id)) else showConversation(bot, chat.id, chat.displayTitle)
                    nav.currentBackStackEntry?.savedStateHandle?.set(SharedDraftKey + chat?.id.orEmpty(), draft)
                }
            }
        }
        composable<ChatsRoute> { entry ->
            val (bot, shareId, pick) = entry.toRoute<ChatsRoute>()
            val refreshChats by entry.savedStateHandle.getStateFlow(RefreshChats, false).collectAsState()
            if (api != null) {
                ChatsScreen(
                    api, meta, bot, back, openSettings, refreshChats,
                    { entry.savedStateHandle[RefreshChats] = false },
                    { nav.navigate(NewChatRoute(bot, shareId, pick)) },
                    { if (!showInMain(bot, pick, it.id)) openConversation(bot, it.id, it.displayTitle) },
                )
            }
        }
        composable<NewChatRoute> { entry ->
            val (bot, shareId, pick) = entry.toRoute<NewChatRoute>()
            val chatsEntry = remember(entry) { nav.getBackStackEntry(ChatsRoute(bot, shareId, pick)) }
            if (api != null) {
                val sender = newChatSender(chatsEntry, api, bot, meta)
                ApplySharedDraft(entry.savedStateHandle, sender)
                NewChatScreen(
                    api, sender, bot, back, openSettings,
                    checkChats = {
                        chatsEntry.savedStateHandle[RefreshChats] = true
                        nav.popBackStack()
                    },
                )
            }
        }
        composable<ConversationRoute> { entry ->
            val (bot, chatId, title) = entry.toRoute<ConversationRoute>()
            if (api != null) ConversationScreen(
                api, meta, bot, chatId, title, entry.savedStateHandle, back, openSettings, sheet,
                { itemBot, number -> nav.navigate(ItemRoute(itemBot, number)) },
            )
        }
        composable<GroupRoute> { entry ->
            val (id, name) = entry.toRoute<GroupRoute>()
            if (api != null) GroupScreen(api, meta, id, name, back, openSettings, sheet)
        }
        composable<ItemRoute> { entry ->
            val (bot, number) = entry.toRoute<ItemRoute>()
            if (api != null) ItemScreen(api, bot, number, back, openSettings, openConversation) { sheet.open(ItemRef(bot, number), it, link = true) }
        }
        composable<SummaryRoute> {
            if (api != null) SummaryScreen(api, back, openSettings, openConversation)
        }
        composable<TasksRoute> { entry ->
            if (api != null) TasksScreen(api, back, openSettings) { bot, text ->
                // Same hand-off as sharing: the new-chat form starts with the task as an editable draft.
                nav.navigate(ChatsRoute(bot, entry.id))
                nav.navigate(NewChatRoute(bot, entry.id))
                nav.currentBackStackEntry?.savedStateHandle?.set(SharedDraftKey, apiJson.encodeToString(SharedDraft(text, emptyList())))
            }
        }
    } }
    Box(Modifier.fillMaxSize().safeDrawingPadding(), Alignment.BottomCenter) {
        Box(Modifier.onSizeChanged { afloat = it.height }) {
            // The settings are where a wrong token is put right already.
            val line = sheet.outbox.shown.takeIf { hasDock == false && !sheet.open && !(inSettings && it?.error == ApiError.UNAUTHORIZED) }
            SlidingLine(line) { OutboxLine(it, sheet, meta, openSettings, Modifier.afloat()) }
        }
    }
    if (api != null) {
        LoadUnseenFaces(api, meta, (sheet.pages.map { it.item } + sheet.outbox.entries.map { it.answer.item }).map { it.bot })
        AnswerSheet(sheet, api, meta, openSettings)
    }

    // Consume chat results even while a notification covers the form.
    val newChatEntry = remember(currentEntry) { runCatching { nav.getBackStackEntry<NewChatRoute>() }.getOrNull() }
    if (api != null && newChatEntry != null) {
        val (bot, shareId, pick) = newChatEntry.toRoute<NewChatRoute>()
        val chatsEntry = remember(newChatEntry) { nav.getBackStackEntry(ChatsRoute(bot, shareId, pick)) }
        val sender = newChatSender(chatsEntry, api, bot, meta)
        val result = sender.result
        LaunchedEffect(newChatEntry, result) {
            if (result != null) {
                sender.resultShown()
                chatsEntry.savedStateHandle[RefreshChats] = true
                if (nav.currentBackStackEntry == newChatEntry) {
                    if (showInMain(bot, pick, result)) return@LaunchedEffect
                    nav.navigate(ConversationRoute(bot, result, bot)) {
                        popUpTo<NewChatRoute> { inclusive = true }
                    }
                }
            }
        }
    }

    LaunchedEffect(incoming, api) {
        if (incoming == null) return@LaunchedEffect
        if (api == null) {
            if (incoming.link?.startsWith("$NotificationScheme:") == true) consumeIncoming()
            openSettings()
            return@LaunchedEffect
        }
        consumeIncoming()
        val uri = incoming.link?.let(Uri::parse)
        // What else was asked for would open behind the sheet.
        if (uri?.authority !in setOf("items", "item")) sheet.close()
        incoming.share?.let { draft ->
            nav.navigate(ShareRoute)
            nav.currentBackStackEntry?.savedStateHandle?.set(SharedDraftKey, apiJson.encodeToString(draft))
            return@LaunchedEffect
        }
        if (uri == null) return@LaunchedEffect
        quickMemoLink(uri.toString())?.let { route ->
            nav.navigate(route)
            return@LaunchedEffect
        }
        val screen = uri.authority
        val (bot, number) = uri.pathSegments.let {
            it.getOrNull(0).orEmpty() to it.getOrNull(1)?.toLongOrNull()
        }
        when (screen) {
            // Whatever is open, show the main bot. The stack is cleared to it; a missing one is recreated as the only entry.
            "home" -> when (homeLinkAction(
                nav.currentBackStackEntry?.destination?.hasRoute<MainRoute>() == true,
                runCatching { nav.getBackStackEntry<MainRoute>() }.isSuccess,
            )) {
                HomeLinkAction.STAY -> Unit
                HomeLinkAction.POP_TO_MAIN -> nav.popBackStack<MainRoute>(inclusive = false)
                HomeLinkAction.RESET -> nav.navigate(MainRoute()) { popUpTo(nav.graph.id) { inclusive = true } }
            }
            "summary" -> nav.navigate(SummaryRoute) { launchSingleTop = true }
            "items" -> sheet.open()
            "tasks" -> nav.navigate(TasksRoute) { launchSingleTop = true }
            "chats" -> if (bot.isNotBlank()) nav.navigate(ChatsRoute(bot)) { launchSingleTop = true }
            "chat" -> uri.pathSegments.getOrNull(1)?.takeIf { it.isNotBlank() && bot.isNotBlank() }?.let {
                openConversation(bot, it, bot)
            }
            "item" -> if (bot.isNotBlank() && number != null && number > 0) sheet.open(ItemRef(bot, number), link = true)
        }
    }
}

@Composable
private fun RequestNotificationPermission(store: ConnectionStore) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(store.notificationsEnabled) {
        if (store.notificationsEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            store.claimNotificationPrompt()
        ) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
