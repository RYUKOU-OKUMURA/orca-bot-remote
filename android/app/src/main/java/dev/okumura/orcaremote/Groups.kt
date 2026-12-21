package dev.okumura.orcaremote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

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

/** Groups to list on the home screen; none when the server could not read them. */
internal fun visibleGroups(sidebar: Sidebar?): List<GroupRef> =
    if (sidebar?.groupsAvailable == true) sidebar.groups.distinctBy { it.id } else emptyList()

/** One group's latest messages and a box that sends only to this group. */
@Composable
internal fun GroupScreen(api: OrcaApi, groupId: String, name: String, back: () -> Unit, settings: () -> Unit) {
    val sender: SendModel<Unit> = viewModel(key = "group-send/$groupId") {
        SendModel(createSavedStateHandle(), showPendingMessage = true) { text -> api.sendGroupMessage(groupId, text) }
    }
    val model: ScreenModel<GroupMessages> = viewModel(key = "group/$groupId") {
        ScreenModel { sender.loadHistory { api.groupMessages(groupId) } }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { model.load() } }
    val listState = rememberLazyListState()
    val pending = sender.pendingMessage
    val pendingStatus = pendingState(sender.sending, sender.error != null, sender.deliveryUncertain)
    LaunchedEffect(pending, sender.sending) {
        if (pending != null && sender.sending) listState.requestScrollToItem(0)
    }
    LaunchedEffect(sender.result) {
        if (sender.result != null) {
            sender.resultShown()
            model.refresh(afterCurrent = true)
            listState.requestScrollToItem(0)
        }
    }
    // Leaving would cancel the request mid-flight and leave its delivery unknown.
    BackHandler(sender.sending) {}
    Page(name, back = { if (!sender.sending) back() }, action = { RefreshAction(model) }) { modifier ->
        Column(modifier.imePadding()) {
            DataContent(Modifier.weight(1f).fillMaxWidth(), model, settings, keepDataOnError = true) { result ->
                if (result.messages.isEmpty() && sender.sentMessages.isEmpty() && pending == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("メッセージはまだありません") }
                } else LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    reverseLayout = true,
                    contentPadding = PaddingValues(horizontal = OrcaInset, vertical = OrcaGap),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (pending != null) item {
                        PendingBubble(pending, pendingStatus, sender.error?.text.takeIf { pendingStatus == PendingState.FAILED })
                    }
                    items(sender.sentMessages.asReversed()) {
                        PendingBubble(it, PendingState.SENT, if (model.error != null) "会話の更新に失敗" else null)
                    }
                    items(result.messages.asReversed()) { message ->
                        val owner = message.role == "owner"
                        MessageBubble(MessagePresentation(if (owner) MessageKind.OWNER else MessageKind.OTHER, message.author, message.text))
                    }
                    if (result.hasEarlier) item {
                        Text(
                            "これより前の発言は省略しています",
                            Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = OrcaInset, vertical = OrcaGap),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (model.data != null) Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DraftField(sender, "$name に送る", Modifier.weight(1f))
                    SendButton(sender)
                }
                SendStatus(sender, settings, showError = pending == null || pendingStatus != PendingState.FAILED)
            }
        }
    }
}
