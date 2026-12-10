package dev.okumura.orcaremote

import org.junit.Assert.assertEquals
import org.junit.Test

class QuotaSheetTest {
    @Test fun labelsFollowTheWindowLength() {
        assertEquals("5時間", windowLabel(300, null))
        assertEquals("週", windowLabel(10080, ""))
        assertEquals("月", windowLabel(43200, null))
        assertEquals("Gemini 週", windowLabel(10080, "Gemini"))
        assertEquals("90分", windowLabel(90, null))
        assertEquals("MCP", windowLabel(43200, null, "MCP"))
        assertEquals("Gemini Daily", windowLabel(0, "Gemini", "Daily"))
    }

    @Test fun remainingTimeUsesTheLargestTwoUnits() {
        assertEquals("まもなく", untilReset(1_000, 5_000))
        assertEquals("45分", untilReset(45 * 60_000L, 0))
        assertEquals("2時間30分", untilReset(150 * 60_000L, 0))
        assertEquals("1日4時間", untilReset(28 * 60 * 60_000L, 0))
        assertEquals("3日", untilReset(72 * 60 * 60_000L, 0))
    }

    @Test fun levelsSwitchAtEightyAndNinety() {
        assertEquals(listOf(0, 1, 1, 2), listOf(79, 80, 89, 90).map(::usageLevel))
    }

    @Test fun decodesTheServerAnswerAndIgnoresNewFields() {
        val quota = apiJson.decodeFromString<Quota>(
            """{"display":"left","providers":[{"id":"claude","name":"Claude Code","plan":"max_5x","x":1,
            "windows":[{"group":null,"minutes":300,"usedPercent":36,"resetsAt":1}]}]}""",
        )
        assertEquals("left", quota.display)
        assertEquals(36, quota.providers.single().windows.single().usedPercent)
    }
}
