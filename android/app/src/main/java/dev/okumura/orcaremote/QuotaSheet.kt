package dev.okumura.orcaremote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private val Healthy = Color(0xFF10B981)
private val Warning = Color(0xFFEAB308)

internal fun windowLabel(minutes: Int, group: String?, label: String? = null): String {
    val span = label ?: when (minutes) {
        300 -> "5時間"
        10080 -> "週"
        43200 -> "月"
        else -> if (minutes % 1440 == 0) "${minutes / 1440}日" else if (minutes % 60 == 0) "${minutes / 60}時間" else "${minutes}分"
    }
    return if (group.isNullOrBlank()) span else "$group $span"
}

/** The remaining time in the desktop's style: "45m", "2h 30m", "1d 4h". */
internal fun untilReset(resetsAt: Long, now: Long): String {
    val minutes = (resetsAt - now) / 60_000
    if (minutes <= 0) return "まもなく"
    if (minutes < 60) return "${minutes}分"
    val hours = minutes / 60
    if (hours < 24) return if (minutes % 60 > 0) "${hours}時間${minutes % 60}分" else "${hours}時間"
    return if (hours % 24 > 0) "${hours / 24}日${hours % 24}時間" else "${hours / 24}日"
}

/** Colour follows how much is used (not shown), as the desktop does. */
internal fun usageLevel(usedPercent: Int) = when {
    usedPercent >= 90 -> 2
    usedPercent >= 80 -> 1
    else -> 0
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuotaSheet(api: OrcaApi, close: () -> Unit) {
    var quota by remember { mutableStateOf<Quota?>(null) }
    // The remaining time counts down from the reset time here, so it moves even when the answer is unchanged.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Orca refreshes about every 10 seconds, so the open sheet does too, but only while the app is on screen;
    // a failed read keeps the last values.
    LaunchedEffect(api, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    quota = api.quota()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                now = System.currentTimeMillis()
                delay(10_000)
            }
        }
    }
    ModalBottomSheet(onDismissRequest = close, containerColor = MaterialTheme.colorScheme.surface) {
        val data = quota
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = OrcaInset).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            if (data == null || data.providers.isEmpty()) {
                Text("—", Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else data.providers.forEach { provider ->
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(provider.name, fontWeight = FontWeight.SemiBold)
                    provider.windows.forEach { QuotaRow(it, data.display == "left", now) }
                }
            }
        }
    }
}

@Composable
private fun QuotaRow(window: QuotaWindow, left: Boolean, now: Long) {
    val colors = MaterialTheme.colorScheme
    val shown = if (left) 100 - window.usedPercent else window.usedPercent
    val tint = when (usageLevel(window.usedPercent)) { 2 -> colors.error; 1 -> Warning; else -> Healthy }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                windowLabel(window.minutes, window.group, window.label), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
            )
            window.resetsAt?.let {
                Text(untilReset(it, now), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                Box(Modifier.width(12.dp))
            }
            Text(if (left) "$shown% 残り" else "$shown%", fontWeight = FontWeight.SemiBold, color = tint)
        }
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(colors.outlineVariant)) {
            Box(Modifier.fillMaxWidth(shown / 100f).height(6.dp).background(tint))
        }
    }
}

/** The top-bar button that opens the quota sheet (the sheet itself lives in the screen, so it outlives a layout switch). */
@Composable
internal fun QuotaButton(open: () -> Unit) {
    IconButton(onClick = open) { OrcaIcon(R.drawable.ic_quota, "利用枠") }
}
