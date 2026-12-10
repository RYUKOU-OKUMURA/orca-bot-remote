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
internal fun presentMessage(role: String, text: String, hasImages: Boolean = false): MessagePresentation {
    val message = presentText(role, text)
    if (!hasImages) return message
    val body = message.body.lines().filterNot { it.trim() == "[image]" }.joinToString("\n")
    return message.copy(body = body.trim('\n', '\r'))
}

// The transcript carries only role and text, so mail and Orca notes are recognised by their fixed shapes.
// A user message is a note only when the whole text is one "[Orca: …]" line; anything else stays the owner's.
private val orcaNote = Regex("^\\[Orca:[^\\r\\n]*]$")

/** The bot's "nothing to say" answer is not worth a row. */
internal fun isSilentReply(role: String, text: String) = role == "assistant" && text.trim() == "NO_REPLY"

private fun presentText(role: String, text: String): MessagePresentation {
    if (role == "user" && orcaNote.matches(text.trim())) return MessagePresentation(MessageKind.NOTE, "内部メモ", text.trim())
    if (role != "user") {
        return MessagePresentation(MessageKind.OTHER, if (role == "assistant") "Bot" else role, text)
    }
    val lines = text.lines()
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
        body = body.joinToString("\n"),
        subject = subjectLine?.removePrefix("Subject:")?.trim()?.takeIf { it.isNotEmpty() },
    )
}
