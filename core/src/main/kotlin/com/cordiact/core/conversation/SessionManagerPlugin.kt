package com.cordiact.core.conversation

import com.cordiact.core.attachment.MessagePart
import com.cordiact.core.attachment.MessageParts
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginTarget
import com.cordiact.core.workspace.WorkspaceSessionResolver
import java.util.UUID

const val SESSION_MANAGER_PLUGIN_ID = "core.session-manager"

fun sessionManagerPluginSpec() = PluginSpec(
    id = SESSION_MANAGER_PLUGIN_ID,
    version = CORE_CONVERSATION_PLUGIN_VERSION,
    target = PluginTarget.ANDROID_NATIVE,
    dependencies = setOf(com.cordiact.core.workspace.WORKSPACE_MANAGER_PLUGIN_ID),
)

/** Archive is persisted, but the host has not confirmed all local resources were withdrawn. */
class SessionArchiveCleanupException(cause: Exception) :
    IllegalStateException("会话已归档，但本地插件清理未完成。恢复前会再次清理。", cause)

/** Lifecycle-managed system plugin for durable workspace-scoped conversation history. */
class SessionManagerPlugin(
    private val store: ConversationSessionStore,
    private val workspaces: WorkspaceSessionResolver,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val idFactory: () -> String = { java.util.UUID.randomUUID().toString() },
    /** Withdraw process-local session state without recreating it on restore. Must be retryable. */
    private val invalidateSessionResources: (ConversationSession) -> Unit = {},
) : ManagedPlugin, SessionManagerService {
    override val spec = sessionManagerPluginSpec()
    @Volatile private var enabled = false
    private val archiveLock = Any()

    override fun onEnable() { enabled = true }
    override fun onDisable() { enabled = false }
    override fun onUninstall() { enabled = false }

    private fun requireManagedUserSession(id: String, workspaceId: String? = null): ConversationSession {
        requireEnabled()
        val session = requireNotNull(store.get(id)?.takeIf { workspaceId == null || it.workspaceId == workspaceId }) { "会话不存在" }
        require(session.kind == SessionKind.USER) { "只能整理用户会话" }
        requireNotNull(workspaces.findSessionWorkspace(session.workspaceId)) { "工作区不存在或已归档" }
        return session
    }

    override fun updateFirstUserTitleFromOriginal(sessionId: String, originalText: String) {
        requireEnabled()
        store.updateFirstUserTitleFromOriginal(sessionId, originalText)
    }

    override fun renameSession(sessionId: String, title: String): ConversationSession {
        requireManagedUserSession(sessionId)
        return store.renameSession(sessionId, normalizeSessionTitle(title))
    }
    override fun archiveSession(sessionId: String): ConversationSession = synchronized(archiveLock) {
        requireManagedUserSession(sessionId)
        // Persist first: the host can reject new plugin changes as soon as the session is archived.
        val archived = store.archiveSession(sessionId, clockMillis())
        try {
            invalidateSessionResources(archived)
        } catch (failure: Exception) {
            throw SessionArchiveCleanupException(failure)
        }
        archived
    }
    override fun restoreSession(sessionId: String): ConversationSession = synchronized(archiveLock) {
        val session = requireManagedUserSession(sessionId)
        // If previous cleanup failed, refuse to make the session usable again until it succeeds.
        if (session.archivedAtMillis != null) invalidateSessionResources(session)
        store.restoreSession(sessionId)
    }
    override fun setSessionPinned(sessionId: String, pinned: Boolean): ConversationSession {
        requireManagedUserSession(sessionId)
        return store.setSessionPinned(sessionId, pinned, clockMillis())
    }

    override fun forkSession(sourceSessionId: String, workspaceId: String, throughMessageId: String?): ConversationSession {
        val source = requireManagedUserSession(sourceSessionId, workspaceId)
        require(source.archivedAtMillis == null) { "只能为未归档的用户会话创建分支" }
        val id = idFactory()
        require(id.isNotBlank()) { "Session id factory returned a blank id" }
        return store.fork(source.id, workspaceId, id, clockMillis(), throughMessageId)
    }

    override fun createSession(workspaceId: String, title: String): ConversationSession {
        requireEnabled()
        require(workspaceId.isNotBlank()) { "Workspace id must not be blank" }
        requireNotNull(workspaces.findSessionWorkspace(workspaceId)) { "Workspace does not exist or is archived" }
        val normalizedTitle = title.trim().ifBlank { "New conversation" }.take(160)
        val id = idFactory()
        require(id.isNotBlank()) { "Session id factory returned a blank id" }
        return store.create(id, workspaceId, normalizedTitle, clockMillis())
    }

    override fun getSession(sessionId: String): ConversationSession? {
        requireEnabled(); return store.get(sessionId)
    }

    override fun createChildSession(
        workspaceId: String,
        parentSessionId: String,
        label: String,
        kind: SessionKind,
        depth: Int,
    ): ConversationSession {
        requireEnabled()
        require(workspaceId.isNotBlank()) { "Workspace id must not be blank" }
        require(kind != SessionKind.USER) { "A child Session must not be a user conversation" }
        require(depth > 0) { "A child Session must be deeper than a root conversation" }
        val parent = requireNotNull(store.get(parentSessionId)) { "Parent Session does not exist" }
        // The child belongs to the parent's Workspace by construction. Letting the caller pass a
        // different one would be a cross-Workspace delegation with none of the @ authorization.
        require(parent.workspaceId == workspaceId) { "Parent Session belongs to a different Workspace" }
        val normalizedLabel = label.trim().ifBlank { "delegated task" }.take(120)
        val id = idFactory()
        require(id.isNotBlank()) { "Session id factory returned a blank id" }
        return store.create(
            id = id,
            workspaceId = workspaceId,
            title = normalizedLabel,
            nowMillis = clockMillis(),
            parentSessionId = parentSessionId,
            kind = kind,
            agentLabel = normalizedLabel,
            depth = depth,
        )
    }

    override fun listChildSessions(parentSessionId: String): List<ConversationSession> {
        requireEnabled()
        require(parentSessionId.isNotBlank()) { "Parent Session id must not be blank" }
        return store.listChildren(parentSessionId)
    }

    override fun listSessions(workspaceId: String): List<ConversationSession> {
        requireEnabled()
        require(workspaceId.isNotBlank()) { "Workspace id must not be blank" }
        requireNotNull(workspaces.findSessionWorkspace(workspaceId)) { "Workspace does not exist or is archived" }
        return store.list(workspaceId)
    }

    override fun appendMessage(
        sessionId: String,
        role: MessageRole,
        content: String,
        metadataJson: String?,
    ): ConversationMessage {
        requireEnabled()
        require(sessionId.isNotBlank())
        require(content.isNotBlank())
        return store.append(sessionId, role, content, clockMillis(), metadataJson)
    }

    override fun appendMessageWithParts(
        sessionId: String,
        role: MessageRole,
        content: String,
        parts: List<MessagePart>,
        metadataJson: String?,
    ): ConversationMessage {
        requireEnabled()
        require(sessionId.isNotBlank())
        if (parts.isEmpty()) {
            require(content.isNotBlank())
            return store.append(sessionId, role, content, clockMillis(), metadataJson)
        }
        MessageParts.validate(parts)
        require(role == MessageRole.USER) { "Only user messages may carry attachment parts" }
        return store.appendWithParts(sessionId, role, content, parts, clockMillis(), metadataJson)
    }

    override fun messages(sessionId: String): List<ConversationMessage> {
        requireEnabled(); return store.messages(sessionId)
    }

    private fun requireEnabled() = check(enabled) { "Session Manager plugin is not enabled" }
}
