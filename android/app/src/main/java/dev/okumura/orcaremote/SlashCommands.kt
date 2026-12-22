package dev.okumura.orcaremote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal fun slashQuery(text: String): String? =
    if (text.startsWith('/') && text.none { it.isWhitespace() }) text.drop(1) else null

internal fun ChatCommands.filtered(query: String) = copy(
    commands = commands.filter { it.name.startsWith(query, ignoreCase = true) },
    skills = skills.filter { it.name.startsWith(query, ignoreCase = true) },
)

internal fun typedCommand(text: String): CommandInput? {
    if (!text.startsWith('/')) return null
    val token = text.takeWhile { !it.isWhitespace() }
    val argument = text.drop(token.length).trim().ifEmpty { null }
    return when (token) {
        "/clear" -> if (argument == null) CommandInput("clear") else null
        "/compact", "/model", "/effort" -> CommandInput(token.drop(1), argument)
        else -> null
    }
}

internal fun ChatCommands?.isTextCommand(text: String): Boolean {
    val token = text.takeWhile { !it.isWhitespace() }
    return this?.commands.orEmpty().any { it.kind == "text" && token == "/" + it.name }
}

private fun ChatCommands?.option(name: String) = if (name == "model") this?.options?.model else this?.options?.effort

internal fun OptionDescriptor?.resolveValue(argument: String): String? {
    if (this == null || choices.isEmpty()) return argument
    return (choices.find { it.value == argument } ?: choices.find { it.label.equals(argument, ignoreCase = true) })?.value
}

@Composable
private fun Suggestion(name: String, hint: String?, description: String, click: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().clickable(onClick = click).heightIn(min = 53.dp).padding(horizontal = 20.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.Center) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("/$name", Modifier.alignByBaseline(), style = MaterialTheme.typography.labelLarge)
            if (!hint.isNullOrBlank()) Text(hint, Modifier.alignByBaseline(), color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall)
        }
        if (description.isNotBlank()) Text(description, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}

/** The message box of a chat with its line on top. [ready] once the history has shown; until then nothing can be sent. */
@Composable
internal fun ConversationInput(
    sender: SendModel<String>,
    catalog: ChatCommands?,
    ready: Boolean,
    busy: Boolean,
    slot: DockSlot?,
    slotBusy: Boolean,
    act: (SlotAction) -> Unit,
    covered: MutableIntState,
    answered: @Composable (Outgoing) -> Unit,
    openWaiting: (DockSlot.Waiting) -> Unit,
    openAdd: () -> Unit,
    run: (CommandInput, Boolean) -> Unit,
) {
    val focus = LocalFocusManager.current
    val chat = requireNotNull(sender.chat)
    val enabled = !busy && !sender.sending && sender.result == null && !chat.reading
    var clearing by remember { mutableStateOf(false) }
    var resend by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun guarded(action: (Boolean) -> Unit) {
        if (!enabled) return
        if (sender.deliveryUncertain) resend = { action(true) } else action(false)
    }
    fun execute(command: CommandInput) {
        focus.clearFocus()
        sender.draft = listOfNotNull("/" + command.name, command.argument).joinToString(" ")
        guarded { confirmed -> run(command, confirmed) }
    }
    fun select(command: CommandInput, clearQuery: Boolean = false) {
        if (!sender.canStartCommand()) return
        if (clearQuery) sender.draft = ""
        when (command.name) {
            "clear" -> clearing = true
            "model", "effort" -> {
                val argument = command.argument
                if (argument == null) {
                    sender.draft = ""
                    openAdd()
                } else {
                    val value = catalog.option(command.name).resolveValue(argument)
                    if (value == null) chat.notice = "一覧にある値または表示名を入力してください"
                    else execute(CommandInput(command.name, value))
                }
            }
            else -> execute(command)
        }
    }

    if (clearing) AlertDialog(
        onDismissRequest = { clearing = false },
        text = { Text("この会話をリセットしますか？") },
        confirmButton = { OrcaTextButton(onClick = { clearing = false; execute(CommandInput("clear")) }) { Text("リセット") } },
        dismissButton = { OrcaTextButton(onClick = { clearing = false }) { Text("キャンセル") } },
    )
    resend?.let { action -> ResendDialog({ resend = null }) { resend = null; action() } }

    val query = slashQuery(sender.draft)
    val found = remember(catalog, query) { query?.let { catalog?.filtered(it) } }
        ?.takeIf { enabled && ready && (it.commands.isNotEmpty() || it.skills.isNotEmpty()) }
    ChatDock(slot, slotBusy, act, covered, answered, openWaiting, panel = if (found == null || slot?.pressing == true) null else {
        {
            LazyColumn(Modifier.slotPanel(), contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp + SlotTuck)) {
                items(found.commands) { cmd ->
                    Suggestion(cmd.name, cmd.argumentHint, cmd.description) {
                        when {
                            cmd.kind == "option" -> select(CommandInput(cmd.name))
                            cmd.kind == "conversation" && cmd.name == "clear" ->
                                select(CommandInput("clear"), clearQuery = true)
                            cmd.kind == "conversation" && cmd.name == "compact" && cmd.argumentHint == null ->
                                select(CommandInput("compact"))
                            else -> sender.draft = "/${cmd.name} "
                        }
                    }
                }
                items(found.skills) { skill ->
                    Suggestion(skill.name, skill.argumentHint, skill.description) {
                        if (skill.path == null) sender.draft = "/${skill.name} " else {
                            chat.addSkill(SkillRef(skill.name, skill.path))
                            sender.draft = ""
                        }
                    }
                }
            }
        }
    }) {
        val attached = chat.attachments.isNotEmpty() || chat.skills.isNotEmpty()
        ChatInput(
            sender.draftField, sender::edit, "メッセージ",
            locked = sender.sending || sender.result != null,
            sending = sender.sending,
            canSend = ready && enabled && (sender.draft.isNotBlank() || chat.attachments.isNotEmpty()),
            send = {
                focus.clearFocus()
                val text = sender.draft
                val standalone = chat.skills.isEmpty() && chat.attachments.isEmpty()
                val command = if (standalone || text == sender.lastCommand) typedCommand(text) else null
                if (command == null) {
                    val isTextCommand = standalone && catalog.isTextCommand(text)
                    guarded { sender.submit(text, it, showPending = !isTextCommand) }
                } else select(command)
            },
            attached = if (attached) ({ AttachedRow(chat, enabled) }) else null,
            add = openAdd,
            addEnabled = enabled,
        ) { VoiceInput(sender, enabled, icon = 24.dp) }
    }
}
