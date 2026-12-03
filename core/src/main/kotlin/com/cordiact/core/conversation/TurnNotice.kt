package com.cordiact.core.conversation

/**
* A block of text injected into a turn before its history.
 *
 * Kept in the conversation layer rather than in the subagent plugin: from the turn's point of
 * view this is just "something the host wants the model to know at the start", and a background
 * child is only the first thing that produces one.
 */
data class TurnNotice(
    val id: String,
    val heading: String,
    val body: String? = null,
    /**
     * Whether this is something a child chose to say, or the runtime's account of an outcome.
     *
     * Kept because a transcript that merged the two would credit a child with the runtime's words.
     */
    val kind: com.cordiact.core.inbox.InboxItemKind = com.cordiact.core.inbox.InboxItemKind.CHILD_SETTLED,
)

/** Where a turn gets its notices, and where it reports that they were delivered. */
interface TurnNoticeSource {
    /** Notices for [sessionId], oldest first. */
    fun pending(sessionId: String): List<TurnNotice>

    /**
     * Called once the model successfully completes a request carrying these notices.
     * A failed request leaves them pending so overflow recovery or a later turn can still deliver them.
     */
    fun acknowledge(sessionId: String, ids: List<String>)
}
