package dev.okumura.orcaremote

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class MainStartTest {
    private fun chat(id: String, home: Boolean) = Chat(id, null, home)

    @Test fun homeLinkStaysWhenMainIsShowing() =
        assertEquals(HomeLinkAction.STAY, homeLinkAction(mainShowing = true, mainInStack = true))

    @Test fun homeLinkPopsBackToMainWhenBelow() =
        assertEquals(HomeLinkAction.POP_TO_MAIN, homeLinkAction(mainShowing = false, mainInStack = true))

    @Test fun homeLinkRebuildsWhenMainIsGone() =
        assertEquals(HomeLinkAction.RESET, homeLinkAction(mainShowing = false, mainInStack = false))

    @Test fun mainStartsOnHomeChatThenLatest() {
        assertEquals("h", explainChat(listOf(chat("a", false), chat("h", true)))?.id)
        assertEquals("a", explainChat(listOf(chat("a", false), chat("b", false)))?.id)
        assertEquals(null, explainChat(emptyList()))
    }

    @Test fun mainChatIsNotStackedAgain() =
        assertEquals(ChatOpenAction.POP_TO_MAIN, chatOpenAction(MainBotName, "h", mainChatId = "h", mainInStack = true))

    @Test fun otherChatsAndBotsStillOpen() {
        assertEquals(ChatOpenAction.PUSH, chatOpenAction(MainBotName, "other", "h", true))
        assertEquals(ChatOpenAction.PUSH, chatOpenAction("整体院Bot", "h", "h", true))
    }

    @Test fun mainChatOpensWhenMainIsNotBelowOrUnknown() {
        assertEquals(ChatOpenAction.PUSH, chatOpenAction(MainBotName, "h", "h", false))
        assertEquals(ChatOpenAction.PUSH, chatOpenAction(MainBotName, "h", null, true))
    }

    @Test fun unchosenMainChatIsResolvedFromTheList() = kotlinx.coroutines.runBlocking {
        val list = listOf(chat("a", false), chat("h", true))
        assertEquals("h", resolveMainChatId({ null }) { list })
        assertEquals("kept", resolveMainChatId({ "kept" }) { error("not asked") })
        assertEquals(null, resolveMainChatId({ null }) { error("offline") })
        // Picked on the main screen while the server was asked.
        var picked: String? = null
        assertEquals("a", resolveMainChatId({ picked }) { list.also { picked = "a" } })
    }

    @Test fun aScreenClosedWhileAskingIsNotMovedAnyMore() = runBlocking {
        var moved = false
        val asking = launch(start = CoroutineStart.UNDISPATCHED) {
            resolveMainChatId({ null }) { awaitCancellation() }
            moved = true
        }
        asking.cancelAndJoin()
        assertEquals(false, moved)
    }

    @Test fun mainChatPickedFromTheTitleListIsShownOnMain() {
        assertEquals(true, picksInMain(MainBotName, pick = true, mainInStack = true))
        assertEquals(false, picksInMain(MainBotName, pick = true, mainInStack = false))
        assertEquals(false, picksInMain("整体院Bot", pick = true, mainInStack = true))
        // Board tiles, sharing and tasks open the list without the flag and keep their own back order.
        assertEquals(false, picksInMain(MainBotName, pick = false, mainInStack = true))
    }

    @Test fun missingHistoryMovesToAnotherChatOrEmptyButNeverLeaves() {
        val list = listOf(chat("a", false), chat("h", true))
        assertEquals(MainChatMove.Switch("h"), mainChatAfterMissing("a", list))
        assertEquals(MainChatMove.Stay, mainChatAfterMissing("h", list))
        assertEquals(MainChatMove.Empty, mainChatAfterMissing("h", emptyList()))
        assertEquals(MainChatMove.Stay, mainChatAfterMissing("h", null))
    }
}
