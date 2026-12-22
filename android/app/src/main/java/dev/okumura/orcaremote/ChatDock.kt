package dev.okumura.orcaremote

import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class SlotAction(val label: String) {
    RETRY("再試行"), SETTINGS("設定を開く"), CLOSE("閉じる"), MARK_SENT("送信済みとして閉じる")
}

/** A sentence and the one thing to do about it. */
internal data class SlotLine(val text: String, val action: SlotAction? = null)

/** What stands above the message box. */
internal sealed interface DockSlot {
    /** Something for the owner to do, which comes before the commands offered for a typed "/". */
    val pressing: Boolean

    data class Notice(val lines: List<SlotLine>) : DockSlot {
        constructor(text: String, action: SlotAction? = null) : this(listOf(SlotLine(text, action)))

        override val pressing get() = lines.any { it.action != null }
    }
    data class Answered(val entry: Outgoing) : DockSlot {
        override val pressing get() = entry.pressing
    }
    data class Waiting(val first: ActivityRow, val count: Int) : DockSlot {
        override val pressing get() = false
    }
}

/**
 * What to say there: what stops the next message, then an answer that did not arrive or can be taken back, then what else went
 * wrong, then news, then what waits for the owner's answer; null for none of them.
 * [uncertain]: what became of the last message or command is unknown, which stops the next one. It always shows, with the way
 * out of it; only over the keyboard it leaves that to the message's own [bubble], which cannot tell that the conversation is old.
 * [stopped]: a group shows what stops sending in a panel of its own, and these lines go with it.
 */
internal fun dockSlot(
    keyboard: Boolean,
    notice: String? = null,
    uncertain: Boolean = false,
    bubble: Boolean = false,
    stopped: Boolean = false,
    sendError: ApiError? = null,
    loadError: ApiError? = null,
    news: String? = null,
    answered: Outgoing? = null,
    waiting: StripGroupView? = null,
): DockSlot? {
    val wrongToken = sendError == ApiError.UNAUTHORIZED || loadError == ApiError.UNAUTHORIZED
    val unknown = uncertain && !(keyboard && bubble)
    val lines = buildList {
        // Over the keyboard too: it answers what was just typed or tapped, and nothing else says why nothing happened.
        if (notice != null) add(SlotLine(notice, SlotAction.CLOSE))
        // A resend that was refused leaves the first try as unknown as it was. Above the next line, which a small screen may cut off.
        if (unknown) add(SlotLine(
            listOfNotNull(sendError?.takeIf { it != ApiError.UNAUTHORIZED }?.let(::conversationSendError), ApiError.UNKNOWN_RESULT.text)
                .joinToString("\n"),
            SlotAction.MARK_SENT,
        ))
        // The owner decides by what the conversation shows, so an old one must not pass for the latest.
        if ((uncertain || stopped) && loadError != null) {
            add(SlotLine("会話を更新できていません", if (wrongToken) SlotAction.SETTINGS else SlotAction.RETRY))
        } else if (unknown && wrongToken) add(SlotLine(ApiError.UNAUTHORIZED.text, SlotAction.SETTINGS))
    }
    return when {
        lines.isNotEmpty() -> DockSlot.Notice(lines)
        stopped -> null
        // Over the keyboard too: the time to take it back runs out there as well.
        answered?.pressing == true -> DockSlot.Answered(answered)
        keyboard -> null
        wrongToken -> DockSlot.Notice(ApiError.UNAUTHORIZED.text, SlotAction.SETTINGS)
        sendError != null -> DockSlot.Notice(conversationSendError(sendError), SlotAction.CLOSE)
        loadError != null -> DockSlot.Notice(if (loadError == ApiError.NOT_FOUND) loadError.text else "更新できませんでした", SlotAction.RETRY)
        news != null -> DockSlot.Notice(news)
        answered != null -> DockSlot.Answered(answered)
        else -> waiting?.rows?.firstOrNull()?.let { DockSlot.Waiting(it, waiting.count) }
    }
}

/** How far the line's box reaches down behind the message box, so it also fills that box's rounded corners. */
internal val SlotTuck = 24.dp
internal val SlotShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)

/** The height of a [SlotLine] with three rows of text. */
private val SlotLineMax = 88.dp

