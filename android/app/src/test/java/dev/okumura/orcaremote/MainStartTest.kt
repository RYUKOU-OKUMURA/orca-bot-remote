package dev.okumura.orcaremote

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
        assertEquals("h", resolveMainChatId(null) { listOf(chat("a", false), chat("h", true)) })
        assertEquals("kept", resolveMainChatId("kept") { error("not asked") })
        assertEquals(null, resolveMainChatId(null) { error("offline") })
    }

    @Test fun mainChatPickedFromTheListIsShownOnMain() {
        assertEquals(true, picksInMain(MainBotName, "", mainInStack = true))
        assertEquals(false, picksInMain(MainBotName, "", mainInStack = false))
        assertEquals(false, picksInMain("整体院Bot", "", mainInStack = true))
        assertEquals(false, picksInMain(MainBotName, "share", mainInStack = true))
    }
}
