package dev.okumura.orcaremote

import org.junit.Assert.assertEquals
import org.junit.Test

class MessagePresentationTest {
    @Test
    fun workerQuestionShowsHeadingSubjectAndBody() {
        val text = """
            ──── From: DISPATCH:CTX_F2F0F2CCC93A (dispatch:ctx_f2f0f2ccc93a) (question) ────
            Subject: Question
            【Phase 0の結果と…】
            …本文…
            [Reply: orca orchestration reply --id msg_… --body "..."]
            ────────────────────────────────────────
        """.trimIndent()

        assertEquals(
            MessagePresentation(MessageKind.MAIL, "メール（question）", "【Phase 0の結果と…】\n…本文…", "Question"),
            presentMessage("user", text),
        )
    }

    @Test
    fun mailWithoutSubjectPreservesFirstBodyLine() {
        val text = "──── From: Bot (status) ────\r\n進捗です\r\n[Reply: orca orchestration reply --id msg_1]\r\n────\r\n"

        assertEquals(MessagePresentation(MessageKind.MAIL, "メール（status）", "進捗です"), presentMessage("user", text))
    }

    @Test
    fun mailWithoutReplyPreservesBodyIncludingReplyLookalike() {
        val text = """
            ──── From: Bot (handoff) ────
            Subject: 引き継ぎ
            [Reply: 本文中の例]
            ────
            本文の最後
            [Reply: 例]
            ────
        """.trimIndent()

        assertEquals(
            MessagePresentation(
                MessageKind.MAIL,
                "メール（handoff）",
                "[Reply: 本文中の例]\n────\n本文の最後\n[Reply: 例]\n────",
                "引き継ぎ",
            ),
            presentMessage("user", text),
        )
    }

    @Test
    fun ownerFromLineWithoutMailTypeStaysUnchanged() {
        val text = "──── From: Bot (dispatch:ctx_f2f0f2ccc93a) ────\n確認しました"

        assertEquals(MessagePresentation(MessageKind.OWNER, "あなた", text), presentMessage("user", text))
    }

    @Test
    fun ownerFromLineWithoutClosingRuleStaysUnchanged() {
        val text = "──── From: Bot (status)\r\nSubject: メモ\r\n確認しました"

        assertEquals(MessagePresentation(MessageKind.OWNER, "あなた", text), presentMessage("user", text))
    }

    @Test
    fun mailWithCrSeparatorsRemovesOnlyTrailingReplyHint() {
        val text = "──── From: Bot (status) ────\rSubject: 件名\r" +
            "[Reply: orca orchestration reply --id sample]\r────\r本文\r" +
            "[Reply: orca orchestration reply --id msg_1]"

        assertEquals(
            MessagePresentation(
                MessageKind.MAIL,
                "メール（status）",
                "[Reply: orca orchestration reply --id sample]\n────\n本文",
                "件名",
            ),
            presentMessage("user", text),
        )
    }

    @Test
    fun ownerMetadataRemovesFirstLineAndFollowingBlankLine() {
        for (lineBreak in listOf("\n", "\r\n", "\r")) {
            val body = "  こんにちは${lineBreak}次の行"
            val text = "orcaTabId: structured-agent-session-123${lineBreak}$lineBreak$body"
            assertEquals(MessagePresentation(MessageKind.OWNER, "あなた", body), presentMessage("user", text))
        }
    }

    @Test
    fun ownerMetadataLookalikesStayUnchanged() {
        val setting = "orcaTabId: 設定の説明\n\n本文"
        val withoutBlankLine = "orcaTabId: structured-agent-session-123\r\n本文"

        for (text in listOf(setting, withoutBlankLine)) {
            assertEquals(MessagePresentation(MessageKind.OWNER, "あなた", text), presentMessage("user", text))
        }
    }

    @Test
    fun ordinaryOwnerMessageKeepsMetadataLikeTextBelowFirstLine() {
        val text = "こんにちは\n\norcaTabId: example"

        assertEquals(MessagePresentation(MessageKind.OWNER, "あなた", text), presentMessage("user", text))
    }

    @Test
    fun assistantMessageKeepsMailLikeText() {
        val text = "──── From: Bot (status) ────\nSubject: 例\n確認しました"

        assertEquals(MessagePresentation(MessageKind.OTHER, "Bot", text), presentMessage("assistant", text))
    }

    @Test
    fun imagePlaceholderLinesAreDroppedOnlyWhenImagesAreShown() {
        val text = "サムネイルを作りました。\n[image]\n  [image]  \n確認してください"

        assertEquals(
            MessagePresentation(MessageKind.OTHER, "Bot", "サムネイルを作りました。\n確認してください"),
            presentMessage("assistant", text, hasImages = true),
        )
        assertEquals(MessagePresentation(MessageKind.OTHER, "Bot", text), presentMessage("assistant", text))
    }

