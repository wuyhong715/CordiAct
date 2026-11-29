package com.cordiact.core.inbox

/** Parent guidance is scoped to one direct child and enters at a delegated model round. */
interface ParentAgentInbox {
    fun enqueue(
        workspaceId: String,
        senderSessionId: String,
        childSessionId: String,
        message: String,
        createdAtMillis: Long,
        maxPending: Int,
    ): Long

    /** Reads only delivery state for a retained receipt belonging to this sender and child. */
    fun messageStatus(workspaceId: String, senderSessionId: String, childSessionId: String, messageId: Long): ParentMessageStatus?

    /** Claims only the longest admitted FIFO prefix. [admits] must be a pure check on a candidate prefix. */
    fun claim(
        childSessionId: String,
        turnMessageId: String,
        limit: Int,
        admits: (List<InboxItem>) -> Boolean = { true },
    ): ParentMessageClaim?

    /** The provider completed the round, or the outcome could not be confirmed. */
    fun settle(claim: ParentMessageClaim, delivered: Boolean)

    /** Only before a provider request was attempted. */
    fun release(claim: ParentMessageClaim)

    /** Delivered guidance retained for the child's model history, in inbox order. */
    fun delivered(childSessionId: String): List<DeliveredParentMessage>

    /** No provider receipt can arrive for a claim made by a previous process. */
    fun recoverInterruptedClaims()
}

enum class ParentMessageStatus {
    QUEUED,
    DELIVERING,
    DELIVERED,
    OUTCOME_UNKNOWN,
    CANCELLED,
}

data class ParentMessageClaim(val id: String, val items: List<InboxItem>) {
    init {
        require(id.isNotBlank() && items.isNotEmpty())
    }
}

data class DeliveredParentMessage(val turnMessageId: String, val item: InboxItem)
