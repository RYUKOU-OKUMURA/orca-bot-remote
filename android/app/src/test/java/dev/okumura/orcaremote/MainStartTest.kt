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
}
