package dev.okumura.orcaremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupsTest {
    private fun bot(id: String) = Bot(id, "name-$id")
    private val bots = listOf(bot("main"), bot("a"), bot("b"), bot("c"), bot("d"))

    private fun shape(sections: List<BotSection>) = sections.map { it.folder?.name to it.bots.map(Bot::id) }

    @Test
    fun foldersFollowTheDesktopOrderAndKeepEveryListedBotOnce() {
        val sidebar = Sidebar(
            folders = listOf(
                SidebarFolder("2", "後", listOf("c", "a")),
                SidebarFolder("1", "先", listOf("a", "gone", "b")),
                SidebarFolder("3", "空", listOf("gone")),
                SidebarFolder("2", "重複", listOf("d")),
            ),
            foldersAvailable = true,
        )
        assertEquals(
            listOf("後" to listOf("c", "a"), "先" to listOf("b"), null to listOf("main", "d")),
            shape(folderSections(bots, sidebar)),
        )
    }

    @Test
    fun oldServersAndUnreadableFoldersKeepThePlainBotList() {
        val plain = listOf(null to bots.map(Bot::id))
        assertEquals(plain, shape(folderSections(bots, null)))
        val unreadable = Sidebar(folders = listOf(SidebarFolder("1", "F", listOf("a"))), foldersAvailable = false)
        assertEquals(plain, shape(folderSections(bots, unreadable)))
        assertTrue(folderSections(emptyList(), unreadable).isEmpty())
        val allFiled = Sidebar(listOf(SidebarFolder("1", "F", listOf("b", "a"))), foldersAvailable = true)
        assertEquals(listOf("F" to listOf("b", "a")), shape(folderSections(listOf(bot("a"), bot("b")), allFiled)))
    }

    @Test
    fun groupsAppearOnlyWhenReadable() {
        val groups = listOf(GroupRef("g1", "朝会"), GroupRef("g1", "朝会"), GroupRef("g2", "夜会"))
        assertEquals(listOf("g1", "g2"), visibleGroups(Sidebar(groups = groups, groupsAvailable = true)).map { it.id })
        assertTrue(visibleGroups(Sidebar(groups = groups, groupsAvailable = false)).isEmpty())
        assertTrue(visibleGroups(null).isEmpty())
    }

    @Test
    fun groupTextFollowsTheServerLimit() {
        assertTrue(validGroupText("x".repeat(MaxGroupText)))
        assertTrue(validGroupText(" 前後に空白 "))
        for (text in listOf("", " \n ", "x".repeat(MaxGroupText + 1), " " + "x".repeat(MaxGroupText))) {
            assertTrue(!validGroupText(text))
        }
        // UTF-16 units, as the server counts: 5,000 emoji fill the limit.
        assertTrue(validGroupText("😀".repeat(5_000)))
        assertTrue(!validGroupText("😀".repeat(5_000) + "x"))
    }
}
