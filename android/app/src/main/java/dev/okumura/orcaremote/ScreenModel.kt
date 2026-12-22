package dev.okumura.orcaremote

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable

internal class ScreenModel<T>(private val fetch: suspend () -> T) : ViewModel() {
    private val loadMutex = Mutex()
    var data by mutableStateOf<T?>(null)
        private set

    /** When the read that brought [data] began. A state of its own: a later read may bring the same again. */
    var askedAt by mutableLongStateOf(0)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<ApiError?>(null)
        private set

    // Bumped by every local change so a list read that started earlier is fetched again instead of undoing it.
    private var revision = 0L

    fun update(transform: (T) -> T) {
        revision++
        data = data?.let(transform)
    }

    fun refresh(afterCurrent: Boolean = false) {
        viewModelScope.launch { load(afterCurrent) }
    }

    suspend fun load(afterCurrent: Boolean = false) {
        if (afterCurrent) loadMutex.lock() else if (!loadMutex.tryLock()) return
        loading = true
        try {
            while (true) {
                val started = revision
                val asked = System.currentTimeMillis()
                val fetched = fetch()
                if (revision == started) {
                    askedAt = asked
                    data = fetched
                    error = null
                    break
                }
            }
        } catch (failure: ApiFailure) {
            error = failure.error
        } finally {
            loading = false
            loadMutex.unlock()
        }
    }
}

@Serializable
internal data class PendingMessage(val text: String, val attachments: List<String>)

internal enum class PendingState { SENDING, FAILED, UNCERTAIN, SENT }

internal fun pendingState(sending: Boolean, error: Boolean, deliveryUncertain: Boolean): PendingState = when {
    sending -> PendingState.SENDING
    deliveryUncertain -> PendingState.UNCERTAIN
    error -> PendingState.FAILED
    else -> PendingState.SENT
}

internal class SendModel<T>(
    val savedState: SavedStateHandle,
    val chat: ChatDraft? = null,
    private val showPendingMessage: Boolean = false,
    private val send: suspend (String) -> T,
) : ViewModel() {
    var draftField by mutableStateOf(savedState.get<String>("draft").orEmpty().let { TextFieldValue(it, TextRange(it.length)) })
        private set
    var draft: String
        get() = draftField.text
        set(value) { edit(TextFieldValue(value, TextRange(value.length))) }

    fun edit(value: TextFieldValue) {
        if (draftField.text != value.text) savedState["draft"] = value.text
        draftField = value
    }

    var sending by mutableStateOf(false)
        private set
    var error by mutableStateOf<ApiError?>(null)
        private set
    var result by mutableStateOf<T?>(null)
        private set
    var deliveryUncertain by mutableStateOf(savedState.get<Boolean>("deliveryUncertain") == true)
        private set

    var pendingMessage by mutableStateOf(
        savedState.get<String>("pendingMessage")?.takeIf { showPendingMessage && deliveryUncertain }
            ?.let { apiJson.decodeFromString<PendingMessage>(it) }
    )
        private set
    var sentMessages by mutableStateOf(emptyList<PendingMessage>())
        private set
    var pendingAttachmentError by mutableStateOf<String?>(null)
        private set

    val lastCommand: String? get() = savedState["lastCommand"]

    fun canStartCommand(): Boolean {
        if (!deliveryUncertain || lastCommand != null) return true
        chat?.notice = "前の送信を確認するまで、コマンドは使えません"
        return false
    }

    fun submit(
        text: String,
        resendConfirmed: Boolean = false,
        showPending: Boolean = true,
        command: (suspend (String) -> T)? = null,
    ) {
        if (sending || result != null || chat?.reading == true || (text.isBlank() && chat?.attachments.isNullOrEmpty())) return
        if (command != null && !canStartCommand()) return
        if (!canSubmit(deliveryUncertain, resendConfirmed)) return
        savedState["lastCommand"] = text.takeIf { command != null }
        val previousPending = pendingMessage
        pendingMessage = if (showPendingMessage && showPending && command == null) {
            PendingMessage(text, chat?.attachments.orEmpty().map { it.name })
        } else null
        savePendingMessage()
        pendingAttachmentError = null
        sending = true
        chat?.notice = null
        error = null
        // A restored screen cannot know whether an interrupted POST reached the server.
        savedState["deliveryUncertain"] = true
        viewModelScope.launch {
            try {
                result = (command ?: send)(text)
                pendingMessage?.let { sentMessages = sentMessages + it }
                pendingMessage = null
                clearDraft()
            } catch (failure: AttachmentProblem) {
                chat?.notice = failure.message
                if (pendingMessage != null) pendingAttachmentError = failure.message
                if (deliveryUncertain) restorePendingMessage(previousPending)
                savedState["deliveryUncertain"] = deliveryUncertain
            } catch (failure: ApiFailure) {
                if (failure.error == ApiError.UNKNOWN_RESULT) {
                    deliveryUncertain = true
                } else {
                    if (deliveryUncertain) restorePendingMessage(previousPending)
                    error = failure.error
                }
                savedState["deliveryUncertain"] = deliveryUncertain
            } finally {
                sending = false
            }
        }
    }

    private fun savePendingMessage() {
        savedState["pendingMessage"] = pendingMessage?.let { apiJson.encodeToString(it) }
    }

    private fun restorePendingMessage(previous: PendingMessage?) {
        pendingMessage = previous
        savePendingMessage()
    }

    fun markAsSent() {
        if (!sending && deliveryUncertain) {
            pendingMessage = null
            clearDraft()
        }
    }

    private fun clearDraft() {
        if (lastCommand == null) chat?.clear()
        savedState.remove<String>("lastCommand")
        draft = ""
        error = null
        deliveryUncertain = false
        savedState["deliveryUncertain"] = false
        savedState.remove<String>("pendingMessage")
    }

    fun resultShown() {
        result = null
    }

    /** Only for a command: a failed message keeps its reason in its bubble. */
    fun errorShown() {
        if (pendingMessage == null) error = null
    }

    suspend fun <History> loadHistory(fetch: suspend () -> History): History {
        // A read already in progress may omit sends that succeeded after it began.
        val confirmedCount = sentMessages.size
        return fetch().also { sentMessages = sentMessages.drop(confirmedCount) }
    }
}

