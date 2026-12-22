package dev.okumura.orcaremote

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class IncomingIntentTest {
    @Test fun combinedSubjectAndBodyAreBoundedWithoutSplittingAnEmoji() {
        val body = "あ".repeat(MaxSharedText - 3) + "🐋"
        val atLimit = sharedDraft(Intent.ACTION_SEND, "件", body, emptyList(), emptyList())!!
        assertEquals("件\n$body", atLimit.text)
        assertFalse(atLimit.textTruncated)
        val oversized = sharedDraft(Intent.ACTION_SEND, "件", body + "続きを".repeat(100_000),
            listOf("content://a"), emptyList())!!
        assertEquals(atLimit.text, oversized.text)
        assertEquals(atLimit.text, apiJson.decodeFromString<SharedDraft>(apiJson.encodeToString(oversized)).text)
        assertTrue(oversized.textTruncated)
        assertEquals(listOf("content://a"), oversized.uris)
    }

    @Test fun textAndStreamsFromBothSources() {
        val single = sharedDraft(Intent.ACTION_SEND, "件名", "本文", listOf("content://a"), listOf("content://a"))
        assertEquals(SharedDraft("件名\n本文", listOf("content://a")), single)
        assertEquals("A\nAndroid", sharedDraft(Intent.ACTION_SEND, "A", "Android", emptyList(), emptyList())?.text)
        val multi = sharedDraft(Intent.ACTION_SEND_MULTIPLE, "件名", "件名\n本文",
            listOf("content://a", "content://b"), listOf("content://b", "content://c"))
        assertEquals(SharedDraft("件名\n本文", listOf("content://a", "content://b", "content://c")), multi)
        assertNull(sharedDraft(Intent.ACTION_VIEW, "件名", null, emptyList(), emptyList()))
        assertNull(sharedDraft(Intent.ACTION_SEND, null, "", emptyList(), emptyList()))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun whatIsSharedGoesOnceIntoTheBoxOfItsOwnChat() = runTest {
        val screen = SavedStateHandle()   // the main screen's, for every chat it shows
        fun box() = SendModel(SavedStateHandle(), ChatDraft(SavedStateHandle(), AttachmentLimits.Conversation)) { "" }
        val home = box().apply { draft = "書きかけ" }
        val other = box()
        var read = CompletableDeferred<Unit>()
        val files = mutableListOf<String>()
        fun show(chat: SendModel<String>, id: String) =
            launch { applySharedDrafts(screen, chat, id) { read.await(); files += it } }.also { runCurrent() }
        fun share(id: String, draft: SharedDraft) {
            screen[SharedDraftKey + id] = apiJson.encodeToString(draft)
            runCurrent()
        }

        // The screen turns to another chat before the shared file is read.
        val first = show(home, "home")
        share("home", SharedDraft("共有した文章", listOf("content://a"), textTruncated = true))
        first.cancel()
        read.complete(Unit)
        show(other, "other").cancel()
        assertEquals("", other.draft)

        show(home, "home").cancel()
        val again = show(home, "home")
        assertEquals("書きかけ\n共有した文章", home.draft)
        assertEquals(listOf("content://a"), files)
        assertEquals("共有した文章は先頭の10,000文字まで取り込みました。送信前に内容を確認してください", home.chat?.notice)

        // The chat is in front already when the next two come, the second while the file of the first is being read.
        read = CompletableDeferred()
        share("home", SharedDraft("もう1つ", listOf("content://b")))
        share("home", SharedDraft("さらに1つ", emptyList()))
        read.complete(Unit)
        runCurrent()
        assertEquals("書きかけ\n共有した文章\nもう1つ\nさらに1つ", home.draft)
        assertEquals(listOf("content://a", "content://b"), files)
        again.cancel()
    }

    @Test fun widgetAndNotificationLinksAreAccepted() {
        assertTrue(appLink(HomeLink))
        assertTrue(appLink(TasksLink))
        assertTrue(appLink("orcaremote://items"))
        assertTrue(appLink("orcaremote://quick-memo?inbox=1&voice=1"))
        assertTrue(appLink("orca-notification://chats/A%2FB"))
        assertFalse(appLink("orcaremote://settings"))
        assertFalse(appLink("orcaremote://task-done/a"))
        assertFalse(appLink("https://home"))
        assertFalse(appLink("not a uri"))
    }
}