    /** A long press copies the reply as the bot wrote it, so tables, code and links can be used elsewhere. */
    @Test
    fun whatIsCopiedKeepsTheMarkupWithoutOrcasOwnLines() {
        val text = "## 見出し\n\n[資料](https://example.com)\n[image]\n```kotlin\nval a = 1\n```\nNO_REPLY"

        assertEquals("## 見出し\n\n[資料](https://example.com)\n```kotlin\nval a = 1\n```",
            presentMessage("assistant", text, hasImages = true).body)
    }

    @Test
    fun imageOnlyOwnerMessageLeavesEmptyBody() {
        val text = "orcaTabId: structured-agent-session-1\n\n[image]\n[image]"

        assertEquals(MessagePresentation(MessageKind.OWNER, "あなた", ""), presentMessage("user", text, hasImages = true))
    }

    @Test
    fun inlineImageMentionInSentenceIsKept() {
        val text = "[image]\n本文の [image] は消さない\n`[image]` も残す"

        assertEquals(
            MessagePresentation(MessageKind.OTHER, "Bot", "本文の [image] は消さない\n`[image]` も残す"),
            presentMessage("assistant", text, hasImages = true),
        )
    }

    // Shapes taken from the main bot's real history (0.2.238 screenshot).
    private val itemsMail = "──── From: ORCA:ITEMS (orca:items) (status) ────\n" +
        "Subject: Another agent linked to it (item 119 \"クォータ表示\")\n" +
        "Another agent changed item 119.\n────────────────────────────────────────\n\n" +
        "[Orca: if this needs an answer, give it on the item with `orca bot item comment <n> --text '...'`.]"

    @Test
    fun mailWithTrailingOrcaNoteStaysOneMailWithNoteInside() {
        val p = presentMessage("user", itemsMail)
        assertEquals(MessageKind.MAIL, p.kind)
        assertEquals("Another agent linked to it (item 119 \"クォータ表示\")", p.subject)
        assert(p.body.contains("[Orca: if this needs an answer"))
    }

    @Test
    fun standaloneOrcaNoteIsNote() {
        val text = "[Orca: if this needs an answer, give it on the item.]\n"
        assertEquals(MessageKind.NOTE, presentMessage("user", text).kind)
    }

    @Test
    fun ownerMessageMentioningOrcaNoteStaysOwner() {
        for (text in listOf("これ見て [Orca: 内部メモ] って出てる", "[Orca: 内部メモ]\nこの表示を消したい", "ほら\n[Orca: x]")) {
            assertEquals(MessageKind.OWNER, presentMessage("user", text).kind)
        }
    }

    @Test
    fun botReplyAndOwnerTextAreNotFolded() {
        assertEquals(MessageKind.OTHER, presentMessage("assistant", "BOSS、開発担当に渡しました。").kind)
        assertEquals(MessageKind.OWNER, presentMessage("user", "このまま配信していいよ").kind)
        assertEquals(MessageKind.OTHER, presentMessage("assistant", "[Orca: x]").kind)
    }

    @Test
    fun onlyBotNoReplyIsSilent() {
        assert(isSilentReply("assistant", "NO_REPLY"))
        assert(isSilentReply("assistant", " NO_REPLY\n"))
        assert(!isSilentReply("user", "NO_REPLY"))
        assert(!isSilentReply("assistant", "NO_REPLY ではなく返事です"))
    }

    private val note1 = "[Orca: if this needs an answer, give it on the item with `orca bot item comment <n> --text '...'`.]"
    private val note2 = "[Orca: Item 101 is In progress; carry on.]"
    private val header = "──── From: STRUCTWORKER_5E1396DD (structworker_5e1396dd) (worker_done) ────"

    @Test
    fun ownerTextAfterNoteOnSameLineIsNeverHidden() {
        for (text in listOf(
            "[Orca: メモ] この設定を前に戻して [至急]",
            "[Orca: メモ] この設定を前に戻して",
            "[Orca: メモ]\n\nこの設定を前に戻して",
        )) assertEquals(text, MessageKind.OWNER, presentMessage("user", text).kind)
        assertEquals("[Orca: メモ] この設定を前に戻して [至急]", presentMessage("user", "[Orca: メモ] この設定を前に戻して [至急]").body)
    }

