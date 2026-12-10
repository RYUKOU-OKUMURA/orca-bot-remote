package dev.okumura.orcaremote

internal enum class MessageKind { OWNER, MAIL, NOTE, OTHER }

internal data class MessagePresentation(
    val kind: MessageKind,
    val heading: String,
    val body: String,
    val subject: String? = null,
)

private val mailHeader = Regex("──── From: .+ \\(([\\w-]+)\\) ────")
private val mailRule = Regex("─+")
private const val replyPrefix = "[Reply: orca orchestration reply"
// Treat CRLF as a single line break when checking for the blank line.
private val ownerMetadata = Regex("^orcaTabId: structured-agent-session-[^\\r\\n]+(?>\\r\\n|\\r|\\n){2}")

// With the images shown inline, the transcript's "[image]" placeholder lines are noise.
internal fun presentMessage(role: String, text: String, hasImages: Boolean = false, typed: Boolean = false): MessagePresentation {
    val message = if (typed) typedByOwner(text) else presentText(role, text)
    if (!hasImages) return message
    val body = message.body.lines().filterNot { it.trim() == "[image]" }.joinToString("\n")
    return message.copy(body = body.trim('\n', '\r'))
}

// The transcript carries only role and text, so mail and Orca notes are recognised by their fixed shapes.
// Only "[Orca: …]" up to its first "]" counts as a note. If anything other than mail follows, the whole text stays the owner's.
private val leadingNote = Regex("^\\s*\\[Orca:[^\\]]*]")

/** The bot's "nothing to say" answer is not worth a row. */
internal fun isSilentReply(role: String, text: String) = role == "assistant" && text.trim() == "NO_REPLY"

/** Drops a final line that is exactly NO_REPLY, unindented and outside any code fence; anything else is the reply's own text. */
internal fun withoutTrailingNoReply(text: String): String {
    val lines = text.trimEnd().lines()
    if (lines.last().trimEnd() != "NO_REPLY") return text
    val fences = lines.dropLast(1).count { line ->
        line.takeWhile { it == ' ' }.length <= 3 && line.trimStart(' ').let { it.startsWith("```") || it.startsWith("~~~") }
    }
    return if (fences % 2 == 1) text else lines.dropLast(1).joinToString("\n").trimEnd()
}

/** What the owner typed is always shown in full, whatever it looks like. */
private fun typedByOwner(text: String) = MessagePresentation(MessageKind.OWNER, "あなた", ownerMetadata.replaceFirst(text, ""))

private fun presentText(role: String, text: String): MessagePresentation {
    if (role == "assistant") {
        return MessagePresentation(MessageKind.OTHER, "Bot", withoutTrailingNoReply(text))
    }
    if (role != "user") return MessagePresentation(MessageKind.OTHER, role, text)

    var rest = text
    val notes = mutableListOf<String>()
    while (true) {
        val note = leadingNote.find(rest) ?: break
        notes += note.value.trim()
        rest = rest.substring(note.range.last + 1)
    }
    rest = rest.trimStart()
    if (notes.isNotEmpty() && rest.isEmpty()) return MessagePresentation(MessageKind.NOTE, "内部メモ", notes.joinToString("\n"))

    val lines = rest.lines()
    val type = mailHeader.matchEntire(lines.first())?.groupValues?.get(1)
    if (type == null) {
        return MessagePresentation(MessageKind.OWNER, "あなた", ownerMetadata.replaceFirst(text, ""))
    }

    val subjectLine = lines.getOrNull(1)?.takeIf { it.startsWith("Subject:") }
    val bodyLines = lines.drop(if (subjectLine == null) 1 else 2)
    val lastLineIndex = bodyLines.indexOfLast { it.isNotBlank() }
    val replyIndex = if (bodyLines.getOrNull(lastLineIndex)?.matches(mailRule) == true) {
        lastLineIndex - 1
    } else {
        lastLineIndex
    }
    val body = if (bodyLines.getOrNull(replyIndex)?.startsWith(replyPrefix) == true) {
        bodyLines.take(replyIndex)
    } else {
        bodyLines
    }
    return MessagePresentation(
        kind = MessageKind.MAIL,
        heading = "メール（$type）",
        body = (notes + body.joinToString("\n")).joinToString("\n").trim('\n'),
        subject = subjectLine?.removePrefix("Subject:")?.trim()?.takeIf { it.isNotEmpty() },
    )
}

/** Stable keys for a conversation's entries: same content keeps its key when the read window shifts. Counted from the newest. */
internal fun entryKeys(entries: List<Entry>): List<String> {
    val seen = HashMap<String, Int>()
    return entries.asReversed().map { entry ->
        val base = when (entry) {
            is Entry.Message -> entry.id?.let { return@map "i$it" } ?: "m${entry.role}:${entry.text.hashCode()}"
            is Entry.Tool -> "t${entry.name}"
        }
        "$base#${seen.merge(base, 1, Int::plus)}"
    }.asReversed()
}