/** [line] comes in 250ms and goes in 200, still drawn while it does. */
@Composable
internal fun <T : Any> SlidingLine(line: T?, content: @Composable (T) -> Unit) {
    var last by remember { mutableStateOf(line) }
    if (line != null) last = line
    AnimatedVisibility(line != null, enter = expandVertically(tween(250), Alignment.Top), exit = shrinkVertically(tween(200), Alignment.Top)) {
        last?.let { content(it) }
    }
}

/**
 * The message box with [slot] on top; [panel] takes its place. Neither ever pushes the box off a small screen.
 * [covered] is how many pixels [ChatList] runs on under them: a line at most, as lines come and go by themselves. Under a whole
 * panel, someone who scrolled up by its height would still count as being at the end.
 */
@Composable
internal fun ChatDock(
    slot: DockSlot?, busy: Boolean, act: (SlotAction) -> Unit, covered: MutableIntState, answered: @Composable (Outgoing) -> Unit,
    openWaiting: (DockSlot.Waiting) -> Unit = {}, panel: (@Composable () -> Unit)? = null, input: @Composable () -> Unit,
) {
    Layout(
        contents = listOf(
            {
                if (panel != null) panel()
                else SlidingLine(slot) { shown ->
                    when (shown) {
                        is DockSlot.Notice -> SlotPanel { SlotLines(shown, busy, act) }
                        is DockSlot.Answered -> answered(shown.entry)
                        is DockSlot.Waiting -> WaitingLine(shown) { openWaiting(shown) }
                    }
                }
            },
            input,
        ),
        modifier = Modifier.fillMaxWidth().padding(start = OrcaInset, end = OrcaInset, bottom = 8.dp),
    ) { (above, below), constraints ->
        val box = below.first().measure(constraints.copy(minHeight = 0))
        val tuck = SlotTuck.roundToPx()
        val line = above.firstOrNull()?.measure(constraints.copy(minHeight = 0, maxHeight = constraints.maxHeight - box.height + tuck))
        val shown = ((line?.height ?: 0) - tuck).coerceAtLeast(0)
        covered.intValue = minOf(shown, SlotLineMax.roundToPx())
        layout(box.width, shown + box.height) {
            line?.place(0, 0)
            box.place(0, shown)
        }
    }
}

/** The box above the message box, showing [height] at most. Whatever is in it scrolls when it is longer than this. */
@Composable
internal fun Modifier.slotPanel(height: Dp = 220.dp) = fillMaxWidth().clip(SlotShape).background(MaterialTheme.colorScheme.surfaceContainer)
    .heightIn(max = height + SlotTuck)

/** Tall enough that even a small screen shows the way out whole, below everything the owner has to read first. */
@Composable
internal fun SlotPanel(content: @Composable () -> Unit) = Column(
    Modifier.slotPanel(256.dp).semantics { liveRegion = LiveRegionMode.Polite }.verticalScroll(rememberScrollState())
        .padding(start = 16.dp, end = 4.dp, bottom = SlotTuck),
) { content() }

/** Each sentence with its button beside it, or below when it does not fit. [busy] while the owner's own read runs. */
@Composable
internal fun SlotLines(notice: DockSlot.Notice, busy: Boolean, act: (SlotAction) -> Unit) = notice.lines.forEach { (text, action) ->
    FlowRow(
        Modifier.fillMaxWidth(), Arrangement.spacedBy(OrcaGap, Alignment.End),
        // A button below brings its own space along; without this a small screen's keyboard cuts it off.
        Arrangement.spacedBy((-8).dp), Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).widthIn(min = 144.dp).heightIn(min = 48.dp).padding(vertical = 8.dp), Alignment.CenterStart) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
        if (action != null) SlotButton(action.label, !busy || action != SlotAction.RETRY) { act(action) }
    }
}

@Composable
internal fun SlotButton(label: String, enabled: Boolean = true, click: () -> Unit) =
    OrcaTextButton(click, enabled = enabled) { Text(label) }

