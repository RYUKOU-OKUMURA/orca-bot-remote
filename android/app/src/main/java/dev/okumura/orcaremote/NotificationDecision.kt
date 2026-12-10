package dev.okumura.orcaremote

internal data class NotificationHistory(val items: Set<String>?)

internal data class NotificationDecision(
    val history: NotificationHistory,
    val newItems: List<PendingItem>,
    val remainingItems: Int,
)

/** One key per question, so a second question on the same item is notified again. */
internal val PendingItem.notificationKey get() = "$number:$bot" + (questionId?.let { ":$it" } ?: "")

internal fun decideNotifications(
    previous: NotificationHistory?,
    items: List<PendingItem>?,
    canNotifyItems: Boolean = true,
): NotificationDecision {
    val pending = items?.filter { it.status == "needs_you" }?.associateBy { it.notificationKey }
    val previousItems = previous?.items
    val newItems = if (pending != null && previousItems != null && canNotifyItems) {
        pending.filterKeys { it !in previousItems }.values.toList()
    } else {
        emptyList()
    }
    val notifiedItems = when {
        pending == null -> previousItems
        previousItems == null || canNotifyItems -> pending.keys
        else -> previousItems.intersect(pending.keys)
    }
    return NotificationDecision(NotificationHistory(notifiedItems), newItems.take(5), (newItems.size - 5).coerceAtLeast(0))
}
