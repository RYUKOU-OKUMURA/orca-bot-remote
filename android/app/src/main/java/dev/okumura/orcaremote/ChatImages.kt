package dev.okumura.orcaremote

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal typealias ImageFetcher = suspend (id: String) -> ByteArray

private val InlineMaxHeight = 260.dp
private const val MaxZoom = 5f

/** Largest power-of-two sample that still covers the size the image is fitted into. */
internal fun sampleSize(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Int {
    val boxWidth = maxWidth.coerceAtLeast(1)
    val boxHeight = maxHeight.coerceAtLeast(1)
    var sample = 1
    while (width / (sample * 2) >= boxWidth || height / (sample * 2) >= boxHeight) sample *= 2
    return sample
}

/** How far a zoomed image may move on each axis: half its fitted, scaled size beyond the box, else 0. */
internal fun panLimit(imageWidth: Int, imageHeight: Int, boxWidth: Int, boxHeight: Int, scale: Float): Pair<Float, Float> {
    val fit = minOf(boxWidth.toFloat() / imageWidth.coerceAtLeast(1), boxHeight.toFloat() / imageHeight.coerceAtLeast(1))
    fun limit(image: Int, box: Int) = ((image * fit * scale - box) / 2).coerceAtLeast(0f)
    return limit(imageWidth, boxWidth) to limit(imageHeight, boxHeight)
}

internal fun imageCacheBytes(maxMemory: Long): Int = (maxMemory / 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

private val inlineCache = object : LruCache<String, Bitmap>(imageCacheBytes(Runtime.getRuntime().maxMemory())) {
    override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
}

// Bounds the encoded bytes held at once while a long chat scrolls past many images.
private val fetchSlots = Semaphore(3)

private suspend fun loadBitmap(id: String, fetch: ImageFetcher, maxWidth: Int, maxHeight: Int): Bitmap =
    fetchSlots.withPermit {
        val bytes = fetch(id)
        withContext(Dispatchers.Default) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height, maxWidth, maxHeight))
            }
        }
    }

private suspend fun loadOrNull(load: suspend () -> Bitmap): Bitmap? = try {
    load()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private val ChatImageRef.label: String get() = alt?.takeIf { it.isNotBlank() } ?: name

// The chat list has no item keys, so all state here is tied to the image id rather than its position.
@Composable
internal fun ChatImages(images: List<ChatImageRef>, fetch: ImageFetcher, open: (ChatImageRef) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        images.forEach { key(it.id) { ChatImage(it, fetch, open) } }
    }
}

@Composable
private fun ChatImage(image: ChatImageRef, fetch: ImageFetcher, open: (ChatImageRef) -> Unit) {
    // The id is stable for a chat's file, so polling and recomposition reuse the bitmap instead of refetching.
    val key = image.id
    var bitmap by remember(key) { mutableStateOf(inlineCache.get(key)) }
    var failed by remember(key) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val maxWidth = constraints.maxWidth
        val maxHeight = with(LocalDensity.current) { InlineMaxHeight.roundToPx() }
        if (bitmap == null && !failed) LaunchedEffect(key) {
            val loaded = loadOrNull { loadBitmap(image.id, fetch, maxWidth, maxHeight) }
            if (loaded == null) failed = true else {
                inlineCache.put(key, loaded)
                bitmap = loaded
            }
        }
        val shown = bitmap
        when {
            failed -> Text(image.name, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            shown == null -> Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(shape)
                .background(colors.surfaceContainerHigh))
            else -> Image(
                shown.asImageBitmap(),
                contentDescription = image.label,
                modifier = Modifier.heightIn(max = InlineMaxHeight)
                    .aspectRatio(shown.width.toFloat() / shown.height.coerceAtLeast(1))
                    .clip(shape)
                    .clickable(role = Role.Button) { open(image) },
            )
        }
    }
}

/** Drawn once outside the chat list so polling that adds items cannot close or swap it. */
@Composable
internal fun ImageViewer(image: ChatImageRef, fetch: ImageFetcher, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                OrcaTextButton(onClick = close, modifier = Modifier.align(Alignment.End)) { Text("閉じる") }
                BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
                    val width = constraints.maxWidth
                    val height = constraints.maxHeight
                    // Decode again at screen size so small text in screenshots stays readable; not cached.
                    var full by remember(image.id) { mutableStateOf<Bitmap?>(null) }
                    LaunchedEffect(image.id) { full = loadOrNull { loadBitmap(image.id, fetch, width, height) } }
                    var scale by remember(image.id) { mutableFloatStateOf(1f) }
                    var offset by remember(image.id) { mutableStateOf(Offset.Zero) }
                    val shown = full ?: inlineCache.get(image.id) ?: return@BoxWithConstraints
                    Image(
                        shown.asImageBitmap(),
                        contentDescription = image.label,
                        modifier = Modifier.fillMaxSize()
                            .pointerInput(image.id, shown.width, shown.height) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    scale = (scale * zoom).coerceIn(1f, MaxZoom)
                                    // Zooming out also pulls the offset back inside the smaller limit.
                                    val (limitX, limitY) = panLimit(shown.width, shown.height, width, height, scale)
                                    offset = Offset(
                                        (offset.x + pan.x).coerceIn(-limitX, limitX),
                                        (offset.y + pan.y).coerceIn(-limitY, limitY),
                                    )
                                }
                            }
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            },
                    )
                }
            }
        }
    }
}
