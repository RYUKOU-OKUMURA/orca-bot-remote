package dev.okumura.orcaremote

import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/** For a chat that is there already, followed by its ID: the main screen shows one chat after another. */
internal const val SharedDraftKey = "sharedDraft"

@Composable
internal fun ApplySharedDraft(destination: SavedStateHandle, sender: SendModel<String>, chatId: String = "") {
    val resolver = LocalContext.current.contentResolver
    LaunchedEffect(destination, sender) {
        applySharedDrafts(destination, sender, chatId) { uris ->
            // While a read that was cut off is still ending (the phone turned, another chat shown), `add` would do nothing.
            snapshotFlow { sender.chat?.reading }.first { it != true }
            sender.chat?.add(resolver, uris.map(Uri::parse))
        }
    }
}

/** Also what comes later: after going back while the server was asked, the chat can be in front already. */
internal suspend fun applySharedDrafts(
    destination: SavedStateHandle, sender: SendModel<String>, chatId: String, attach: suspend (List<String>) -> Unit,
) = destination.getStateFlow<String?>(SharedDraftKey + chatId, null).filterNotNull().collect { encoded ->
    val shared = apiJson.decodeFromString<SharedDraft>(encoded)
    attach(shared.uris)
    if (shared.text.isNotBlank()) sender.draft = listOf(sender.draft, shared.text).filter(String::isNotBlank).joinToString("\n")
    if (shared.textTruncated) sender.chat?.let { chat ->
        chat.notice = listOfNotNull(chat.notice, "共有した文章は先頭の10,000文字まで取り込みました。送信前に内容を確認してください").joinToString("\n")
    }
    destination[SharedDraftKey + chatId] = null
}

@Composable
internal fun ShareScreen(api: OrcaApi, meta: ChatMetaStore, back: () -> Unit, settings: () -> Unit, select: (String, Chat?) -> Unit) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val bot = selected
    androidx.activity.compose.BackHandler(bot != null) { selected = null }
    Page(if (bot == null) "共有先のボットを選ぶ" else "$bot に共有", back = { if (bot == null) back() else selected = null }) { modifier ->
        if (bot == null) {
            val bots = screenModel("share bots") { api.bots().bots }
            DataContent(modifier, bots, settings) { list ->
                LazyColumn {
                    if (list.isEmpty()) item { Text("Bot が見つかりません", Modifier.padding(OrcaInset)) }
                    items(list, key = { it.id }) {
                        ListRow(it.name, { selected = it.name }, leading = { OrcaIcon(R.drawable.ic_chat) })
                    }
                }
            }
        } else {
            val chats = liveScreenModel(api, ScreenUpdates.CHATS, "share chats/$bot") { api.chats(bot).chats }
            var showHistory by rememberSaveable(bot) { mutableStateOf(false) }
            androidx.compose.foundation.layout.Column(modifier) {
                ListRow("新しいチャットで送る", { select(bot, null) }, leading = { OrcaIcon(R.drawable.ic_new) })
                DataContent(Modifier.weight(1f), chats, settings) { list ->
                    LazyColumn {
                        chatGroups(meta.split(bot, list), showHistory, { showHistory = !showHistory }) { chat ->
                            ListRow(chat.displayTitle, { select(bot, chat) }, leading = { OrcaIcon(R.drawable.ic_chat) })
                        }
                    }
                }
            }
        }
    }
}