@Composable
private fun WaitingLine(waiting: DockSlot.Waiting, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(SlotShape)
            .background(colors.tertiary.copy(alpha = if (isSystemInDarkTheme()) 0.12f else 0.1f).compositeOver(colors.background))
            .clickable(role = Role.Button, onClick = open)
            .padding(start = 8.dp, end = 12.dp, bottom = SlotTuck).heightIn(min = 48.dp).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(OrcaGap), verticalAlignment = Alignment.CenterVertically,
    ) {
        BotFace(waiting.first.bot, waiting.first.avatar, 32.dp, waiting.first.bot)
        Text(waiting.first.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
        Box(
            Modifier.background(colors.tertiary, CircleShape).defaultMinSize(28.dp, 28.dp).padding(horizontal = 9.dp)
                .clearAndSetSemantics { contentDescription = "判断待ち${waiting.count}件" },
            Alignment.Center,
        ) { Text("${waiting.count}", color = colors.background, style = MaterialTheme.typography.labelLarge) }
    }
}

/**
 * The message box: one row until something is written, then the text above the buttons. One [Layout] holds both shapes,
 * so the field keeps its focus and keyboard while it moves.
 */
@Composable
internal fun ChatInput(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    label: String,
    locked: Boolean,
    sending: Boolean,
    canSend: Boolean,
    send: () -> Unit,
    attached: (@Composable () -> Unit)? = null,
    add: (() -> Unit)? = null,
    addEnabled: Boolean = true,
    voice: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val written = value.text.isNotEmpty() || attached != null
    val shape = MaterialTheme.shapes.extraLarge
    Layout(
        contents = listOf(
            { attached?.invoke() },
            {
                BasicTextField(
                    value, onValueChange,
                    Modifier.focusRequester(focus).padding(
                        if (written) 16.dp else if (add != null) 4.dp else 16.dp,
                        if (written) 10.dp else 0.dp,
                        if (written) 16.dp else 4.dp,
                        if (written) 2.dp else 0.dp,
                    ),
                    readOnly = locked,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    maxLines = 5,
                    interactionSource = source,
                    cursorBrush = SolidColor(orcaAccentText),
                ) { field ->
                    Box {
                        if (value.text.isEmpty()) Text(label, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge)
                        // Still read out once it holds text. On the field itself the name would replace that text.
                        else Box(Modifier.matchParentSize().semantics { contentDescription = label })
                        field()
                    }
                }
            },
            { if (add != null) IconButton(add, enabled = addEnabled) { OrcaIcon(R.drawable.ic_new, "添付とモデル", Modifier.size(24.dp)) } },
            {
                Row {
                    voice()
                    if (written) FilledIconButton(send, enabled = canSend) {
                        if (sending) CircularProgressIndicator(Modifier.size(20.dp).semantics { stateDescription = "送信中" }, strokeWidth = 2.dp)
                        else OrcaIcon(R.drawable.ic_send, "送信", Modifier.size(22.dp), if (canSend) colors.onPrimary else colors.onSurfaceVariant)
                    }
                }
            },
        ),
        modifier = Modifier.fillMaxWidth().clip(shape).background(colors.surfaceContainerLow)
            .border(1.dp, if (focused || written) colors.primary else colors.outline, shape)
            .pointerInput(Unit) {
                detectTapGestures {
                    focus.requestFocus()
                    keyboard?.show()
                }
            }
            .padding(4.dp),
    ) { (above, field, start, end), constraints ->
        val width = constraints.maxWidth
        val loose = Constraints(maxWidth = width)
        val plus = start.firstOrNull()?.measure(loose)
        val tools = end.first().measure(loose)
        val row = maxOf(plus?.height ?: 0, tools.height)
        val top = if (written) above.firstOrNull()?.measure(Constraints.fixedWidth(width)) else null
        val textWidth = if (written) width else width - (plus?.width ?: 0) - tools.width
        // On a small screen with the keyboard open the text scrolls in what is left; the buttons stay.
        val textMax = if (constraints.hasBoundedHeight) (constraints.maxHeight - (if (written) row + (top?.height ?: 0) else 0)).coerceAtLeast(0) else Constraints.Infinity
        val text = field.first().measure(Constraints(textWidth, textWidth, 0, textMax))
        val rowTop = if (written) (top?.height ?: 0) + text.height else 0
        val height = if (written) rowTop + row else maxOf(row, text.height)
        layout(width, height) {
            top?.place(0, 0)
            if (written) text.place(0, top?.height ?: 0) else text.place(plus?.width ?: 0, (height - text.height) / 2)
            plus?.place(0, height - plus.height)
            tools.place(width - tools.width, height - tools.height)
        }
    }
}

