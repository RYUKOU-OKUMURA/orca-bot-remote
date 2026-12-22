package dev.okumura.orcaremote

import android.content.ClipData
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.getScrollViewportLength
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.round
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Space above a message, and above the one-line rows (tools, mail between bots). */
internal val MessageGap = 24.dp

/** [millis], or longer when the owner's accessibility settings ask for more time to read or act. */
@Composable
internal fun readingTime(millis: Long, controls: Boolean = false): Long =
    LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(millis, containsText = true, containsControls = controls) ?: millis

/** Whether the newest message is far enough away to offer the way back; item 0 is the end of the conversation. */
internal fun scrolledUp(index: Int, offset: Int, threshold: Int) = index > 1 || index == 1 && offset > threshold

/** A bot's words with the server's name for them, which it leaves out when it cannot read its own history. */
internal data class ReplyMark(val id: String?, val text: String)

/** Whether [newest] is not the reply last [seen] at the bottom: by name where both have one, else by the words. */
internal fun isNews(newest: ReplyMark?, seen: ReplyMark?) = newest != null &&
    if (newest.id != null && seen?.id != null) newest.id != seen.id else newest.text != seen?.text

/**
 * A conversation, newest at the bottom. [end] is always there as the first item, so a message that arrives while the owner is
 * at the bottom shows by itself, and one that arrives while they read further up moves nothing; [newestReply] then marks the way back.
 * Nor does what comes and goes above the message box: the list runs on under it, with the [covered] pixels left free at the end.
 */
@Composable
internal fun ChatList(
    state: LazyListState, covered: IntState, newestReply: ReplyMark?, empty: Boolean, modifier: Modifier,
    end: @Composable () -> Unit, content: LazyListScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    val threshold = with(LocalDensity.current) { 48.dp.roundToPx() }
    val away by remember(state, threshold) {
        derivedStateOf { scrolledUp(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset + covered.intValue, threshold) }
    }
    // Between a small screen's header and keyboard there may be no place left for the button.
    val room by remember(state, threshold) { derivedStateOf { state.layoutInfo.viewportSize.height - covered.intValue > 2 * threshold } }
    var seen by remember { mutableStateOf(newestReply) }
    LaunchedEffect(away, newestReply) { if (!away) seen = newestReply }
    val background = MaterialTheme.colorScheme.background
    Box(modifier) {
        if (empty) Text("メッセージはまだありません", Modifier.align(Alignment.Center))
        LazyColumn(
            // A screen reader turns its pages by this height; with the covered part it would pass over what stands there.
            Modifier.fillMaxSize().semantics {
                getScrollViewportLength { (state.layoutInfo.viewportSize.height - covered.intValue).toFloat() }
            }.clipToBounds().layout { list, visible ->
                val whole = list.measure(visible.offset(vertical = covered.intValue))
                layout(visible.maxWidth, visible.maxHeight) { whole.place(0, 0) }
            }, state, reverseLayout = true,
            contentPadding = PaddingValues(start = OrcaInset, end = OrcaInset, bottom = 4.dp),
        ) {
            item("end") {
                Column(Modifier.fillMaxWidth()) {
                    end()
                    Layout { _, _ -> layout(0, covered.intValue) {} }
                }
            }
            content()
        }
        if (state.canScrollBackward) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(24.dp)
            .background(Brush.verticalGradient(listOf(background.copy(alpha = 0f), background))))
        AnimatedVisibility(away && room, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp), fadeIn(), fadeOut()) {
            JumpButton(news = isNews(newestReply, seen)) { scope.launch { state.animateScrollToItem(0) } }
        }
    }
}

@Composable
private fun JumpButton(news: Boolean, jump: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box {
        Surface(jump, Modifier.size(48.dp), shape = CircleShape, color = colors.surfaceContainer, border = BorderStroke(1.dp, colors.outline)) {
            Box(contentAlignment = Alignment.Center) {
                OrcaIcon(R.drawable.ic_latest, if (news) "新しい返事へ" else "最新へ戻る", Modifier.size(24.dp), colors.onSurface)
            }
        }
        if (news) Box(Modifier.align(Alignment.TopEnd).padding(1.dp).size(12.dp)
            .background(colors.background, CircleShape).padding(2.dp).background(colors.primary, CircleShape))
    }
}

/** Something is running: one turn a second. */
@Composable
internal fun WorkRing() {
    val color = MaterialTheme.colorScheme.primary
    val turn by rememberInfiniteTransition().animateFloat(0f, 360f, infiniteRepeatable(tween(1_000, easing = LinearEasing)))
    Canvas(Modifier.size(16.dp)) {
        val line = Stroke(2.dp.toPx())
        inset(1.dp.toPx()) {
            drawArc(color, 0f, 360f, false, alpha = 0.28f, style = line)
            drawArc(color, turn - 135f, 90f, false, style = line)
        }
    }
}

@Composable
internal fun WorkingLine(text: String) = Row(
    Modifier.padding(top = MessageGap),
    horizontalArrangement = Arrangement.spacedBy(OrcaGap), verticalAlignment = Alignment.CenterVertically,
) {
    WorkRing()
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.bodyMedium)
}

/** A message with the space above it. The side it stands on shows who speaks, so [speaker] is only read out, by that space: a finger can find it. */
@Composable
internal fun Spoken(speaker: String, content: @Composable () -> Unit) = Column(Modifier.fillMaxWidth()) {
    Box(Modifier.fillMaxWidth().height(MessageGap).semantics { contentDescription = speaker })
    content()
}