internal fun canSubmit(deliveryUncertain: Boolean, resendConfirmed: Boolean): Boolean =
    deliveryUncertain == resendConfirmed

/**
 * How often what is on screen is read again, or null when another read cannot help. Nothing else may tell that it changed:
 * the event stream runs only with notifications on, can be cut off for a minute, and does not know group chats.
 */
internal fun rereadEvery(error: ApiError?, working: Boolean = false, usual: Long = 10_000): Long? = when (error) {
    null, ApiError.ORCA, ApiError.TIMEOUT, ApiError.CONNECTION -> if (working) 5_000 else usual
    else -> null
}

/**
 * Reads again and again while the screen shows, [every] so often; null for that stops it until it changes. Never while
 * [sending]: the read that follows a send would only have to wait for this one.
 */
internal suspend fun Lifecycle.reread(every: () -> Long?, sending: () -> Boolean = { false }, read: suspend () -> Unit) =
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        snapshotFlow(every).collectLatest { pause ->
            while (pause != null) {
                delay(pause)
                if (!sending()) read()
            }
        }
    }

internal val Messages.working: Boolean get() = state == "working" || state == "running" || activeWorkers.isNotEmpty()

internal fun relativeTime(
    timestamp: Long?,
    now: Long = System.currentTimeMillis(),
    compact: Boolean = false,
): String? {
    if (timestamp == null) return null
    val minutes = ((now - timestamp) / 60_000).coerceAtLeast(0)
    return when {
        minutes < 1 -> "たった今"
        minutes < 60 -> if (compact) "${minutes}m" else "${minutes}分前"
        minutes < 1_440 -> if (compact) "${minutes / 60}h" else "${minutes / 60}時間前"
        else -> if (compact) "${minutes / 1_440}d" else "${minutes / 1_440}日前"
    }
}

internal enum class HomeLinkAction { STAY, POP_TO_MAIN, RESET }

/** The home link always lands on the main bot: stay if it is showing, pop back to it if below, else rebuild the stack. */
internal fun homeLinkAction(mainShowing: Boolean, mainInStack: Boolean): HomeLinkAction = when {
    mainShowing -> HomeLinkAction.STAY
    mainInStack -> HomeLinkAction.POP_TO_MAIN
    else -> HomeLinkAction.RESET
}

internal enum class ChatOpenAction { POP_TO_MAIN, PUSH }

/** The main bot's start-screen conversation is never stacked a second time; any other chat opens as usual. */
internal fun chatOpenAction(bot: String, chatId: String, mainChatId: String?, mainInStack: Boolean): ChatOpenAction =
    if (mainInStack && bot == MainBotName && chatId == mainChatId) ChatOpenAction.POP_TO_MAIN else ChatOpenAction.PUSH

/** The chat the main screen shows: the one it chose, also while the server was asked, else the one it is about to choose from the list. */
internal suspend fun resolveMainChatId(chosen: () -> String?, fetch: suspend () -> List<Chat>): String? =
    // Offline is no answer, but a screen that closed meanwhile must not be moved any more.
    chosen() ?: runCatching { explainChat(fetch())?.id }.onFailure { currentCoroutineContext().ensureActive() }.getOrNull()
        .let { chosen() ?: it }

/** Only the list opened from the main title picks the main screen's chat; board tiles, sharing and tasks open it as usual. */
internal fun picksInMain(bot: String, pick: Boolean, mainInStack: Boolean): Boolean =
    pick && mainInStack && bot == MainBotName

internal sealed interface MainChatMove {
    data class Switch(val id: String) : MainChatMove
    object Empty : MainChatMove
    object Stay : MainChatMove
}

/** The shown chat's history is gone: move to the list's pick, or to the empty state; a failed list read leaves everything as is. */
internal fun mainChatAfterMissing(shown: String, listed: List<Chat>?): MainChatMove {
    val next = listed?.let { explainChat(it)?.id }
    return when {
        listed == null -> MainChatMove.Stay
        next == null -> MainChatMove.Empty
        next != shown -> MainChatMove.Switch(next)
        else -> MainChatMove.Stay
    }
}