/** Files and skills that go with the message, side by side inside the message box. */
@Composable
internal fun AttachedRow(chat: ChatDraft, enabled: Boolean) {
    val resolver = LocalContext.current.contentResolver
    Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, top = 9.dp, end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (file in chat.attachments) key(file.uri) {
            val bitmap by produceState<Bitmap?>(null, file.uri) { if (file.image) value = thumbnail(resolver, file) }
            AttachedChip(file.name, enabled && !chat.reading, { chat.remove(file) }) {
                val preview = bitmap
                if (preview == null) OrcaIcon(R.drawable.ic_file, modifier = Modifier.size(24.dp))
                else Image(preview.asImageBitmap(), null, Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
            }
        }
        for (skill in chat.skills) key(skill.path) { AttachedChip(skill.name, enabled, { chat.removeSkill(skill) }) }
    }
}

@Composable
private fun AttachedChip(name: String, enabled: Boolean, remove: () -> Unit, picture: (@Composable () -> Unit)? = null) = Row(
    Modifier.background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.medium).padding(start = if (picture == null) 16.dp else 8.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    picture?.invoke()
    Text(name, Modifier.widthIn(max = 112.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
    IconButton(remove, enabled = enabled) { OrcaIcon(R.drawable.ic_close, "$name を外す") }
}

/** Everything behind the ＋: what to attach, then the chat's model and effort. [picked] shows at once, before the server confirms it. */
@Composable
internal fun AddSheet(
    options: ChatOptions?, picked: Pair<String, String>?, enabled: Boolean, error: String?,
    images: () -> Unit, files: () -> Unit, pick: (name: String, value: String) -> Unit, close: () -> Unit,
) = OrcaSheet(close) { leave ->
    Row(Modifier.padding(start = OrcaInset, top = 12.dp, end = OrcaInset), Arrangement.spacedBy(8.dp)) {
        PickBox({ leave(images) }, Modifier.weight(1f)) { BoxLabel("画像", R.drawable.ic_image) }
        PickBox({ leave(files) }, Modifier.weight(1f)) { BoxLabel("ファイル", R.drawable.ic_file) }
    }
    for ((name, option) in options.chipMenus()) {
        Text(if (name == "model") "モデル" else "推論の強さ", Modifier.padding(start = OrcaInset, top = 20.dp, end = OrcaInset),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        FlowRow(
            Modifier.selectableGroup().padding(start = OrcaInset, top = 8.dp, end = OrcaInset),
            Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp),
        ) {
            val current = picked?.takeIf { it.first == name }?.second ?: option.current
            for (choice in option.choices) PickBox(
                { option.switchTarget(choice.value)?.let { pick(name, it) } }, enabled = enabled, selected = choice.value == current,
            ) { Text(choice.label) }
        }
    }
    if (error != null) Text(error, Modifier.padding(start = OrcaInset, top = 16.dp, end = OrcaInset).semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun BoxLabel(text: String, @DrawableRes icon: Int) = Row(
    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    OrcaIcon(icon, modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurface)
    Text(text)
}

/** A box to press, or with [selected] one of several to choose from. */
@Composable
private fun PickBox(
    click: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, selected: Boolean? = null, content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val text: Color = if (enabled || selected == true) colors.onSurface else colors.onSurface.copy(alpha = 0.38f)
    val body: @Composable () -> Unit = {
        Box(Modifier.heightIn(min = 50.dp).padding(horizontal = 16.dp, vertical = 8.dp), Alignment.Center) {
            ProvideTextStyle(MaterialTheme.typography.bodyLarge.copy(fontWeight = if (selected == true) FontWeight.SemiBold else null), content)
        }
    }
    if (selected == null) Surface(click, modifier, enabled, shape, colors.surfaceContainerLow, text, border = BorderStroke(1.dp, colors.outline), content = body)
    else Surface(selected, click, modifier.semantics { role = Role.RadioButton }, enabled, shape,
        if (selected) colors.secondaryContainer else colors.surfaceContainerLow, text,
        border = BorderStroke(1.dp, if (selected) colors.onSurface else colors.outline), content = body)
}