    @Test
    fun mailWithLeadingNotesIsMailAndNotesGoInside() {
        val shapes = listOf(
            "$note1\n\n$header\nSubject: 完了\n本文",
            "$note1\n$note2\n\n$header\nSubject: 完了\n本文",
            "$note1$header\nSubject: 完了\n本文",
        )
        for (text in shapes) {
            val p = presentMessage("user", text)
            assertEquals(text, MessageKind.MAIL, p.kind)
            assertEquals("完了", p.subject)
            assert(p.body.contains("[Orca: if this needs an answer") && p.body.contains("本文"))
        }
    }

    @Test
    fun multiLineNotesOnlyAreNote() {
        val p = presentMessage("user", "$note1\n$note2\n")
        assertEquals(MessageKind.NOTE, p.kind)
        assertEquals("$note1\n$note2", p.body)
    }

    @Test
    fun ownerQuoteAfterNoteStaysOwner() {
        val text = "$note1\n\n<<<\nこのまま配信して\n>>>"
        assertEquals(MessageKind.OWNER, presentMessage("user", text).kind)
    }

    @Test
    fun trailingNoReplyLineIsDroppedFromReply() {
        assertEquals("入れ直しました。", presentMessage("assistant", "入れ直しました。\n\nNO_REPLY").body)
        assertEquals("入れ直しました。", presentMessage("assistant", "入れ直しました。\nNO_REPLY \n\n").body)
        assertEquals("NO_REPLY ではなく返事", presentMessage("assistant", "NO_REPLY ではなく返事").body)
        assertEquals("返事\nNO_REPLYの話", presentMessage("assistant", "返事\nNO_REPLYの話").body)
        assert(isSilentReply("assistant", "\n\n NO_REPLY \n"))
    }

    @Test
    fun entryKeysFollowContentWhenWindowShifts() {
        fun m(t: String) = Entry.Message("user", t)
        val a = m("A"); val b = m("B"); val c = m("C"); val d = m("D")
        val tool = Entry.Tool("x", "done")
        val before = listOf(a, b, tool, c)
        val after = listOf(b, tool, c, d)
        val kb = entryKeys(before); val ka = entryKeys(after)
        assertEquals(kb[1], ka[0])
        assertEquals(kb[3], ka[2])
        assertEquals(4, ka.toSet().size)
        // identical content stays unique
        assertEquals(2, entryKeys(listOf(m("A"), m("A"))).toSet().size)
    }

    @Test
    fun typedByOwnerIsAlwaysOwnerInFullWhateverTheText() {
        for (text in listOf(
            "[Orca: この文言が画面に出ている]",
            "[Orca: a]\n[Orca: b]\n",
            "$header\nSubject: 再現手順\n本文\n[Reply: orca orchestration reply --id x]\n────",
        )) {
            val p = presentMessage("user", text, typed = true)
            assertEquals(text, MessageKind.OWNER, p.kind)
            assertEquals(text, text.trim(), p.body.trim())
        }
        // Without the mark (older server) the shape rules still apply.
        assertEquals(MessageKind.NOTE, presentMessage("user", "[Orca: この文言が画面に出ている]").kind)
    }

    @Test
    fun noReplyInsideCodeOrIndentedStaysInReply() {
        val indented = "定数値は次のとおりです。\n    NO_REPLY"
        assertEquals(indented, presentMessage("assistant", indented).body)
        val fenced = "例:\n```\nNO_REPLY"
        assertEquals(fenced, presentMessage("assistant", fenced).body)
        val closed = "例:\n```\nx\n```\nNO_REPLY"
        assertEquals("例:\n```\nx\n```", presentMessage("assistant", closed).body)
        val tilde = "例:\n~~~\nNO_REPLY"
        assertEquals(tilde, presentMessage("assistant", tilde).body)
        assertEquals("返事", presentMessage("assistant", "返事\nNO_REPLY\n").body)
    }

    @Test
    fun entryKeysUseStableIdWhenServerGivesOne() {
        fun m(t: String, id: String?) = Entry.Message("user", t, id = id)
        val keys = entryKeys(listOf(m("同じ本文", "orca:1"), m("別", null), m("同じ本文", "orca:2")))
        assertEquals(listOf("iorca:1", "m" + "user:" + "別".hashCode() + "#1", "iorca:2"), keys)
        // The same mail arriving again does not take over the old row's state.
        assertEquals("iorca:1", entryKeys(listOf(m("同じ本文", "orca:1"), m("同じ本文", "orca:9")))[0])
    }

    @Test
    fun entryParsesIdAndTypedAndToleratesOldServer() {
        val withMark = apiJson.decodeFromString<Entry>("""{"kind":"message","role":"user","text":"x","id":"orca:1","typed":true}""")
        assertEquals(Entry.Message("user", "x", id = "orca:1", typed = true), withMark)
        assertEquals(Entry.Message("user", "x"), apiJson.decodeFromString<Entry>("""{"kind":"message","role":"user","text":"x"}"""))
    }
}
