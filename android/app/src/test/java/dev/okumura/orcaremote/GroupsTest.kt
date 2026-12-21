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
            listOf(null to listOf("main", "d"), "後" to listOf("c", "a"), "先" to listOf("b")),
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

    private fun entries(layout: HomeLayout) = layout.sections.map { section ->
        section.folder?.id to section.entries.map {
            when (it) {
                is HomeEntry.BotEntry -> "bot:" + it.bot.id
                is HomeEntry.GroupEntry -> "group:" + it.group.id
            }
        }
    }

    private fun bot(kind: String, id: String) = SidebarItem(kind, id)
    private val groups = listOf(GroupRef("g1", "朝会"), GroupRef("g2", "夜会"), GroupRef("g3", "未配置"))

    @Test
    fun mixedFoldersFollowTheDesktopWithLooseItemsLast() {
        val sidebar = Sidebar(
            folders = listOf(
                SidebarFolder("f1", "開発", listOf("a"), folded = true,
                    items = listOf(bot("group", "g2"), bot("bot", "a"), bot("bot", "gone"), bot("group", "hidden"), bot("task", "x"))),
                SidebarFolder("f2", "空", emptyList(), items = listOf(bot("bot", "a"), bot("group", "g2"))),
                SidebarFolder("f1", "重複", emptyList(), items = listOf(bot("bot", "b"))),
                SidebarFolder("f3", "発信", listOf("c"), items = listOf(bot("bot", "c"), bot("group", "g1"))),
            ),
            groups = groups, foldersAvailable = true, groupsAvailable = true,
            looseItems = listOf(bot("group", "g1"), bot("bot", "main"), bot("bot", "c")),
        )
        val layout = homeLayout(bots, sidebar)
        assertEquals(listOf(
            "f1" to listOf("group:g2", "bot:a"),
            "f3" to listOf("bot:c", "group:g1"),
            null to listOf("bot:main", "bot:b", "bot:d", "group:g3"),
        ), entries(layout))
        assertTrue(layout.separateGroups.isEmpty())
        assertTrue(layout.sections.first().folder!!.folded)
        // Groups the server could not read stay out of the folders too.
        assertEquals(listOf("f1" to listOf("bot:a"), "f3" to listOf("bot:c"), null to listOf("bot:main", "bot:b", "bot:d")),
            entries(homeLayout(bots, sidebar.copy(groupsAvailable = false))))
    }

    @Test
    fun withoutMixedItemsTheBotOnlyLayoutAndGroupHeadingStay() {
        val folders = listOf(SidebarFolder("f1", "開発", listOf("a")))
        for (sidebar in listOf(
            Sidebar(folders, groups, foldersAvailable = true, groupsAvailable = true),
            Sidebar(folders.map { it.copy(items = listOf(bot("bot", "a"))) }, groups, foldersAvailable = true, groupsAvailable = true),
            Sidebar(folders, groups, foldersAvailable = true, groupsAvailable = true, looseItems = emptyList()),
        )) {
            val layout = homeLayout(bots, sidebar)
            assertEquals(listOf(null to listOf("bot:main", "bot:b", "bot:c", "bot:d"), "f1" to listOf("bot:a")), entries(layout))
            assertEquals(groups, layout.separateGroups)
        }
        val unreadable = homeLayout(bots, Sidebar(folders.map { it.copy(items = emptyList()) }, groups,
            foldersAvailable = false, groupsAvailable = true, looseItems = emptyList()))
        assertEquals(listOf(null to bots.map { "bot:" + it.id }), entries(unreadable))
        assertEquals(groups, unreadable.separateGroups)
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
