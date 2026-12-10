package dev.okumura.orcaremote

internal data class NotificationHistory(val items: Set<String>?)

internal data class NotificationDecision(
    val history: NotificationHistory,
    val newItems: List<PendingItem>,
    val remainingItems: Int,
)

/** One key per question, so a second question on the same item is notified again. */
internal val PendingItem.notificationKey get() = "$number:$bot" + (questionId?.let { ":$it" } ?: "")

/** The key before questions had IDs; history saved by older versions holds these. */
internal val PendingItem.legacyKey get() = "$number:$bot"

/** The item as notified: only a detail that still waits for the BOSS counts, and its question ID wins over the list's. */
internal fun confirmedItem(item: PendingItem, detail: ItemDetail?): PendingItem? =
    if (detail == null || detail.status != "needs_you") null else item.copy(questionId = detail.question?.eventId ?: item.questionId)

/** Notification buttons need the ID they answer for; without one the notification only opens the card. */
internal fun notificationAnswerId(detail: ItemDetail?) = detail?.question?.eventId?.takeIf { it.isNotBlank() }

internal fun decideNotifications(
    previous: NotificationHistory?,
    items: List<PendingItem>?,
    canNotifyItems: Boolean = true,
): NotificationDecision {
    val pending = items?.filter { it.status == "needs_you" }?.associateBy { it.notificationKey }
    val previousItems = previous?.items
    // A legacy key stands for "already notified" and is replaced by the new key in the saved history.
    fun seen(key: String, item: PendingItem) = previousItems != null && (key in previousItems || item.legacyKey in previousItems)
    val newItems = if (pending != null && previousItems != null && canNotifyItems) {
        pending.filter { (key, item) -> !seen(key, item) }.values.toList()
    } else {
        emptyList()
    }
    val notifiedItems = when {
        pending == null -> previousItems
        previousItems == null || canNotifyItems -> pending.keys
        else -> pending.filter { (key, item) -> seen(key, item) }.keys
    }
    return NotificationDecision(NotificationHistory(notifiedItems), newItems.take(5), (newItems.size - 5).coerceAtLeast(0))
}
