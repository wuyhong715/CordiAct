package com.cordiact.core.conversation

import com.cordiact.core.attachment.MessagePart

/**
* What a Session is for.
 *
 * A delegated agent is an ordinary Session with its own transcript, its own turn and its own
 * tools; only [USER] sessions belong in the Workspace's conversation list. Keeping them in the
 * same table rather than a parallel one means the model-facing id, the history query and the
 * deletion cascade are all the ones that already exist.
 */
enum class SessionKind { USER, SUBAGENT, ORCHESTRATION }

data class ConversationSession(
    val id: String,
    val workspaceId: String,
    val title: String,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    /** The Session that delegated this one, or null for a root conversation. */
    val parentSessionId: String? = null,
    val kind: SessionKind = SessionKind.USER,
    /** 3-5 word display label for a delegated Session; null for a root conversation. */
    val agentLabel: String? = null,
    /**
     * Delegation depth, 0 for a root conversation.
     *
     * Persisted rather than derived by walking parents: the depth limit is checked on every
     * delegation, and a walk would put the whole ancestor chain on that path.
     */
    val depth: Int = 0,
    val archivedAtMillis: Long? = null,
    val pinnedAtMillis: Long? = null,
    val titleManuallySet: Boolean = false,
)

const val AGENT_PRESET_SYSTEM_METADATA = "{\"cordiactAgentPresetSystem\":true}"
const val AGENT_PRESET_ONLY_SYSTEM_METADATA = "{\"cordiactAgentPresetSystem\":2}"
const val WORKSPACE_INSTRUCTIONS_SYSTEM_METADATA = "{\"cordiactWorkspaceInstructions\":true}"
const val WORKSPACE_INSTRUCTIONS_PREFIX = "工作区项目指令（AGENTS.md）：\n"

/** An inherited user message has already been subject to the source session's contribution settings. */
const val FORK_INHERITED_USER_METADATA = "{\"cordiactForkedUserMessage\":true}"

/** Terminal state for an assistant row which retained text from an unsuccessful turn. */
enum class PersistedReplyFailure {
    FAILED,
    CANCELLED;

    companion object {
        const val METADATA_FIELD = "replyFailure"

        fun parse(value: String?): PersistedReplyFailure? = entries.firstOrNull { it.name == value }
    }
}

data class ConversationMessage(
    val id: String,
    val sessionId: String,
    val role: MessageRole,
    val content: String,
    val createdAtMillis: Long,
    /** Host-only evidence for this message, as JSON; null for ordinary text turns. */
    val metadataJson: String? = null,
    /**
     * Ordered parts of the message. Empty means "text only", in which case [content] is complete.
     *
     * A message with attachment parts also carries a text projection in [content] so that search,
     * notifications and pre-migration readers keep working.
     */
    val parts: List<MessagePart> = emptyList(),
)

/** Storage port; the app implementation is durable SQLite and scoped by session/workspace. */
interface ConversationSessionStore {
    fun updateFirstUserTitleFromOriginal(sessionId: String, originalText: String) {}


    fun renameSession(sessionId: String, title: String): ConversationSession = throw UnsupportedOperationException("Session rename unavailable")
    fun archiveSession(sessionId: String, nowMillis: Long): ConversationSession = throw UnsupportedOperationException("Session archive unavailable")
    fun restoreSession(sessionId: String): ConversationSession = throw UnsupportedOperationException("Session restore unavailable")
    fun setSessionPinned(sessionId: String, pinned: Boolean, nowMillis: Long): ConversationSession = throw UnsupportedOperationException("Session pin unavailable")

    /** Creates an independent root conversation from a committed assistant reply in the same workspace. */
    fun fork(
        sourceSessionId: String,
        workspaceId: String,
        id: String,
        nowMillis: Long,
        throughMessageId: String? = null,
    ): ConversationSession = throw UnsupportedOperationException("Session fork unavailable")

    /**
     * Creates one Session.
     *
     * The delegation fields default to a root conversation, so every existing caller keeps its
     * meaning; only a subagent runtime passes them.
     */
    fun create(
        id: String,
        workspaceId: String,
        title: String,
        nowMillis: Long,
        parentSessionId: String? = null,
        kind: SessionKind = SessionKind.USER,
        agentLabel: String? = null,
        depth: Int = 0,
    ): ConversationSession