/** The owner's words, on the right; [status] under the bubble tells how the sending went. */
@Composable
internal fun OwnerBubble(text: String, status: String? = null, failed: Boolean = false, images: (@Composable () -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 48.dp), horizontalAlignment = Alignment.End) {
        Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainer, contentColor = colors.onSurface) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // An image-only message has no text left once its "[image]" lines are dropped.
                if (images == null || text.isNotBlank()) SelectionContainer { Text(text) }
                images?.invoke()
            }
        }
        if (status != null) Text(status, Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = if (failed) colors.error else colors.onSurfaceVariant, textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall)
    }
}

/** What pressing a reply does. Text without one is selectable in place. */
internal class ReplyPress(val copy: (finger: Offset?) -> Unit, val pickRange: () -> Unit) {
    /** The touch began on words or a diagram. A link or the diagram takes it too, but a long press still means the whole reply. */
    var onWords = false
}

internal val LocalReplyPress = staticCompositionLocalOf<ReplyPress?> { null }

/** A bot's words, on the page itself. A long press copies all of them and offers [pickRange] beside the finger. */
@Composable
internal fun Reply(text: String, pickRange: (String) -> Unit, images: (@Composable () -> Unit)? = null) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val shine = remember { Animatable(0f) }
    var finger by remember { mutableStateOf<Offset?>(null) }
    val latest by rememberUpdatedState(text)
    val press = remember(clipboard, context, haptics, pickRange) {
        ReplyPress(copy = { at ->
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            finger = at
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("返事", latest)))
                // Newer versions show the copied text themselves.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, "コピーしました", Toast.LENGTH_SHORT).show()
            }
            scope.launch {
                shine.snapTo(1f)
                shine.animateTo(0f, tween(600))
            }
        }, pickRange = {
            finger = null
            pickRange(latest)
        })
    }
    val box = MaterialTheme.colorScheme.surfaceContainer
    Column(
        Modifier.fillMaxWidth().drawBehind {
            val out = 8.dp.toPx()
            if (shine.value > 0f) drawRoundRect(box, Offset(-out, -out), Size(size.width + 2 * out, size.height + 2 * out),
                CornerRadius(12.dp.toPx()), alpha = shine.value)
        },
        verticalArrangement = Arrangement.spacedBy(OrcaGap),
    ) {
        if (images == null || text.isNotBlank()) {
            CompositionLocalProvider(LocalReplyPress provides press) { MarkdownText(text, Modifier.fillMaxWidth().replyPress(press), OrcaGap) }
        }
        images?.invoke()
    }
    finger?.let { PickRangeButton(it, { finger = null }, press.pickRange) }
}

/** For each text and diagram in a reply: how a screen reader does it, and where a long press outranks what a tap opens. */
internal fun Modifier.replyWords(press: ReplyPress) = semantics {
    onLongClick("全文をコピー") { press.copy(null); true }
    customActions = listOf(CustomAccessibilityAction("範囲を選ぶ") { press.pickRange(); true })
}.pointerInput(press) {
    awaitEachGesture {
        // Asked before what a tap opens; a touch that only stops a fling is already used up by then.
        awaitFirstDown(pass = PointerEventPass.Initial)
        press.onWords = true
    }
}

/** A long press on the reply, between its paragraphs too. The rest of that touch is swallowed, so nothing under the finger opens. */
@Composable
private fun Modifier.replyPress(press: ReplyPress): Modifier {
    val place = remember { arrayOfNulls<LayoutCoordinates>(1) }
    return onPlaced { place[0] = it }.pointerInput(press) {
        awaitEachGesture {
            press.onWords = false
            val down = awaitFirstDown(requireUnconsumed = false)
            // A code block's own copy button keeps its touch.
            if (down.isConsumed && !press.onWords) return@awaitEachGesture
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            press.copy(place[0]?.localToWindow(held.position))
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
}

private class AboveFinger(private val finger: IntOffset, private val gap: Int, private val edge: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
        IntOffset(
            (finger.x - popupContentSize.width / 2).coerceAtMost(windowSize.width - popupContentSize.width - edge).coerceAtLeast(edge),
            (finger.y - gap - popupContentSize.height).coerceAtLeast(edge),
        )
}

/** Stays until something else is touched or six seconds pass. */
@Composable
private fun PickRangeButton(finger: Offset, dismiss: () -> Unit, pick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val place = with(LocalDensity.current) { AboveFinger(finger.round(), 12.dp.roundToPx(), 8.dp.roundToPx()) }
    val time = readingTime(6_000, controls = true)
    LaunchedEffect(finger) {
        delay(time)
        dismiss()
    }
    Popup(place, dismiss) {
        Surface(pick, shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainer, contentColor = colors.onSurface,
            border = BorderStroke(1.dp, colors.outline)) {
            Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 20.dp), Alignment.Center) {
                Text("範囲を選ぶ", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** One reply by itself, where a selection may run across its paragraphs. */
@Composable
internal fun RangeSheet(text: String, close: () -> Unit) = OrcaSheet(close) {
    CompositionLocalProvider(LocalSharedSelection provides true) {
        SelectionContainer { MarkdownText(text, Modifier.padding(horizontal = OrcaInset, vertical = OrcaGap), OrcaGap) }
    }
}
