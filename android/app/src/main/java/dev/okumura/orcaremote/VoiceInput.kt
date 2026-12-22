package dev.okumura.orcaremote

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal fun appendSpeech(draft: String, result: String?): String {
    val text = result?.trim().orEmpty()
    return when {
        text.isEmpty() -> draft
        draft.isEmpty() || draft.last().isWhitespace() -> draft + text
        else -> draft + "\n" + text
    }
}

@Composable
internal fun VoiceInput(sender: SendModel<*>, enabled: Boolean, autoStart: Boolean = false, icon: Dp = 22.dp) = VoiceInput(
    enabled, autoStart, icon,
    spoken = { if (!sender.sending && sender.result == null) sender.draft = appendSpeech(sender.draft, it) },
    failed = { sender.chat?.notice = it },
)

@Composable
internal fun VoiceInput(
    enabled: Boolean, autoStart: Boolean, icon: Dp, spoken: (String?) -> Unit, failed: (String) -> Unit,
) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            spoken(result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull())
        }
    }
    fun launch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
        try {
            launcher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            failed("この端末では音声入力を利用できません。キーボードで入力してください")
        } catch (_: SecurityException) {
            failed("音声入力を起動できません。キーボードで入力してください")
        }
    }
    var launched by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(autoStart, enabled) {
        if (autoStart && enabled && !launched) {
            launched = true
            launch()
        }
    }
    IconButton(onClick = ::launch, enabled = enabled) { OrcaIcon(R.drawable.ic_mic, "音声入力", Modifier.size(icon)) }
}