    fun get(sessionId: String): ConversationSession?

    /** Root conversations only: a Workspace's list must not fill up with delegated Sessions. */
    fun list(workspaceId: String): List<ConversationSession>

    /** Direct children of [parentSessionId], newest last. Empty when there are none. */
    fun listChildren(parentSessionId: String): List<ConversationSession>

    fun append(
        sessionId: String,
        role: MessageRole,
        content: String,
        nowMillis: Long,
        metadataJson: String? = null,
    ): ConversationMessage

    /**
     * Appends a message and its ordered parts in one transaction.
     *
     * The default refuses instead of silently dropping [parts]: a store that has not implemented
     * structured parts must not pretend it saved an attachment message.
     */
    fun appendWithParts(
        sessionId: String,
        role: MessageRole,
        content: String,
        parts: List<MessagePart>,
        nowMillis: Long,
        metadataJson: String? = null,
    ): ConversationMessage = throw UnsupportedOperationException(
        "This ConversationSessionStore cannot persist message parts",
    )

    fun messages(sessionId: String): List<ConversationMessage>
}

interface SessionManagerService {
    fun updateFirstUserTitleFromOriginal(sessionId: String, originalText: String) {}

    fun renameSession(sessionId: String, title: String): ConversationSession = throw UnsupportedOperationException("Session management unavailable")
    fun archiveSession(sessionId: String): ConversationSession = throw UnsupportedOperationException("Session management unavailable")
    fun restoreSession(sessionId: String): ConversationSession = throw UnsupportedOperationException("Session management unavailable")
    fun setSessionPinned(sessionId: String, pinned: Boolean): ConversationSession = throw UnsupportedOperationException("Session management unavailable")

    /** A null boundary selects the latest committed assistant reply. */
    fun forkSession(sourceSessionId: String, workspaceId: String, throughMessageId: String? = null): ConversationSession =
        throw UnsupportedOperationException("Session fork unavailable")

    fun createSession(workspaceId: String, title: String = "New conversation"): ConversationSession

    /**
     * Creates a Session that belongs to a delegated agent.
     *
     * Kept separate from [createSession] so that "a Workspace conversation" and "a child of this
     * conversation" are not distinguished by a nullable argument at every call site: the origin
     * is a required parameter of the path that creates a child.
     */
    fun createChildSession(
        workspaceId: String,
        parentSessionId: String,
        label: String,
        kind: SessionKind,
        depth: Int,
    ): ConversationSession

    fun getSession(sessionId: String): ConversationSession?
    fun listSessions(workspaceId: String): List<ConversationSession>

    /** Direct children of [parentSessionId], newest last. */
    fun listChildSessions(parentSessionId: String): List<ConversationSession>

    fun appendMessage(
        sessionId: String,
        role: MessageRole,
        content: String,
        metadataJson: String? = null,
    ): ConversationMessage

    /** Appends a message with ordered parts; see [ConversationSessionStore.appendWithParts]. */
    fun appendMessageWithParts(
        sessionId: String,
        role: MessageRole,
        content: String,
        parts: List<MessagePart>,
        metadataJson: String? = null,
    ): ConversationMessage = throw UnsupportedOperationException(
        "This SessionManagerService cannot persist message parts",
    )

    fun messages(sessionId: String): List<ConversationMessage>
}

/** Display-only metadata: never inject these values into model context. */
fun normalizeSessionTitle(title: String): String {
    val normalized = title.trim()
    require(normalized.length in 1..120 && normalized.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
        "标题须为1至120个字符，且不能包含换行或控制字符"
    }
    return normalized
}

/** Trusted startup composition supplies the first-message title policy. */
fun interface SessionTitleProvider {
    fun titleFor(firstUserText: String): String
}

fun firstUserSentenceTitle(content: String): String {
    val firstLine = content.trim().lineSequence().firstOrNull().orEmpty()
    val end = firstLine.indexOfFirst { it in "。！？.!?" }
    val sentence = (if (end >= 0) firstLine.substring(0, end + 1) else firstLine)
        .replace(Regex("[\\s\\p{Cc}\\p{Z}]+"), " ").trim()
    val limit = if (sentence.length > 120 && sentence[119].isHighSurrogate()) 119 else 120
    return sentence.take(limit).ifBlank { "附件对话" }
}
